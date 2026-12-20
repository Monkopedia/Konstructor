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
package com.monkopedia.konstructor.lib

import java.io.Closeable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking

internal class BlockableThread(label: String) : Closeable {
    private val threadLocal = ThreadLocal.withInitial { false }

    @OptIn(DelicateCoroutinesApi::class)
    private val executorDispatcher = newSingleThreadContext(label).also {
        it.executor.execute {
            threadLocal.set(true)
        }
    }

    /**
     * Dispatches onto this thread, refusing any coroutine started from inside
     * [blockForSuspension]: the thread is parked until that block returns, so such a
     * coroutine could never run and the caller would deadlock.
     */
    val dispatcher: CoroutineDispatcher = object : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext): Boolean {
            check(context[BlockingElement]?.thread !== this@BlockableThread) {
                "Cannot return to source dispatcher while blocking ${this@BlockableThread}"
            }
            return true
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) =
            executorDispatcher.dispatch(context, block)
    }

    /**
     * Acts like a [kotlinx.coroutines.runBlocking] except will only activate if on this thread
     * and throws an [IllegalStateException] if called from any other thread.
     */
    fun <T> blockForSuspension(exec: suspend () -> T): T {
        if (!threadLocal.get()) {
            throw IllegalStateException("Can only block when on thread of this BlockableThread")
        }
        return runBlocking(BlockingElement(this) + Dispatchers.IO) {
            exec()
        }
    }

    override fun close() = executorDispatcher.close()

    private class BlockingElement(val thread: BlockableThread) :
        AbstractCoroutineContextElement(BlockingElement) {
        companion object Key : CoroutineContext.Key<BlockingElement>
    }
}
