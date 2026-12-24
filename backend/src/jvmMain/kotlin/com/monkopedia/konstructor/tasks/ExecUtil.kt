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

import com.monkopedia.hauler.CallSign
import com.monkopedia.hauler.asAsync
import com.monkopedia.hauler.debug
import com.monkopedia.hauler.error
import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.info
import com.monkopedia.ksrpc.ErrorListener
import com.monkopedia.ksrpc.channels.Connection
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.sockets.asConnection
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ExecUtil {
    @OptIn(DelicateCoroutinesApi::class)
    private val hauler by lazy { hauler().asAsync(GlobalScope) }

    data class ExecResult(val stdOut: String, val stdErr: String, val returnCode: Int)

    fun executeAndWait(command: String): ExecResult {
        val rt = Runtime.getRuntime()
        hauler.debug("Executing: $command")
        val commands = arrayOf(
            "bash",
            "-c",
            command
        )
        val proc = rt.exec(commands)
        try {
            // Both pipes have to be drained while the child is still running. Once either one
            // fills the OS pipe buffer (65536 bytes on Linux) the child blocks in write() and
            // never exits, so waiting first deadlocks for anything but a quiet command
            // (konstructor#125). ExecProcess below pumps its stderr for the same reason.
            val stdOut = proc.inputStream.drainAsync("stdout")
            val stdErr = proc.errorStream.drainAsync("stderr")
            return ExecResult(stdOut.get(), stdErr.get(), proc.waitFor()).also {
                hauler.debug("Done executing: $command (${it.returnCode})")
            }
        } finally {
            // Reached with the child still running only on an abnormal exit: a failed drain,
            // or — the usual case — CompileTask's coroutine being cancelled, which
            // runInterruptible delivers as an interrupt mid-wait. Nothing else holds the
            // process, so leaving it here leaks a running kotlinc (konstructor#131).
            if (proc.isAlive) proc.destroyTree()
        }
    }

    /**
     * Kills this process and everything it forked. The commands here run under `bash -c`,
     * and launchers like `kotlin`/`kotlinc` fork further JVMs, so [Process.destroyForcibly]
     * alone kills only the top bash and leaves the real work running. Descendants go before
     * the root so newly-forked children can't be reparented away mid-teardown.
     */
    private fun Process.destroyTree() {
        runCatching { toHandle().descendants().forEach { it.destroyForcibly() } }
            .onFailure { hauler.error("Failed to kill descendants of pid ${pid()}", it) }
        destroyForcibly()
    }

    private fun InputStream.drainAsync(name: String): FutureTask<String> =
        FutureTask(Callable { bufferedReader().use(BufferedReader::readText) }).also { drain ->
            thread(isDaemon = true, name = "exec-$name", block = drain::run)
        }

    class ExecProcess(private val proc: Process) {
        private val parentJob = SupervisorJob()

        /**
         * Nothing from this process's plumbing may reach the global handler.
         *
         * [parentJob] is a [SupervisorJob] with no handler of its own, so a child that
         * throws does not cancel its siblings — it goes straight to the JVM's default
         * uncaught-exception handler instead, where nothing connects it back to this
         * class. In CI that surfaced as an unrelated test failing with
         * `UncaughtExceptionsBeforeTest` and a stack trace pointing at this file
         * (konstructor#101). Anything unexpected is logged here instead, naming its
         * actual source.
         */
        private val exceptionHandler = CoroutineExceptionHandler { _, thrown ->
            if (thrown !is CancellationException) {
                hauler.error("Uncaught failure in subprocess plumbing", thrown)
            }
        }
        val parentScope = CoroutineScope(
            parentJob + Dispatchers.IO + exceptionHandler + (
                CallSign.threadLoggingName?.let(::CallSign)
                    ?: EmptyCoroutineContext
                )
        )
        val exitCode = CompletableDeferred<Int>()
        val connection = CompletableDeferred<Connection<String>>()

        init {
            parentScope.launch {
                try {
                    proc.errorStream.copyTo(System.err)
                } catch (t: CancellationException) {
                    // That's fine.
                } catch (t: IOException) {
                    // Also fine, and the normal way this pump ends: the waitFor coroutine
                    // below closes the process streams once it exits, and a read that was
                    // blocked at that moment wakes with "Stream closed". The process ending
                    // is not an error, so catching only CancellationException here left an
                    // ordinary outcome escaping as an uncaught exception (konstructor#101).
                }
            }
            parentScope.launch {
                try {
                    connection.complete(
                        (proc.inputStream to proc.outputStream).asConnection(
                            ksrpcEnvironment {
                                errorListener = ErrorListener { t ->
                                    if (t !is CancellationException) {
                                        t.printStackTrace()
                                    }
                                }
                            }
                        )
                    )
                } catch (t: CancellationException) {
                    // That's fine.
                } catch (t: IOException) {
                    // Same shutdown race as the stderr pump above: the streams this is
                    // built on are closed when the process exits. Leave `connection`
                    // uncompleted — callers already handle a process that died before it
                    // could be attached to.
                    //
                    // Logged, unlike the stderr pump, because the two failures are not
                    // equally expected here. `connection` is awaited in one place
                    // (ScriptManager, inside withTimeout), so a GENUINE I/O failure while
                    // attaching would otherwise present only as a timeout with the cause
                    // discarded and no trace anywhere. Debug level keeps the ordinary
                    // shutdown case from being noise.
                    hauler.debug("Process streams closed before the channel attached: ${t.message}")
                }
            }
            parentScope.launch {
                val returnCode = withContext(Dispatchers.IO) {
                    proc.waitFor()
                }.also {
                    proc.errorStream.close()
                    proc.outputStream.close()
                    proc.inputStream.close()
                }
                exitCode.complete(returnCode)
                hauler.debug("Done executing: ($returnCode)")
                parentJob.cancel()
            }
        }

        fun kill() {
            // The command is `bash -c "kotlin ... ContentKt"`, and the `kotlin` launcher is
            // itself a bash script that forks `kotlinc`, which forks the actual `java` process.
            // destroyForcibly() only kills the top bash; the grandchild JVM survives, keeps the
            // stdout pipe open, and the host's ksrpc receive loop never sees EOF — so any
            // in-flight call() hangs indefinitely even though proc.waitFor() (the direct child)
            // has already returned. Kill the whole descendant tree so the pipe actually closes
            // and ksrpc#200's connection-death wakeup can fire.
            proc.destroyTree()
        }
    }

    fun executeWithChannel(command: String): ExecProcess {
        val rt = Runtime.getRuntime()
        hauler.info("Executing: $command")
        val commands = arrayOf("bash", "-c", command)
        return ExecProcess(rt.exec(commands))
    }
}
