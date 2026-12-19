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
@file:OptIn(
    DelicateCoroutinesApi::class,
    ExperimentalCoroutinesApi::class,
    ExperimentalSerializationApi::class
)

package com.monkopedia.konstructor

import com.monkopedia.konstructor.common.DirtyState
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.testutil.TestEnvironment
import io.ktor.utils.io.ByteChannel
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.junit.After
import org.junit.Before

class KonstructionControllerImplTest {

    private lateinit var env: TestEnvironment
    private lateinit var controller: KonstructionControllerImpl

    @Before
    fun setUp() {
        env = TestEnvironment()
        env.createWorkspaceDir("ws1", "Test")
        createKonstructionInfo("ws1", "k1", "test-k")
        controller = KonstructionControllerImpl(env.config, "ws1", "k1", Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        env.close()
    }

    private fun createKonstructionInfo(workspaceId: String, id: String, name: String) {
        val dir = File(env.tempDir, "$workspaceId/$id")
        dir.mkdirs()
        val info = KonstructionInfo(
            Konstruction(name = name, workspaceId = workspaceId, id = id),
            DirtyState.CLEAN
        )
        File(dir, "info.json").outputStream().use {
            env.config.json.encodeToStream(info, it)
        }
    }

    @Test
    fun testReadEmptyContent() = runBlocking {
        val result = controller.read()
        assertEquals("", result)
        Unit
    }

    @Test
    fun testWriteAndRead() = runBlocking {
        controller.write("hello")
        val result = controller.read()
        assertEquals("hello", result)
        Unit
    }

    @Test
    fun testInfoLoadsFromFile() {
        assertEquals("test-k", controller.info.konstruction.name)
    }

    @Test
    fun testPathsPointToCorrectDir() {
        assertEquals("ws1", controller.paths.workspaceId)
        assertEquals("k1", controller.paths.konstructionId)
    }

    @Test
    fun testCopyContentToScript() {
        val userCode = "val x = 1"
        val input = userCode.byteInputStream()
        val output = File(env.tempDir, "test.kt")
        KonstructionControllerImpl.copyContentToScript(input, output)
        val content = output.readText()
        assertTrue(content.contains("fun main"))
        assertTrue(content.contains("val x = 1"))
    }

    /**
     * close() releases the save thread (#134), and only after the saves already launched have
     * landed. The save here is parked on contentFileLock, held by a write still streaming, so
     * its thread is idle while it waits: closing the dispatcher then would reject its resume
     * and drop it.
     */
    @Test
    fun closeFlushesPendingSavesThenReleasesTheSaveThread() = runBlocking {
        val saveDispatcher = newSingleThreadContext("KonstructionControllerImplTest.save")
        val saveThread = withContext(saveDispatcher) { Thread.currentThread() }
        val controller = KonstructionControllerImpl(env.config, "ws1", "k1", saveDispatcher)
        val content = ByteChannel()
        // Undispatched, so the write has taken contentFileLock by the time launch returns.
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { controller.write(content) }

        controller.info = controller.info.copy(dirtyState = DirtyState.NEEDS_COMPILE)
        val closing = async { controller.close() }
        content.close()

        withTimeout(5_000) {
            writing.join()
            closing.await()
        }
        val persisted: KonstructionInfo = controller.paths.infoFile.inputStream().use {
            env.config.json.decodeFromStream(it)
        }
        assertEquals(DirtyState.NEEDS_COMPILE, persisted.dirtyState, "The pending save was dropped")
        saveThread.join(5_000)
        assertFalse(saveThread.isAlive, "close() left the save thread running")
    }

    /**
     * A caller that gives up on close() still gets the thread released. The save is parked on
     * contentFileLock for longer than the caller waits, so the timeout cancels the wait for it.
     */
    @Test
    fun closeReleasesTheSaveThreadWhenTheCallerTimesOut() = runBlocking {
        val saveDispatcher = newSingleThreadContext("KonstructionControllerImplTest.save")
        val saveThread = withContext(saveDispatcher) { Thread.currentThread() }
        val controller = KonstructionControllerImpl(env.config, "ws1", "k1", saveDispatcher)
        val content = ByteChannel()
        val writing = launch(start = CoroutineStart.UNDISPATCHED) { controller.write(content) }
        controller.info = controller.info.copy(dirtyState = DirtyState.NEEDS_COMPILE)

        val closed = withTimeoutOrNull(200) { controller.close() }
        content.close()
        withTimeout(5_000) { writing.join() }

        assertEquals(null, closed, "close() should have waited on the parked save and timed out")
        saveThread.join(5_000)
        assertFalse(saveThread.isAlive, "A timed-out close() left the save thread running")
    }
}
