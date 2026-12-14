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
@file:OptIn(ExperimentalSerializationApi::class)

package com.monkopedia.konstructor

import com.monkopedia.konstructor.common.DirtyState
import com.monkopedia.konstructor.common.DirtyState.CLEAN
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.KonstructionTarget
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.tasks.LibsJar
import com.monkopedia.konstructor.testutil.TestEnvironment
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream

/**
 * #176: a konstruction left CLEAN keeps the classes and renders the previous lib jar built
 * until its next edit, because nothing in its state says which lib that was. After an
 * upgrade that ships a different `lib-all.raj` (a kcsg bump that moves geometry, or flips the
 * rotation convention), it has to come back as needing a rebuild instead.
 *
 * A fresh [KonstructionControllerImpl] over an existing directory is what a backend restart
 * produces, and the lib can only change across one. The lib jar is stood in for the way
 * [com.monkopedia.konstructor.hostservices.ScriptHostImplTest] does it.
 */
class LibUpgradeInvalidationTest {

    private lateinit var env: TestEnvironment
    private lateinit var dir: File

    @BeforeTest
    fun setUp() {
        env = TestEnvironment()
        env.createWorkspaceDir("ws1", "Test")
        dir = File(env.tempDir, "ws1/k1").also { it.mkdirs() }
        seedLibsJar("lib-a", "kcsg 0.4.5")
    }

    @AfterTest
    fun tearDown() {
        env.close()
    }

    private fun seedLibsJar(name: String, content: String) {
        val jar = File(env.tempDir, "$name.jar").apply { writeText(content) }
        LibsJar::class.java.getDeclaredField("libsFile").apply { isAccessible = true }
            .set(LibsJar, jar)
    }

    /**
     * What a konstruction looks like on disk once it has compiled and rendered under the lib
     * seeded now: CLEAN, its target CLEAN, with the compile, render and lib stamp it left.
     */
    private fun builtKonstruction(stampLib: Boolean = true, compiled: Boolean = true) {
        val json = env.config.json
        writeInfo(
            File(dir, "info.json"),
            json,
            KonstructionInfo(
                Konstruction(name = "box", workspaceId = "ws1", id = "k1"),
                CLEAN,
                listOf(KonstructionTarget("box", CLEAN))
            )
        )
        if (!compiled) return
        writeInfo(File(dir, "compile.json"), json, TaskResult(status = SUCCESS))
        writeInfo(File(dir, "result.json"), json, TaskResult(listOf("box"), SUCCESS))
        File(dir, "renders").mkdirs()
        File(dir, "renders/box.stl").writeText("solid box-from-the-old-lib")
        if (stampLib) {
            writeInfo(File(dir, "lib.id"), json, LibsJar.getLibsIdentity(env.config))
        }
    }

    /** A backend (re)start: a controller with nothing in memory. */
    private fun restart() =
        KonstructionControllerImpl(env.config, "ws1", "k1", Dispatchers.Unconfined)

    private fun KonstructionInfo.states(): List<DirtyState> = listOf(dirtyState) + targets.map {
        it.state
    }

    @Test
    fun aLibUpgradeSendsACleanKonstructionBackToCompile() {
        builtKonstruction()

        seedLibsJar("lib-b", "kcsg 0.5.1")
        val info = restart().info

        assertEquals(
            listOf(NEEDS_COMPILE, NEEDS_COMPILE),
            info.states(),
            "built by another lib, so neither the konstruction nor its target is clean. Info: $info"
        )
    }

    /** The reset reaches info.json, which is what [WorkspaceImpl.list] and the next start read. */
    @Test
    fun theResetIsPersisted() {
        builtKonstruction()

        seedLibsJar("lib-b", "kcsg 0.5.1")
        restart().info

        val onDisk = File(dir, "info.json").inputStream().use {
            env.config.json.decodeFromStream<KonstructionInfo>(it)
        }
        assertEquals(listOf(NEEDS_COMPILE, NEEDS_COMPILE), onDisk.states(), "on disk: $onDisk")
    }

    /**
     * Control: the same lib bytes (a redeploy of the same build, at a different path) leave it
     * CLEAN. Without this, "always rebuild on start" would pass the tests above.
     */
    @Test
    fun theSameLibLeavesItClean() {
        builtKonstruction()

        seedLibsJar("lib-a-redeployed", "kcsg 0.4.5")
        val info = restart().info

        assertEquals(listOf(CLEAN, CLEAN), info.states(), "same lib. Info: $info")
    }

    /** Built before the lib was recorded at all: unknown, so it is rebuilt (once). */
    @Test
    fun aKonstructionBuiltBeforeTheStampExistedIsRebuilt() {
        builtKonstruction(stampLib = false)

        val info = restart().info

        assertEquals(
            listOf(NEEDS_COMPILE, NEEDS_COMPILE),
            info.states(),
            "unknown lib. Info: $info"
        )
    }

    /**
     * Never compiled (what `WorkspaceImpl.create` writes is CLEAN with nothing built): there is
     * nothing a lib produced, so nothing to invalidate.
     */
    @Test
    fun aKonstructionThatNeverCompiledIsLeftAlone() {
        builtKonstruction(compiled = false)

        seedLibsJar("lib-b", "kcsg 0.5.1")
        val info = restart().info

        assertEquals(listOf(CLEAN, CLEAN), info.states(), "nothing was built. Info: $info")
    }

    /** A stamp that can't be read says nothing about the build, so it is rebuilt. */
    @Test
    fun anUnreadableStampIsRebuilt() {
        for (stamp in listOf("", "not json {")) {
            builtKonstruction()
            File(dir, "lib.id").writeText(stamp)

            val info = restart().info

            assertEquals(
                listOf(NEEDS_COMPILE, NEEDS_COMPILE),
                info.states(),
                "lib.id '$stamp'. Info: $info"
            )
        }
    }
}
