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
package com.monkopedia.konstructor.hostservices

import com.monkopedia.konstructor.FakeController
import com.monkopedia.konstructor.common.DirtyState
import com.monkopedia.konstructor.common.DirtyState.CLEAN
import com.monkopedia.konstructor.common.DirtyState.COMPILE_FAILED
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.DirtyState.NEEDS_EXEC
import com.monkopedia.konstructor.common.DirtyState.RENDER_FAILED
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.KonstructionTarget
import com.monkopedia.konstructor.common.TaskStatus.FAILURE
import com.monkopedia.konstructor.testutil.TestEnvironment
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

/**
 * The compile `ScriptHostImpl.findScript` does for an imported konstruction, once per render of
 * every konstruction that imports it.
 *
 * #176 sends every compiled konstruction back to NEEDS_COMPILE after a lib upgrade. One that is
 * only ever imported is never opened, so nothing but this path compiles it, and if this path
 * does not record the compile, kotlinc runs again on every render of every importer, forever.
 */
class CompileImportTest {

    private lateinit var env: TestEnvironment

    @BeforeTest
    fun setUp() {
        env = TestEnvironment()
    }

    @AfterTest
    fun tearDown() {
        env.close()
    }

    private fun importOf(state: DirtyState) = FakeController(
        config = env.config,
        allTargets = listOf("part"),
        attemptedTargets = listOf("part"),
        info = KonstructionInfo(
            Konstruction(name = "part", workspaceId = "ws1", id = "k1"),
            state,
            listOf(KonstructionTarget("part", state))
        )
    )

    private fun FakeController.states() = listOf(info.dirtyState) + info.targets.map { it.state }

    @Test
    fun anImportResetByALibUpgradeCompilesOnceAcrossRenders() = runBlocking {
        val import = importOf(NEEDS_COMPILE)

        compileImport(import, "part")
        compileImport(import, "part")

        assertEquals(1, import.compileCalls, "the second render must reuse the first compile")
        assertEquals(
            listOf(NEEDS_EXEC, NEEDS_EXEC),
            import.states(),
            "compiled but its own renders are still the old lib's"
        )
    }

    /** #139 still holds: a broken import errors, on every render, and says it failed. */
    @Test
    fun aBrokenImportStillErrors() = runBlocking {
        val import = importOf(NEEDS_COMPILE)
        import.compileStatus = FAILURE

        assertFailsWith<IllegalStateException> { compileImport(import, "part") }
        assertFailsWith<IllegalStateException> { compileImport(import, "part") }

        assertEquals(COMPILE_FAILED, import.info.dirtyState)
    }

    /** Control: an import whose classes are current is not compiled at all. */
    @Test
    fun anImportWithCurrentClassesIsNotCompiled() = runBlocking {
        for (state in listOf(CLEAN, NEEDS_EXEC, RENDER_FAILED)) {
            val import = importOf(state)

            compileImport(import, "part")

            assertEquals(0, import.compileCalls, "$state has current classes")
            assertEquals(listOf(state, state), import.states(), "$state is left as it was")
        }
    }
}
