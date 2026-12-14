/*
 * Copyright 2022 Jason Monk
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.monkopedia.konstructor.integration

import com.monkopedia.konstructor.KonstructionControllerImpl
import com.monkopedia.konstructor.KonstructionControllerImpl.Companion.copyContentToScript
import com.monkopedia.konstructor.PathController
import com.monkopedia.konstructor.common.DirtyState.CLEAN
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.DirtyState.NEEDS_EXEC
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.KonstructionTarget
import com.monkopedia.konstructor.common.TaskStatus.FAILURE
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.hostservices.compileImport
import com.monkopedia.konstructor.tasks.CompileTask
import com.monkopedia.konstructor.testutil.TestEnvironment
import com.monkopedia.konstructor.testutil.TestFixtures.SIMPLE_CUBE_SCRIPT
import com.monkopedia.konstructor.testutil.TestFixtures.SYNTAX_ERROR_SCRIPT
import com.monkopedia.konstructor.writeInfo
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

class CompileAndExecuteIntegrationTest {

    private var env: TestEnvironment? = null

    @Before
    fun setUp() {
        // These tests require the full build (lib shadowJar + backend resources).
        // Run via: ./gradlew shadowJar :backend:jvmTest -Dintegration=true
        assumeTrue(
            "Set -Dintegration=true to run compile integration tests",
            System.getProperty("integration") == "true"
        )
        env = TestEnvironment()
    }

    @After
    fun tearDown() {
        env?.close()
    }

    @Test
    fun testCompileSimpleCubeScript() = runBlocking {
        val pathController = PathController(env!!.config)
        val paths = pathController["0", "0"]
        copyContentToScript(SIMPLE_CUBE_SCRIPT.byteInputStream(), paths.kotlinFile)
        val result = CompileTask(env!!.config, paths.kotlinFile, paths.compileOutput).execute()
        assertEquals(SUCCESS, result.status, "Compile result: $result")
    }

    @Test
    fun testCompileInvalidScript() = runBlocking {
        val pathController = PathController(env!!.config)
        val paths = pathController["0", "0"]
        copyContentToScript(SYNTAX_ERROR_SCRIPT.byteInputStream(), paths.kotlinFile)
        val result = CompileTask(env!!.config, paths.kotlinFile, paths.compileOutput).execute()
        assertEquals(FAILURE, result.status)
        assertTrue(result.messages.isNotEmpty(), "Expected compile error messages")
    }

    @Test
    fun testCompileErrorHasLineInfo() = runBlocking {
        val pathController = PathController(env!!.config)
        val paths = pathController["0", "0"]
        copyContentToScript(SYNTAX_ERROR_SCRIPT.byteInputStream(), paths.kotlinFile)
        val result = CompileTask(env!!.config, paths.kotlinFile, paths.compileOutput).execute()
        assertEquals(FAILURE, result.status)
        assertTrue(
            result.messages.any { it.line != null },
            "Expected at least one message with line info, got: ${result.messages}"
        )
    }

    /**
     * #176: `compile()` records the lib it built against. A restart on that same lib must then
     * trust the build; were the record missing, every start would send it back to compile.
     */
    @Test
    fun testCompileRecordsTheLibItBuiltAgainst() = runBlocking {
        val config = env!!.config
        val dir = File(config.dataDir, "ws1/k1").apply { mkdirs() }
        writeInfo(
            File(dir, "info.json"),
            config.json,
            KonstructionInfo(Konstruction(name = "cube", workspaceId = "ws1", id = "k1"), CLEAN)
        )
        val controller = KonstructionControllerImpl(config, "ws1", "k1", Dispatchers.Unconfined)
        controller.write(SIMPLE_CUBE_SCRIPT)
        controller.compile()
        assertEquals(SUCCESS, controller.lastCompileResult().status)

        val restarted = KonstructionControllerImpl(config, "ws1", "k1", Dispatchers.Unconfined)
        assertEquals(CLEAN, restarted.info.dirtyState, "same lib, so the build stands")
    }

    /**
     * #176: after a lib upgrade an import-only konstruction is NEEDS_COMPILE, and only
     * `findScript` ever compiles it. A second importer render must reuse that compile, and the
     * compile must be recorded against the running lib so a restart doesn't reset it again.
     */
    @Test
    fun testAResetImportCompilesOnceAndRecordsIt() = runBlocking {
        val config = env!!.config
        val dir = File(config.dataDir, "ws1/k1").apply { mkdirs() }
        writeInfo(
            File(dir, "info.json"),
            config.json,
            KonstructionInfo(
                Konstruction(name = "cube", workspaceId = "ws1", id = "k1"),
                NEEDS_COMPILE,
                listOf(KonstructionTarget("cube", NEEDS_COMPILE))
            )
        )
        val import = KonstructionControllerImpl(config, "ws1", "k1", Dispatchers.Unconfined)
        import.write(SIMPLE_CUBE_SCRIPT)

        compileImport(import, "cube")
        val compiled = import.paths.compileResultFile.lastModified()
        compileImport(import, "cube")

        assertEquals(compiled, import.paths.compileResultFile.lastModified(), "compiled twice")
        val restarted = KonstructionControllerImpl(config, "ws1", "k1", Dispatchers.Unconfined)
        assertEquals(
            NEEDS_EXEC,
            restarted.info.dirtyState,
            "recorded, against the running lib"
        )
    }
}
