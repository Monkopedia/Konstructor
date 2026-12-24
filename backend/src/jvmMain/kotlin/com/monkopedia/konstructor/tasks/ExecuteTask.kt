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

import com.monkopedia.hauler.debug
import com.monkopedia.hauler.error
import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.info
import com.monkopedia.konstructor.Config
import com.monkopedia.konstructor.RenderedTargets
import com.monkopedia.konstructor.common.MessageImportance
import com.monkopedia.konstructor.common.TaskMessage
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus.FAILURE
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.lib.BuildService
import com.monkopedia.konstructor.lib.ScriptService
import com.monkopedia.konstructor.lib.TargetStatus
import com.monkopedia.konstructor.lib.TargetStatus.BUILT
import com.monkopedia.konstructor.lib.TargetStatus.ERROR
import com.monkopedia.konstructor.lib.statusFlow
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.selects.select

class ExecuteTask(
    private val config: Config,
    private val script: ScriptService,
    private val extraTargets: List<String>,
    /**
     * Exit signal for the script subprocess, if the caller has one (see
     * [com.monkopedia.konstructor.hostservices.ScriptManager.getScriptWithExit]).
     *
     * The per-target status wait below parks in `statusFlow().firstOrNull()`, which suspends
     * in the flow's `awaitClose()` until the subprocess pushes a terminal BUILT/ERROR status.
     * If the subprocess hangs and is force-killed, ksrpc wakes pending *calls* but not this
     * parked flow — there's no outstanding call to wake. Racing the wait against this
     * `Deferred` lets the kill surface as a FAILURE promptly instead of hanging until some
     * unrelated timeout. Null callers (e.g. the recursive sub-script path) keep the prior
     * behavior.
     */
    private val subprocessExit: Deferred<Int>? = null
) {
    private val hauler by lazy { hauler() }
    suspend fun execute(): Pair<TaskResult, RenderedTargets> {
        val messages = mutableListOf<TaskMessage>()
        var isSuccessful = true
        val exports = script.listTargets(onlyExports = true)
        val allTargets = script.listTargets(onlyExports = false).map { it.name }
        val validExtraTargets = extraTargets.filter { it in allTargets }
        val attemptedTargets = (exports.map { it.name } + validExtraTargets).distinct()
        val builtTargets = mutableListOf<String>()
        for (export in attemptedTargets) {
            hauler.debug("Starting building $export")
            val exportService = script.buildTarget(export)
            val status = awaitTerminalStatus(export, exportService)

            val targetBuilt = status == BUILT
            // Accumulate — one failed target must fail the whole render. This previously
            // ASSIGNED (`isSuccessful = status == BUILT`), i.e. last-target-wins: with a live
            // subprocess, target A failing then target B succeeding reported SUCCESS (#81).
            isSuccessful = isSuccessful && targetBuilt
            if (targetBuilt) {
                // Only targets that actually built are reported. The caller derives dirty
                // state from this list, so a failed target must be left out of it to stay
                // NEEDS_EXEC and be retried by a later render (#104).
                builtTargets += export
            } else {
                val trace = runCatching { exportService.getErrorTrace() }.getOrNull()
                hauler.error("Error: $trace")
                // Surface the execute-phase error to the UI. The trace is a runtime error,
                // not kotlinc output, and CompileTask.parseErrors() keeps only kotlinc-format
                // lines — routing the trace through it would filter it to nothing, which is
                // why the old write-never `errors` StringBuilder always yielded empty
                // messages (#81). Build the TaskMessage directly instead.
                messages += TaskMessage(
                    message = trace?.takeIf { it.isNotBlank() }
                        ?: "Target '$export' failed to build (no error trace available).",
                    importance = MessageImportance.ERROR
                )
            }
            runCatching { exportService.close() }
                .onFailure { hauler.error("Failed closing export service for $export", it) }
            hauler.debug("Done with $export")
            if (!targetBuilt && subprocessExit?.isCompleted == true) {
                // The subprocess is gone; remaining targets can't build. Stop here.
                break
            }
        }
        try {
            script.closeService(Unit)
        } catch (t: Throwable) {
            // Closing up, thats fin.
        }
        try {
            script.close()
        } catch (t: Throwable) {
            // Closing up, thats fin.
        }
        return TaskResult(
            builtTargets,
            if (isSuccessful) SUCCESS else FAILURE,
            messages
        ) to RenderedTargets(allTargets, attemptedTargets)
    }

    /**
     * Wait for [exportService] to reach a terminal BUILT/ERROR status, returning null if the
     * flow ends without one.
     *
     * When [subprocessExit] is supplied, the wait is raced against the subprocess dying: a
     * hung build that gets force-killed completes [subprocessExit] (rather than ever emitting
     * a terminal status), and we report ERROR so [execute] surfaces a FAILURE promptly instead
     * of parking forever in the status flow's `awaitClose()`.
     */
    private suspend fun awaitTerminalStatus(
        export: String,
        exportService: BuildService
    ): TargetStatus? {
        val statusFlow = exportService.statusFlow().onEach {
            hauler.info("Current status $it")
        }.filter { it in listOf(BUILT, ERROR) }
        val exit = subprocessExit ?: return statusFlow.firstOrNull()
        return coroutineScope {
            // The status collector runs as a child of this scope; whichever branch loses the
            // select is cancelled when the scope returns, so no collector is leaked.
            val statusJob = async { statusFlow.firstOrNull() }
            select {
                statusJob.onAwait { it }
                exit.onAwait { exitCode ->
                    statusJob.cancel()
                    hauler.error(
                        "Subprocess exited (code $exitCode) before $export reached a " +
                            "terminal status; reporting build failure"
                    )
                    ERROR
                }
            }
        }
    }
}
