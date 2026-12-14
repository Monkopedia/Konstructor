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

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class BlockableThreadTest {

    private val thread = BlockableThread("blockable-test")

    @AfterTest
    fun tearDown() = thread.close()

    @Test
    fun blockingOffItsOwnThreadIsRefused() {
        // Script code reaches the host only through this thread; a call from anywhere
        // else would block an arbitrary (possibly coroutine) thread, so it must fail loudly.
        val e = assertFailsWith<IllegalStateException> {
            thread.blockForSuspension { "unreachable" }
        }
        assertEquals("Can only block when on thread of this BlockableThread", e.message)
    }

    @Test
    fun blockingOnItsOwnThreadReturnsTheSuspendResult() = runBlocking {
        val result = withContext(thread.dispatcher) {
            thread.blockForSuspension {
                delay(10)
                "value"
            }
        }
        assertEquals("value", result)
    }

    @Test
    fun theSuspendBlockRunsOffTheBlockedThread() = runBlocking {
        // The caller is parked in runBlocking, so the body must run elsewhere or it
        // could never make progress.
        val (caller, body) = withContext(thread.dispatcher) {
            val caller = Thread.currentThread()
            caller to thread.blockForSuspension { Thread.currentThread() }
        }
        assertNotEquals(caller, body)
    }

    @Test
    fun exceptionsFromTheSuspendBlockReachTheCaller() = runBlocking {
        val e = assertFailsWith<IllegalArgumentException> {
            withContext(thread.dispatcher) {
                thread.blockForSuspension { throw IllegalArgumentException("from host") }
            }
        }
        assertEquals("from host", e.message)
    }
}
