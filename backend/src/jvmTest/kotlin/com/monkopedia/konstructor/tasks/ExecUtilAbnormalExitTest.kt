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

import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.io.path.deleteIfExists
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.fail

/**
 * [ExecUtil.executeAndWait] must not leave its child running when it exits abnormally
 * (konstructor#131). The realistic trigger is CompileTask's coroutine being cancelled:
 * `runInterruptible` turns that into an interrupt of the thread blocked waiting on the
 * drains, and before the fix the exception propagated with the child still alive and
 * referenced by nothing.
 */
class ExecUtilAbnormalExitTest {

    @Test
    fun testInterruptedWaitDestroysTheChild() {
        val pidFile = Files.createTempFile("exec-abnormal-exit", ".pid")
        var pid: Long? = null
        try {
            var failure: Throwable? = null
            // `exec` replaces bash with sleep, so the pid written is the direct child's and
            // it stays alive (and silent) until something kills it.
            val caller = thread(isDaemon = true, name = "exec-under-test") {
                try {
                    ExecUtil.executeAndWait("echo \$\$ > $pidFile; exec sleep 300")
                } catch (t: Throwable) {
                    failure = t
                }
            }
            pid = awaitPid(pidFile)
            caller.interrupt()
            caller.join(TIMEOUT_MS)
            assertFalse(caller.isAlive, "executeAndWait ignored the interrupt")
            assertIs<InterruptedException>(failure)

            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (isAlive(pid) && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertFalse(
                isAlive(pid),
                "child $pid still running ${TIMEOUT_MS}ms after executeAndWait was interrupted"
            )
        } finally {
            pid?.let { ProcessHandle.of(it).ifPresent(ProcessHandle::destroyForcibly) }
            pidFile.deleteIfExists()
        }
    }

    companion object {
        private const val TIMEOUT_MS = 10_000L

        private fun isAlive(pid: Long) =
            ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)

        private fun awaitPid(pidFile: Path): Long {
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val text = pidFile.readText()
                if (text.endsWith("\n")) return text.trim().toLong()
                Thread.sleep(20)
            }
            fail("child never wrote its pid to $pidFile")
        }
    }
}
