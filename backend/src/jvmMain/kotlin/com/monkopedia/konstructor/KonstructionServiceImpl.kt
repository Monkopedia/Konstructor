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

import com.monkopedia.hauler.CallSign
import com.monkopedia.hauler.Shipper
import com.monkopedia.hauler.error
import com.monkopedia.hauler.hauler
import com.monkopedia.konstructor.common.DirtyState
import com.monkopedia.konstructor.common.DirtyState.CLEAN
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.DirtyState.NEEDS_EXEC
import com.monkopedia.konstructor.common.DirtyState.RENDER_FAILED
import com.monkopedia.konstructor.common.KonstructionCallbacks
import com.monkopedia.konstructor.common.KonstructionCallbacks.CONTENT_CHANGE
import com.monkopedia.konstructor.common.KonstructionCallbacks.DIRTY_CHANGE
import com.monkopedia.konstructor.common.KonstructionCallbacks.INFO_CHANGE
import com.monkopedia.konstructor.common.KonstructionCallbacks.RENDER_CHANGE
import com.monkopedia.konstructor.common.KonstructionCallbacks.TARGET_CHANGE
import com.monkopedia.konstructor.common.KonstructionCallbacks.TASK_COMPLETE
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.KonstructionListener
import com.monkopedia.konstructor.common.KonstructionRender
import com.monkopedia.konstructor.common.KonstructionService
import com.monkopedia.konstructor.common.KonstructionTarget
import com.monkopedia.konstructor.common.LspStatus
import com.monkopedia.konstructor.common.TaskMessage
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus.FAILURE
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.logging.LoggingService
import com.monkopedia.konstructor.logging.WarehouseWrapper
import com.monkopedia.konstructor.logging.callContext
import com.monkopedia.konstructor.lsp.BridgeLanguageServer
import com.monkopedia.konstructor.lsp.KotlinLspProcess
import com.monkopedia.lsp.KsrpcLanguageClient
import com.monkopedia.lsp.KsrpcLanguageServer
import io.ktor.utils.io.ByteReadChannel
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Upper bound on a single compile/konstruct/listener-callback before it's cancelled. */
private val callTimeout = 120.seconds

/** Reported by `konstruct` when there was nothing to render and nothing had ever been built. */
private const val NOTHING_RENDERED =
    "Nothing was built: this konstruction has no render yet. Compile it first."

class KonstructionServiceImpl(
    private val config: Config,
    private val workspaceId: String,
    private val id: String,
    private val warehouseWrapper: WarehouseWrapper,
    private val onClose: suspend () -> Unit
) : KonstructionService,
    LoggingService {
    private val konstructionController = KonstructorManager(config).controllerFor(workspaceId, id)
    private val listenerLock = Mutex()
    private val listeners = mutableMapOf<String, ListenerHandler>()
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    override val serviceName: String
        get() = "KonstructionService"

    /**
     * Snapshots the current listeners under [listenerLock] and invokes [block] on each.
     *
     * The `.toList()` under the lock is load-bearing: it copies the handler set before
     * iterating so the (suspending) callbacks never run while holding the lock and can't
     * hit a concurrent modification of [listeners].
     */
    private suspend inline fun broadcast(block: ListenerHandler.() -> Unit) {
        listenerLock.withLock { listeners.values.toList() }.forEach { it.block() }
    }

    /**
     * Fire-and-forget shell shared by the `request*` methods: launches [block] on [scope]
     * inside a named [callContext], bounded by [callTimeout].
     *
     * A failure is logged by [callContext], under the request's call sign, and then stops here.
     * Nothing awaits this launch, so callContext's rethrow had nowhere to go but the JVM's
     * default uncaught handler (konstructor#107).
     */
    private fun launchRequest(name: String, block: suspend () -> Unit) {
        scope.launch {
            try {
                callContext("$name.launch", baseCallSign = konstructionController.callSign) {
                    withTimeout(callTimeout) {
                        block()
                    }
                }
            } catch (_: Throwable) {
                // Already logged by callContext; nothing awaits this launch.
            }
        }
    }

    override suspend fun getShipper(u: Unit): Shipper {
        val info = konstructionController.info.konstruction
        return warehouseWrapper.getScoped(
            "${info.workspaceId}.${info.id}",
            info.name
        )
    }

    override suspend fun lsp(client: KsrpcLanguageClient): KsrpcLanguageServer =
        callContext("lsp", baseCallSign = konstructionController.callSign) {
            // Phase 2 (epic #35): a real bridge from this nested-ksrpc leg to a warm
            // JetBrains kotlin-lsp subprocess. The editor's [client] (passed as a ksrpc
            // param, so its publishDiagnostics channel rides the same WebSocket) is
            // stashed and the bridge forwards real kcsg-aware diagnostics to it.
            //
            // Still wholly flag-gated on the frontend (lspEnabled, default ON since
            // 2026-08-21 — the flag still exists, only its default moved) and the
            // bridge degrades to an inert server when no kotlin-lsp binary is configured
            // (CI), so the absence of the engine never crashes konstructor.
            BridgeLanguageServer(config, workspaceId, id, client)
        }

    // The engine is one per backend, so every konstruction reports the same thing (#159).
    override suspend fun lspStatus(u: Unit): LspStatus = KotlinLspProcess.forConfig(config).status()

    override suspend fun close() =
        callContext("close", baseCallSign = konstructionController.callSign) {
            super.close()
            job.cancel()
            onClose()
        }

    override suspend fun getName(u: Unit): String =
        callContext("getName", baseCallSign = konstructionController.callSign) {
            konstructionController.info.konstruction.name
        }

    override suspend fun setName(name: String) =
        callContext("setName", baseCallSign = konstructionController.callSign) {
            val info = konstructionController.info
            val newInfo = info.copy(
                konstruction = info.konstruction.copy(name = name)
            )
            konstructionController.info = newInfo
            broadcast {
                onInfoChanged(newInfo, emptyList())
            }
        }

    override suspend fun getInfo(u: Unit): KonstructionInfo =
        callContext("getInfo", baseCallSign = konstructionController.callSign) {
            konstructionController.info
        }

    override suspend fun fetch(u: Unit): String =
        callContext("fetch", baseCallSign = konstructionController.callSign) {
            konstructionController.read()
        }

    override suspend fun set(content: String) =
        callContext("set", baseCallSign = konstructionController.callSign) {
            var changedTargets = mutableListOf<KonstructionTarget>()
            val newInfo = konstructionController.editLock.withLock {
                konstructionController.write(content)
                val info = konstructionController.info
                info.copy(
                    dirtyState = NEEDS_COMPILE,
                    targets = info.targets.map {
                        if (it.state != NEEDS_COMPILE) {
                            it.copy(state = NEEDS_COMPILE).also(changedTargets::add)
                        } else {
                            it
                        }
                    }
                ).also { konstructionController.info = it }
            }
            broadcast {
                onInfoChanged(newInfo, changedTargets, dirtyChanged = false)
                onContentChange()
            }
        }

    override suspend fun setBinary(content: ByteReadChannel) =
        callContext("setBinary", baseCallSign = konstructionController.callSign) {
            konstructionController.write(content)
        }

    override suspend fun compile(u: Unit): TaskResult =
        callContext("compile", baseCallSign = konstructionController.callSign) {
            val info = konstructionController.info
            if (info.dirtyState == NEEDS_COMPILE) {
                konstructionController.compileAndRecord()?.let { (before, after) ->
                    broadcast {
                        onInfoChanged(after, after.targets - before.targets.toSet())
                    }
                }
            } else if (info.dirtyState == NEEDS_EXEC) {
                // Compiled but never rendered: what `findScript` leaves an import after a lib
                // upgrade (#176). The frontend's load sends this compile request and builds only
                // on an info change reading NEEDS_EXEC, so restate it or the viewer stays blank.
                broadcast {
                    onInfoChanged(info, emptyList(), dirtyChanged = false)
                }
            }
            konstructionController.lastCompileResult().also { result ->
                broadcast {
                    onTaskComplete(result)
                }
            }
        }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun register(listener: KonstructionListener): String =
        callContext("register", baseCallSign = konstructionController.callSign) {
            val key = Uuid.random().toString()
            val handler = ListenerHandler(key, this, scope, listener).also {
                it.init()
            }
            listenerLock.withLock { listeners[key] = handler }

            key
        }

    override suspend fun unregister(key: String): Boolean =
        callContext("unregister", baseCallSign = konstructionController.callSign) {
            listenerLock.withLock {
                listeners.remove(key)
            }?.onClose() != null
        }

    override suspend fun konstructed(target: String): String? =
        callContext("konstructed", baseCallSign = konstructionController.callSign) {
            konstructionController.renderFile(target)?.toRelativeString(config.dataDir)
                ?.let { "model/$it" }
        }

    override suspend fun requestCompile(u: Unit): Unit =
        callContext("requestCompile", baseCallSign = konstructionController.callSign) {
            launchRequest("requestCompile") { compile() }
        }

    override suspend fun konstruct(target: String): TaskResult =
        callContext("konstruct", baseCallSign = konstructionController.callSign) {
            konstruct(listOf(target))
        }

    private suspend fun konstruct(targets: List<String>): TaskResult =
        callContext("konstructTargets", baseCallSign = konstructionController.callSign) {
            // Held through the record, so a build requested while this one renders waits and
            // then finds the render done instead of rendering it again (#183). Not editLock:
            // set() must still land during the render, and #187 then keeps it NEEDS_COMPILE.
            konstructionController.renderLock.withLock {
                // Together, under the lock `set()` writes and marks NEEDS_COMPILE under: a source
                // read after the state could already be an edit the render below won't build, and
                // the record would then find it unchanged and put CLEAN over it (#187).
                val (source, info) = konstructionController.editLock.withLock {
                    konstructionController.read() to konstructionController.info
                }
                if (info.dirtyState == NEEDS_EXEC ||
                    info.targets.any { it.name in targets && it.state == NEEDS_EXEC }
                ) {
                    val rendered = konstructionController.render(targets)
                    val lastRender = konstructionController.lastRenderResult()
                    val latestBuilt = lastRender.taskArguments
                    // Onto the info as it is now, and not if an edit landed during the render: the
                    // info read above would put CLEAN over the edit's NEEDS_COMPILE (#187).
                    val recorded = konstructionController.recordUnlessEdited(source) { current ->
                        val existingTargets = current.targets.associateBy { it.name }
                        current.copy(
                            // What the render reported, not an unconditional CLEAN. `ExecuteTask`
                            // fails the whole render when any attempted target errors, so this
                            // says "the last build worked" / "it did not" — and a konstruction
                            // whose render just failed no longer reads CLEAN to
                            // `ScriptHostImpl.findScript` or to anything else treating the flag as
                            // "last build was good" (#117).
                            //
                            // Deliberately NOT NEEDS_EXEC: that is the frontend's auto-build
                            // trigger (`KonstructionViewModel.onInfoChanged`), so a
                            // permanently-failing target would loop render -> fail -> re-request.
                            // RENDER_FAILED carries the failure without asking for a retry; the
                            // retry route is the per-target NEEDS_EXEC below, which the guard's
                            // second clause reads (#104).
                            dirtyState = if (lastRender.status == SUCCESS) CLEAN else RENDER_FAILED,
                            targets = rendered.allTargets.map { target ->
                                val dirtyState = when {
                                    target in latestBuilt -> CLEAN

                                    // Attempted but not built: leave it dirty so the guard above
                                    // lets a later request re-enter render(). Keeping its previous
                                    // state would record a target that had already built as CLEAN
                                    // even though its render just failed, and the retry would be
                                    // skipped in favour of re-broadcasting the stale failure
                                    // (#104).
                                    target in rendered.attemptedTargets -> NEEDS_EXEC

                                    // Untouched by this render, so its state is still whatever it
                                    // was.
                                    else -> existingTargets[target]?.state ?: NEEDS_EXEC
                                }
                                existingTargets[target]?.copy(state = dirtyState)
                                    ?: KonstructionTarget(target, dirtyState)
                            }
                        )
                    }
                    broadcast {
                        recorded?.let { (before, after) ->
                            onInfoChanged(after, after.targets - before.targets.toSet())
                        }
                        // Every attempted target, not only the built ones: render() leaves no STL
                        // for an attempted target that failed to build, so it broadcasts a null
                        // render (konstructed() finds no file) to clear the geometry the editor is
                        // still showing for it.
                        for (attempted in rendered.attemptedTargets) {
                            onRenderChanged(
                                KonstructionRender(
                                    info.konstruction,
                                    attempted,
                                    konstructed(attempted)
                                )
                            )
                        }
                    }
                } else {
                    // Already built, maybe by a build this one waited on, whose broadcasts went
                    // to its own connection's listeners only. Restate the info so this one's
                    // viewer loads the renders instead of staying at NEEDS_EXEC (#183).
                    broadcast {
                        onInfoChanged(info, emptyList(), dirtyChanged = false)
                    }
                }
            }
            renderResult().also { result ->
                broadcast {
                    onTaskComplete(result)
                }
            }
        }

    /**
     * The result to report for a konstruct.
     *
     * Normally that is the last render's result — on the skip path the requested targets are
     * already up to date, so the render that made them clean is the honest answer, and callers
     * rely on an already-built target still reporting SUCCESS.
     *
     * A konstruction that has never rendered has no `result.json` at all, though, and reading
     * it threw [java.io.FileNotFoundException] out of an ordinary `konstruct()` (#120). It
     * can't be reported as an empty success either: nothing was built, and claiming otherwise
     * turns the crash into a quiet wrong answer. Say what actually happened instead.
     */
    private suspend fun renderResult(): TaskResult = if (konstructionController.hasRenderResult()) {
        konstructionController.lastRenderResult()
    } else {
        TaskResult(
            status = FAILURE,
            messages = listOf(TaskMessage(NOTHING_RENDERED))
        )
    }

    override suspend fun requestKonstruct(target: String): Unit =
        callContext("requestKonstruct", baseCallSign = konstructionController.callSign) {
            launchRequest("requestKonstruct") { konstruct(target) }
        }

    override suspend fun requestKonstructs(targets: List<String>): Unit =
        callContext("requestKonstructs", baseCallSign = konstructionController.callSign) {
            launchRequest("requestKonstructs") { konstruct(targets) }
        }
}

class ListenerHandler(
    private val key: String,
    private val konstruction: KonstructionServiceImpl,
    private val scope: CoroutineScope,
    private val listener: KonstructionListener
) {
    private lateinit var callbacks: Set<KonstructionCallbacks>

    suspend fun init() {
        callbacks = listener.requestedCallbacks().toSet()
    }

    private suspend fun close() {
        konstruction.unregister(key)
    }

    suspend fun onClose() {
        try {
            listener.close()
        } catch (t: Throwable) {
            // Already closing, thats ok.
        }
    }

    suspend fun onInfoChanged(
        info: KonstructionInfo,
        changedTargets: List<KonstructionTarget>,
        dirtyChanged: Boolean = true
    ) {
        if (dirtyChanged) {
            onDirtyStateChanged(info.dirtyState)
        }
        for (target in changedTargets) {
            onTargetChanged(target)
        }
        if (INFO_CHANGE in callbacks) {
            doCallback {
                onInfoChanged(info)
            }
        }
    }

    private suspend fun onDirtyStateChanged(state: DirtyState) {
        if (DIRTY_CHANGE in callbacks) {
            doCallback {
                onDirtyStateChanged(state)
            }
        }
    }

    private suspend fun onTargetChanged(target: KonstructionTarget) {
        if (TARGET_CHANGE in callbacks) {
            doCallback {
                onTargetChanged(target)
            }
        }
    }

    suspend fun onRenderChanged(render: KonstructionRender) {
        if (RENDER_CHANGE in callbacks) {
            doCallback {
                onRenderChanged(render)
            }
        }
    }

    suspend fun onContentChange() {
        if (CONTENT_CHANGE in callbacks) {
            doCallback {
                onContentChange()
            }
        }
    }

    suspend fun onTaskComplete(taskResult: TaskResult) {
        if (TASK_COMPLETE in callbacks) {
            doCallback {
                onTaskComplete(taskResult)
            }
        }
    }

    private suspend inline fun doCallback(
        crossinline function: suspend KonstructionListener.() -> Unit
    ) {
        val callSign = coroutineContext[CallSign.Key]
        scope.launch(callSign ?: EmptyCoroutineContext) {
            try {
                withTimeout(callTimeout) {
                    listener.function()
                }
            } catch (t: Throwable) {
                hauler("ListenerHandler").error("Exception while calling listener", t)
                // Cleanup must run outside the (now-cancelled) timeout scope:
                // close() suspends, and inside a cancelling coroutine it would
                // immediately throw CancellationException and never actually
                // unregister — leaking the dead listener (the 120s-flood bug).
                withContext(NonCancellable) { close() }
            }
        }
    }
}
