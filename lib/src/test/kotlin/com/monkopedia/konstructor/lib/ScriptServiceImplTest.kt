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
@file:OptIn(ExperimentalCoroutinesApi::class)

package com.monkopedia.konstructor.lib

import com.monkopedia.kcsg.KcsgScript
import com.monkopedia.kcsg.cube
import com.monkopedia.kcsg.xyz
import com.monkopedia.konstructor.lib.TargetStatus.BUILT
import com.monkopedia.konstructor.lib.TargetStatus.ERROR
import com.monkopedia.konstructor.lib.TargetStatus.NONE
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/**
 * Drives [ScriptServiceImpl] in-process, as the backend does over ksrpc. The service is
 * never closed: [ScriptServiceImpl.closeService] exits the process.
 */
class ScriptServiceImplTest {

    private lateinit var dir: File
    private var execCount = 0

    @BeforeTest
    fun setUp() {
        dir = kotlin.io.path.createTempDirectory("script-service-").toFile()
    }

    @AfterTest
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun service() = ScriptServiceImpl(KcsgScript()) {
        execCount++
        val box by primitive { cube { dimensions = xyz(1.0, 2.0, 3.0) } }
        val helper by primitive { cube { dimensions = xyz(1.0, 1.0, 1.0) } }
        val bad by primitive { throw RuntimeException("boom-146") }
        export("box")
        export("bad")
    }

    private suspend fun initialized(eagerExport: Boolean = false) = service().also {
        it.initialize(ScriptConfiguration(outputDirectory = dir.path, eagerExport = eagerExport))
    }

    private suspend fun BuildService.awaitDone(): TargetStatus =
        withTimeout(TIMEOUT) { statusFlow().first { it == BUILT || it == ERROR } }

    private suspend fun ScriptService.statusOf(name: String) =
        listTargets(onlyExports = false).single { it.name == name }.status

    @Test
    fun initializeRunsTheScriptOnceAndCannotBeRepeated() = runBlocking<Unit> {
        val service = initialized()
        assertEquals(1, execCount)
        assertFailsWith<IllegalArgumentException> {
            service.initialize(ScriptConfiguration(outputDirectory = dir.path))
        }
        assertEquals(1, execCount, "a rejected initialize must not re-run the script")
    }

    @Test
    fun initializeCreatesTheOutputDirectory() = runBlocking<Unit> {
        val out = File(dir, "nested/out")
        service().initialize(ScriptConfiguration(outputDirectory = out.path))
        assertTrue(out.isDirectory)
    }

    @Test
    fun targetsListEitherExportsOrEverythingAndStartUnbuilt() = runBlocking<Unit> {
        val service = initialized()
        assertEquals(
            listOf(ScriptTargetInfo("box", NONE), ScriptTargetInfo("bad", NONE)),
            service.listTargets(onlyExports = true).sortedByDescending { it.name }
        )
        assertEquals(
            setOf("box", "helper", "bad"),
            service.listTargets(onlyExports = false).map { it.name }.toSet()
        )
    }

    @Test
    fun aBuiltTargetIsAnStlFileInTheOutputDirectory() = runBlocking<Unit> {
        val service = initialized()
        val build = service.buildTarget("box")

        assertEquals(BUILT, build.awaitDone())
        val stl = File(build.getBuiltTarget())
        assertEquals(File(dir, "box.stl").absolutePath, stl.absolutePath)
        assertTrue(stl.readText().startsWith("solid"), "must be an ASCII STL")
        assertEquals(BUILT, service.statusOf("box"))
        assertTrue(build.getBuildLength() >= 0)
        assertFailsWith<IllegalStateException> { build.getErrorTrace() }
    }

    @Test
    fun aFailingTargetReportsErrorWithItsTrace() = runBlocking<Unit> {
        val service = initialized()
        val build = service.buildTarget("bad")

        assertEquals(ERROR, build.awaitDone())
        assertTrue("boom-146" in build.getErrorTrace(), build.getErrorTrace())
        assertFailsWith<IllegalStateException> { build.getBuiltTarget() }
        assertEquals(ERROR, service.statusOf("bad"))
        assertTrue(!File(dir, "bad.stl").exists(), "a failed build must not leave output")
    }

    @Test
    fun anOpenBuildIsSharedAndAClosedOneIsReplaced() = runBlocking<Unit> {
        val service = initialized()
        val build = service.buildTarget("box")
        assertSame(build, service.buildTarget("box"), "concurrent requests share one build")
        build.awaitDone()

        build.close()
        withTimeout(TIMEOUT) {
            while (service.buildTarget("box") === build) delay(10)
        }
        val rebuilt = service.buildTarget("box")
        assertNotSame(build, rebuilt)
        assertEquals(BUILT, rebuilt.awaitDone())
    }

    @Test
    fun eagerExportBuildsEveryExportAndNothingElse() = runBlocking<Unit> {
        val service = initialized(eagerExport = true)
        withTimeout(TIMEOUT) {
            while (service.statusOf("box") != BUILT || service.statusOf("bad") != ERROR) {
                delay(10)
            }
        }
        assertEquals(NONE, service.statusOf("helper"))
    }

    @Test
    fun anImportedScriptExposesTargetsAndBuildsThem() = runBlocking<Unit> {
        // One script importing another: the importer's thread blocks on the remote
        // service and loads the target's STL back as geometry.
        val imported = initialized()
        val thread = BlockableThread("importer")
        try {
            val remote = ImportedScriptRemoteImpl(imported, thread)
            withContext(thread.dispatcher) {
                assertEquals(setOf("box", "bad"), remote.exports.toSet())
                assertEquals(setOf("box", "helper", "bad"), remote.targets.toSet())
                val box = remote["box"]
                assertEquals(BUILT, imported.statusOf("box"))
                assertTrue(box.polygons.isNotEmpty())
                val e = assertFailsWith<IllegalStateException> { remote["bad"] }
                assertEquals("Couldn't build target", e.message)
            }
        } finally {
            thread.close()
        }
    }

    private companion object {
        const val TIMEOUT = 30_000L
    }
}
