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
package com.monkopedia.konstructor.lib.logging

import com.monkopedia.hauler.Garage
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.Logger
import org.slf4j.helpers.BasicMarkerFactory

class HaulerLoggerTest {

    @Test
    fun oneArgumentFillsThePlaceholder() {
        assertEquals("loaded model", logged { info("loaded {}", "model") })
    }

    @Test
    fun twoArgumentsFillThePlaceholders() {
        assertEquals("a=1 b=2", logged { warn("a={} b={}", 1, 2) })
    }

    @Test
    fun varargsFillThePlaceholders() {
        assertEquals("1, 2, 3", logged { error("{}, {}, {}", 1, 2, 3) })
    }

    @Test
    fun markerOverloadsFillThePlaceholders() {
        val marker = BasicMarkerFactory().getMarker("m")
        assertEquals("marked x", logged { info(marker, "marked {}", "x") })
    }

    @Test
    fun aTrailingThrowableIsTheExceptionNotAnArgument() {
        val message = logged {
            warn("compile of {} failed", "part", IllegalStateException("boom"))
        }
        val lines = message.lines()
        assertEquals("compile of part failed", lines.first())
        assertTrue(
            lines[1].startsWith("java.lang.IllegalStateException: boom"),
            "stack trace should follow the message: $message"
        )
    }

    @Test
    fun aLoneThrowableIsTheExceptionEvenWithAPlaceholder() {
        // SLF4J's convention: a last-argument Throwable is always the exception, so it
        // is appended as a stack trace and its placeholder stays unfilled.
        val lines = logged { info("saw {}", IllegalStateException("boom")) }.lines()
        assertEquals("saw {}", lines.first())
        assertEquals("java.lang.IllegalStateException: boom", lines[1])
    }

    @Test
    fun aThrowableTypedAsAnyThroughTheOneArgumentOverloadIsTheException() {
        // info(String, Object): SLF4J hands the Throwable over as an argument here.
        val e: Any = IllegalStateException("boom")
        val lines = logged { info("saw {}", e) }.lines()
        assertEquals("saw {}", lines.first())
        assertEquals("java.lang.IllegalStateException: boom", lines[1])
    }

    @Test
    fun aThrowableTypedAsAnyThroughTheMarkerOneArgumentOverloadIsTheException() {
        val marker = BasicMarkerFactory().getMarker("m")
        val e: Any = IllegalStateException("boom")
        val lines = logged { error(marker, "saw {}", e) }.lines()
        assertEquals("saw {}", lines.first())
        assertEquals("java.lang.IllegalStateException: boom", lines[1])
    }

    @Test
    fun twoThrowablesFillThePlaceholderAndKeepTheLastAsTheException() {
        val lines = logged {
            warn("{} then", IllegalStateException("first"), IllegalStateException("second"))
        }.lines()
        assertEquals("java.lang.IllegalStateException: first then", lines.first())
        assertEquals("java.lang.IllegalStateException: second", lines[1])
    }

    @Test
    fun anEscapedPlaceholderIsLiteral() {
        assertEquals("literal {} then v", logged { info("literal \\{} then {}", "v") })
    }

    @Test
    fun nullArgumentsRenderAsNull() {
        assertEquals("value null", logged { info("value {}", null as Any?) })
    }

    @Test
    fun missingArgumentsLeaveThePlaceholder() {
        assertEquals("x and {}", logged { info("{} and {}", "x") })
    }

    @Test
    fun extraArgumentsAreIgnored() {
        assertEquals("1", logged { info("{}", 1, 2) })
    }

    @Test
    fun percentSignsAreNotFormatDirectives() {
        assertEquals("50% of 4", logged { info("50% of {}", 4) })
        assertEquals("%s stays", logged { info("%s stays", "unused") })
    }

    @Test
    fun aMessageWithoutArgumentsIsUntouched() {
        assertEquals("plain {} %s", logged { info("plain {} %s") })
    }

    /** Logs [log] on a uniquely named thread and returns the message hauler delivered. */
    private fun logged(log: Logger.() -> Unit): String = runBlocking {
        val threadName = "hauler-logger-test-${counter.incrementAndGet()}"
        val delivery = async(start = UNDISPATCHED) {
            withTimeout(5_000) { Garage.deliveries.first { it.threadName == threadName } }
        }
        val logger = HaulerLogger("HaulerLoggerTest", this)
        var failure: Throwable? = null
        thread(name = threadName) {
            try {
                logger.log()
            } catch (t: Throwable) {
                failure = t
            }
        }.join()
        failure?.let {
            delivery.cancel()
            throw it
        }
        delivery.await().message
    }

    private companion object {
        val counter = AtomicInteger()
    }
}
