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
package com.monkopedia.konstructor.tasks

import com.monkopedia.konstructor.testutil.TestEnvironment
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * #181: two first callers of [LibsJar.getLibsIdentity] used to extract `lib.jar` in place at
 * the same time, so one could hash the file while the other had truncated and half-rewritten it,
 * and that wrong identity stayed cached for the life of the process.
 */
class LibsJarTest {

    private val content = ByteArray(64 * 1024) { (it * 31).toByte() }
    private val expected = MessageDigest.getInstance("SHA-256").digest(content)
        .joinToString("") { "%02x".format(it) }.take(16)

    private lateinit var env: TestEnvironment
    private val originalResource = LibsJar.openLibResource

    @BeforeTest
    fun setUp() {
        env = TestEnvironment()
        TestEnvironment.resetLibsJarCache()
    }

    @AfterTest
    fun tearDown() {
        LibsJar.openLibResource = originalResource
        env.close()
    }

    @Test
    fun concurrentFirstCallsCacheTheIdentityOfTheCompleteJar() {
        val firstWritten = CountDownLatch(1)
        val secondHalfWritten = CountDownLatch(1)
        val firstDone = CountDownLatch(1)
        val opens = AtomicInteger()
        // The first extraction writes every byte, then holds its close until the second has
        // truncated the file and rewritten half of it, which is the window the race lives in.
        // The second holds at its halfway point until the first has hashed.
        LibsJar.openLibResource = {
            if (opens.getAndIncrement() == 0) {
                PacedStream(content, content.size) {
                    firstWritten.countDown()
                    secondHalfWritten.await(2, TimeUnit.SECONDS)
                }
            } else {
                PacedStream(content, content.size / 2) {
                    secondHalfWritten.countDown()
                    firstDone.await(10, TimeUnit.SECONDS)
                }
            }
        }

        val results = arrayOfNulls<String>(2)
        val first = thread {
            try {
                results[0] = LibsJar.getLibsIdentity(env.config)
            } finally {
                firstDone.countDown()
            }
        }
        firstWritten.await(10, TimeUnit.SECONDS)
        val second = thread { results[1] = LibsJar.getLibsIdentity(env.config) }
        first.join(15_000)
        second.join(15_000)

        assertEquals(expected, results[0], "first caller's identity")
        assertEquals(expected, results[1], "second caller's identity")
        assertEquals(expected, LibsJar.getLibsIdentity(env.config), "cached identity")
    }

    /**
     * Serves [bytes], running [pause] once every byte before [pauseAt] has been handed out
     * (and so written by the caller's copy loop) and before any byte after it.
     */
    private class PacedStream(
        bytes: ByteArray,
        private val pauseAt: Int,
        private val pause: () -> Unit
    ) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)
        private var served = 0
        private var paused = false

        override fun read(): Int {
            val buf = ByteArray(1)
            return if (read(buf, 0, 1) < 0) -1 else buf[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (served >= pauseAt && !paused) {
                paused = true
                pause()
            }
            val limit = if (served < pauseAt) minOf(len, pauseAt - served) else len
            return delegate.read(b, off, limit).also { if (it > 0) served += it }
        }
    }
}
