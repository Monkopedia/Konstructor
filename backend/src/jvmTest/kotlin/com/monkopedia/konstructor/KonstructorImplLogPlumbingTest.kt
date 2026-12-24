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
package com.monkopedia.konstructor

import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.info
import com.monkopedia.konstructor.testutil.TestEnvironment
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * konstructor#130: [KonstructorImpl] routes the process-wide hauler `Garage` to stdout. An
 * instance that outlived its test kept doing so for every later test in the JVM — once per leaked
 * instance — which put 37 MB of another class's stack traces into `CompileTaskTest`'s result XML.
 * Its log plumbing must end with the lifetime it is given.
 */
class KonstructorImplLogPlumbingTest {

    private val log = hauler("KonstructorImplLogPlumbingTest")

    @Test
    fun `log plumbing stops writing to stdout once its lifetime ends`() = runBlocking {
        val captured = ByteArrayOutputStream()
        val originalOut = System.out
        System.setOut(PrintStream(TeeStream(originalOut, captured), true))
        try {
            val env = TestEnvironment()
            KonstructorImpl(env.config, env.lifetime)

            // Positive control: while alive the plumbing does reach stdout, so the absence
            // asserted below is the plumbing being gone, not capture that cannot see it. The
            // plumbing subscribes asynchronously and the Garage drops what nobody collects yet,
            // so keep emitting until a line lands.
            val start = TimeSource.Monotonic.markNow()
            while (LIVE !in captured.toString() && start.elapsedNow() < 10.seconds) {
                log.info(LIVE)
                delay(50.milliseconds)
            }
            assertTrue(LIVE in captured.toString(), "a live instance must log to stdout")

            env.close()
            env.lifetime.join()

            log.info(AFTER_CLOSE)
            delay(500.milliseconds)
            assertFalse(
                AFTER_CLOSE in captured.toString(),
                "an instance whose lifetime has ended must not keep logging to stdout"
            )
        } finally {
            System.setOut(originalOut)
        }
    }

    private class TeeStream(private val a: OutputStream, private val b: OutputStream) :
        OutputStream() {
        override fun write(byte: Int) {
            a.write(byte)
            b.write(byte)
        }

        override fun write(bytes: ByteArray, off: Int, len: Int) {
            a.write(bytes, off, len)
            b.write(bytes, off, len)
        }

        override fun flush() {
            a.flush()
            b.flush()
        }
    }

    private companion object {
        const val LIVE = "log-plumbing-guard: live"
        const val AFTER_CLOSE = "log-plumbing-guard: after close"
    }
}
