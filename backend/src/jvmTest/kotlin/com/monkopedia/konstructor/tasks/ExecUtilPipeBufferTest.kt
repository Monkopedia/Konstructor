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

import java.util.concurrent.TimeUnit.MILLISECONDS
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * [ExecUtil.executeAndWait] used to call `waitFor()` with the child's stdout and stderr
 * pipes undrained, so any command emitting more than the OS pipe buffer (65536 bytes on
 * Linux) blocked in `write()` forever and the call never returned (konstructor#125).
 *
 * The volumes here straddle that buffer: [BELOW_PIPE_BUFFER] fits and returned even
 * before the fix, [ABOVE_PIPE_BUFFER] does not. They are deliberately small — the point
 * is crossing the threshold, not stressing memory — and none of the output is ever
 * printed, only measured.
 *
 * Both volumes are only meaningful against this host's real pipe capacity, so each test
 * first checks its side of the straddle (konstructor#131). Linux sizes a pipe at 16 pages:
 * on a 64 KiB-page kernel that is 1 MiB, [ABOVE_PIPE_BUFFER] would fit, and the "above"
 * tests would pass against completely unfixed code while looking exactly like a real pass.
 */
class ExecUtilPipeBufferTest {

    @Test
    fun testOutputBelowPipeBufferIsReturned() {
        assertBelowFitsPipe()
        val result = executeWithin(TIMEOUT_MS, emit(BELOW_PIPE_BUFFER, toStdErr = false))
        assertEquals(BELOW_PIPE_BUFFER, result.stdOut.length)
        assertEquals("", result.stdErr)
        assertEquals(0, result.returnCode)
    }

    @Test
    fun testOutputAbovePipeBufferIsReturned() {
        assertAboveOverflowsPipe()
        val result = executeWithin(TIMEOUT_MS, emit(ABOVE_PIPE_BUFFER, toStdErr = false))
        assertEquals(ABOVE_PIPE_BUFFER, result.stdOut.length)
        assertEquals("", result.stdErr)
        assertEquals(0, result.returnCode)
    }

    @Test
    fun testErrorOutputAbovePipeBufferIsReturned() {
        assertAboveOverflowsPipe()
        val result = executeWithin(TIMEOUT_MS, emit(ABOVE_PIPE_BUFFER, toStdErr = true))
        assertEquals("", result.stdOut)
        assertEquals(ABOVE_PIPE_BUFFER, result.stdErr.length)
        assertEquals(0, result.returnCode)
    }

    @Test
    fun testBothStreamsAbovePipeBufferStayDistinct() {
        assertAboveOverflowsPipe()
        val command = "${emit(ABOVE_PIPE_BUFFER, toStdErr = false)}; " +
            "${emit(ABOVE_PIPE_BUFFER, toStdErr = true)}; exit 3"
        val result = executeWithin(TIMEOUT_MS, command)
        assertEquals(ABOVE_PIPE_BUFFER, result.stdOut.length)
        assertEquals(ABOVE_PIPE_BUFFER, result.stdErr.length)
        assertEquals(3, result.returnCode)
    }

    companion object {
        private const val BELOW_PIPE_BUFFER = 65000
        private const val ABOVE_PIPE_BUFFER = 66000
        private const val TIMEOUT_MS = 30_000L
        private const val PIPE_PROBE_MS = 5_000L

        private val belowFitsPipe by lazy { fitsUndrainedPipe(BELOW_PIPE_BUFFER) }
        private val aboveFitsPipe by lazy { fitsUndrainedPipe(ABOVE_PIPE_BUFFER) }

        private fun assertBelowFitsPipe() =
            assertTrue(belowFitsPipe, "$BELOW_PIPE_BUFFER bytes no longer fit an undrained pipe")

        /**
         * The probe reads "still running after [PIPE_PROBE_MS]" as "blocked on a full pipe",
         * which is also what a probe that was merely slow looks like. So the overflow verdict
         * only counts alongside the same probe seeing [BELOW_PIPE_BUFFER] exit in time, and
         * each above test checks both itself rather than relying on the below test also
         * running.
         */
        private fun assertAboveOverflowsPipe() {
            assertBelowFitsPipe()
            assertFalse(
                aboveFitsPipe,
                "$ABOVE_PIPE_BUFFER bytes fit an undrained pipe on this host, so this test " +
                    "cannot tell a drained executeAndWait from a deadlocking one; raise " +
                    "ABOVE_PIPE_BUFFER past the pipe capacity"
            )
        }

        /**
         * Whether a child writing [bytes] into a stdout pipe that nobody reads can exit:
         * the pipe capacity, measured with the same command and plumbing executeAndWait
         * gets, rather than assumed.
         */
        private fun fitsUndrainedPipe(bytes: Int): Boolean {
            val proc = ProcessBuilder("bash", "-c", emit(bytes, toStdErr = false)).start()
            try {
                return proc.waitFor(PIPE_PROBE_MS, MILLISECONDS)
            } finally {
                proc.destroyForcibly()
            }
        }

        /**
         * A command writing exactly [bytes] printable characters to one stream, using only
         * bash builtins. External tools may enlarge the pipe they write to: Ubuntu 26.04's
         * uutils `head` raises it to the 1 MiB `pipe-max-size`, so `head -c 66000` into an
         * undrained pipe exits and the "above" volume no longer overflows anything.
         */
        private fun emit(bytes: Int, toStdErr: Boolean) =
            "printf -v s '%${bytes}s' ''; printf '%s' \"\${s// /x}\"" +
                if (toStdErr) " 1>&2" else ""

        /**
         * Runs [command] on a throwaway thread so a deadlocked
         * [ExecUtil.executeAndWait] fails this test instead of hanging the whole suite.
         */
        private fun executeWithin(timeoutMs: Long, command: String): ExecUtil.ExecResult {
            var result: ExecUtil.ExecResult? = null
            var failure: Throwable? = null
            thread(isDaemon = true, name = "exec-under-test") {
                try {
                    result = ExecUtil.executeAndWait(command)
                } catch (t: Throwable) {
                    failure = t
                }
            }.join(timeoutMs)
            failure?.let { throw it }
            return result
                ?: fail("executeAndWait did not return within ${timeoutMs}ms for: $command")
        }
    }
}
