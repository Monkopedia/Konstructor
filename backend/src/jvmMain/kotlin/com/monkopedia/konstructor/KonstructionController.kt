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
@file:OptIn(DelicateCoroutinesApi::class)

package com.monkopedia.konstructor

import com.monkopedia.hauler.CallSign
import com.monkopedia.hauler.asAsync
import com.monkopedia.hauler.debug
import com.monkopedia.hauler.error
import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.warn
import com.monkopedia.kcsg.KcsgScript
import com.monkopedia.konstructor.common.DirtyState.COMPILE_FAILED
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.DirtyState.NEEDS_EXEC
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.hostservices.ScriptManager
import com.monkopedia.konstructor.tasks.CompileTask
import com.monkopedia.konstructor.tasks.ExecuteTask
import com.monkopedia.konstructor.tasks.LibsJar
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.jvm.javaio.copyTo
import java.io.Closeable
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.decodeFromStream

/**
 * What a render touched.
 *
 * [attemptedTargets] is the subset of [allTargets] the render actually tried to build — the
 * script's exports plus any requested extras that exist. Which of those succeeded is reported
 * separately, in the render's [TaskResult.taskArguments].
 */
data class RenderedTargets(val allTargets: List<String>, val attemptedTargets: List<String>)

/**
 * This info after a compile that [succeeded] or didn't: NEEDS_EXEC, or COMPILE_FAILED, for the
 * konstruction and every target that was waiting on it. A failed compile is COMPILE_FAILED,
 * not CLEAN: CLEAN told `ScriptHostImpl.findScript` a broken import needed no compile (#139).
 */
internal fun KonstructionInfo.afterCompile(succeeded: Boolean): KonstructionInfo {
    val newState = if (succeeded) NEEDS_EXEC else COMPILE_FAILED
    return copy(
        dirtyState = newState,
        targets = targets.map { if (it.state == NEEDS_COMPILE) it.copy(state = newState) else it }
    )
}

/**
 * [compile][KonstructionController.compile], record the result with [afterCompile], and return
 * the info from before and after it, or null if the source was edited meanwhile; see
 * [recordUnlessEdited].
 */
internal suspend fun KonstructionController.compileAndRecord():
    Pair<KonstructionInfo, KonstructionInfo>? {
    val source = read()
    compile()
    val succeeded = lastCompileResult().status == SUCCESS
    return recordUnlessEdited(source) { it.afterCompile(succeeded) }
}

/**
 * Record what a compile or render of [source] produced, by applying [update] to the current
 * info, and return the info from before and after it.
 *
 * Unless the source is no longer [source]: an edit landed during the build, has not been built,
 * so its NEEDS_COMPILE stands and this records nothing and returns null. Writing over it lost
 * the edit, which then never compiled (#182 for a compile, #187 for a render). The check and the
 * write are under [editLock][KonstructionController.editLock], which `set()` holds across its
 * write and its NEEDS_COMPILE, so an edit can't land between them; the build itself runs
 * outside it.
 */
internal suspend fun KonstructionController.recordUnlessEdited(
    source: String,
    update: (KonstructionInfo) -> KonstructionInfo
): Pair<KonstructionInfo, KonstructionInfo>? = editLock.withLock {
    if (read() != source) return@withLock null
    val before = info
    before to update(before).also { info = it }
}

interface KonstructionController {
    val callSign: CallSign
    val paths: PathController.Paths
    val scriptLock: Mutex

    /** Held by an edit while it writes the source and marks it NEEDS_COMPILE (#182). */
    val editLock: Mutex

    /**
     * Held by a build from its check that a render is owed through recording the render, so a
     * second build waits and then finds it done (#183). Taken before [editLock], never inside.
     */
    val renderLock: Mutex
    var info: KonstructionInfo

    suspend fun read(): String
    suspend fun write(content: String)
    suspend fun write(content: ByteReadChannel)
    suspend fun compile()
    suspend fun lastCompileResult(): TaskResult
    suspend fun render(targets: List<String>): RenderedTargets

    /** Whether a render has ever completed, i.e. whether [lastRenderResult] has one to read. */
    suspend fun hasRenderResult(): Boolean

    /** The result of the last [render]; only valid when [hasRenderResult] is true. */
    suspend fun lastRenderResult(): TaskResult
    suspend fun renderFile(target: String): File?

    /**
     * Wait for the info saves already launched to land, then release the thread they run on.
     * Terminal: info assigned afterwards is not persisted.
     *
     * The wait lasts as long as a save is blocked on the content lock, e.g. by a compile; any
     * timeout is the caller's. On timeout or cancellation the pending saves may be dropped,
     * but the thread is still released.
     *
     * Nothing calls this: controllers are cached for the process lifetime (#126), and a
     * controller outlives a delete. It exists so that release is possible (#134).
     */
    suspend fun close()
}

@OptIn(ExperimentalSerializationApi::class)
class KonstructionControllerImpl(
    private val config: Config,
    private val workspaceId: String,
    private val id: String,
    private val saveDispatcher: CoroutineDispatcher =
        newSingleThreadContext("KonstructionController")
) : KonstructionController {
    private val hauler = hauler()
    private val asyncHauler by lazy { hauler.asAsync(GlobalScope) }
    private val saveJob = SupervisorJob()
    private val saves = CoroutineScope(saveDispatcher + saveJob)

    // From the ids alone: every service call evaluates this before its body, so reading the
    // name out of info.json here made an unreadable file break even close() and fetch() (#155).
    override val callSign: CallSign = CallSign("$workspaceId.$id")
    private val pathController = PathController(config)
    override val paths = pathController[workspaceId, id]
    private val contentFileLock = Mutex()
    private var hasInitialized = false
    private var infoImpl: KonstructionInfo? = null
    override var info: KonstructionInfo
        get() {
            ensureLoaded()
            return infoImpl!!
        }
        set(value) {
            if (infoImpl == value) return
            // The in-memory value is published HERE, synchronously, and nowhere else. The
            // persist below used to repeat `infoImpl = value` after its write "to settle out
            // any race conditions", which did the opposite: the job captures the value it was
            // launched with, so a slow write resurrected stale info over a newer assignment.
            // `compile()` holds contentFileLock for the whole compile, so the job launched by
            // the preceding `set()` was still queued on that lock when compile() published
            // NEEDS_EXEC — and then overwrote it with NEEDS_COMPILE. A konstruct() landing in
            // that window read the stale state, skipped render() and reported a render that
            // never happened (#122).
            infoImpl = value
            if (!saveJob.isActive) {
                asyncHauler.warn("Info for $workspaceId/$id set after close(), not persisted")
                return
            }
            saves.launch(callSign) {
                runCatching {
                    contentFileLock.withLock {
                        // Atomic: this is the SAME file WorkspaceImpl.list() decodes, and
                        // this setter fires on rename, dirty-state and target updates —
                        // far more often than create writes it. In-place, 28% of
                        // concurrent listings saw a torn file (#102).
                        writeInfo(paths.infoFile, config.json, value)
                    }
                }.onFailure { hauler.error("Failed to persist info for $workspaceId/$id", it) }
            }
        }
    override val scriptLock: Mutex = Mutex()
    override val editLock: Mutex = Mutex()
    override val renderLock: Mutex = Mutex()

    override suspend fun close() {
        // Joined before the dispatcher closes: a save parked on contentFileLock leaves the
        // thread idle, and its resume would then be rejected and the save dropped.
        saveJob.complete()
        try {
            saveJob.join()
        } finally {
            (saveDispatcher as? Closeable)?.close()
        }
    }

    override suspend fun compile() {
        contentFileLock.withLock {
            withContext(Dispatchers.IO) {
                val inputStream = paths.contentFile.inputStream()
                copyContentToScript(inputStream, paths.kotlinFile)
            }
            val compileTask =
                CompileTask(config = config, input = paths.kotlinFile, output = paths.compileOutput)
            val result = compileTask.execute()
            // Atomic, like info.json: an in-place write killed midway left a torn
            // compile.json that lastCompileResult() then threw on (#166).
            writeInfo(paths.compileResultFile, config.json, result)
            // After compile.json, so dying between the two leaves the old stamp and the
            // next start rebuilds rather than trusting classes it can't vouch for (#176).
            writeInfo(paths.libIdentityFile, config.json, LibsJar.getLibsIdentity(config))
        }
    }

    override suspend fun render(targets: List<String>): RenderedTargets {
        contentFileLock.withLock {
            for (target in targets) {
                val targetFile = File(paths.renderOutput, "$target.stl")
                if (targetFile.exists()) {
                    targetFile.delete()
                }
            }
            paths.renderOutput.mkdirs()
            val (script, scriptExit) =
                ScriptManager(config).getScriptWithExit(paths, info.konstruction.name)
            val executeTask = ExecuteTask(
                config = config,
                script = script,
                extraTargets = targets,
                subprocessExit = scriptExit
            )
            val (result, renderedTargets) = executeTask.execute()
            // The loop above can only clear what was requested; the exports the script adds
            // are known only now. One of those that failed would otherwise keep its previous
            // STL, and konstructed() would hand the editor that stale model instead of null
            // (#116). So drop the file of every attempted target that did not build.
            for (target in renderedTargets.attemptedTargets - result.taskArguments.toSet()) {
                File(paths.renderOutput, "$target.stl").delete()
            }
            writeInfo(paths.renderResultFile, config.json, result)
            return renderedTargets
        }
    }

    override suspend fun hasRenderResult(): Boolean = withContext(Dispatchers.IO) {
        paths.renderResultFile.exists()
    }

    override suspend fun lastRenderResult(): TaskResult = withContext(Dispatchers.IO) {
        paths.renderResultFile.inputStream().use { input ->
            config.json.decodeFromStream(input)
        }
    }

    override suspend fun renderFile(target: String): File? {
        if (!paths.renderOutput.exists() || !paths.renderOutput.isDirectory) {
            return null
        }
        val target = File(paths.renderOutput, "$target.stl")
        if (!target.exists()) {
            return null
        }
        return target
    }

    override suspend fun lastCompileResult(): TaskResult = withContext(Dispatchers.IO) {
        paths.compileResultFile.inputStream().use { input ->
            config.json.decodeFromStream(input)
        }
    }

    private fun ensureLoaded() {
        synchronized(this) {
            if (hasInitialized) return
            // Not marked initialized on failure, so a repaired file is read on the next access.
            val loaded: KonstructionInfo = try {
                paths.infoFile.inputStream().use { input ->
                    config.json.decodeFromStream(input)
                }
            } catch (e: Exception) {
                throw IllegalStateException(
                    "info.json unreadable for $workspaceId/$id: ${paths.infoFile}",
                    e
                )
            }
            infoImpl = loaded
            hasInitialized = true
            if (builtAgainstAnotherLib()) {
                // Through the setter, so the reset is persisted like any other state change.
                info = loaded.copy(
                    dirtyState = NEEDS_COMPILE,
                    targets = loaded.targets.map { it.copy(state = NEEDS_COMPILE) }
                )
            }
        }
    }

    /**
     * Whether the compiled classes, and so every render made from them, came from a lib jar
     * other than the one this backend runs. The lib only changes across a restart, which is
     * also the only time info is loaded, so this is checked here (#176). Without it a CLEAN
     * konstruction kept serving the old lib's output until its next edit.
     *
     * Never compiled means nothing to invalidate. Compiled with no stamp (before #176) is
     * unknown, so it is rebuilt once.
     */
    private fun builtAgainstAnotherLib(): Boolean {
        if (!paths.compileResultFile.exists()) return false
        val builtWith = runCatching {
            paths.libIdentityFile.inputStream().use { config.json.decodeFromStream<String>(it) }
        }.getOrNull()
        return builtWith != LibsJar.getLibsIdentity(config)
    }

    override suspend fun read(): String {
        if (!paths.contentFile.exists()) {
            return ""
        }
        return contentFileLock.withLock {
            paths.contentFile.readText()
        }
    }

    override suspend fun write(content: String) {
        hauler.debug("Write ${content.length} to $info")
        contentFileLock.withLock {
            paths.contentFile.writeText(content)
        }
    }

    override suspend fun write(content: ByteReadChannel) {
        contentFileLock.withLock {
            paths.contentFile.outputStream().use {
                content.copyTo(it)
            }
        }
    }

    companion object {

        fun copyContentToScript(inputStream: InputStream, kotlinFile: File) {
            val mainInvocation =
                "fun main(args: Array<String>) = " +
                    "com.monkopedia.konstructor.lib.runKonstruction(" +
                    "args, com.monkopedia.kcsg.KcsgScript())"
            kotlinFile.outputStream().use { os ->
                (
                    KcsgScript.HEADER.replace(
                        "com.monkopedia.kcsg.KcsgScript().apply",
                        mainInvocation
                    ) + "\n"
                    ).byteInputStream().copyTo(os)
                inputStream.use { it.copyTo(os) }
                ("\n" + KcsgScript.FOOTER).byteInputStream().copyTo(os)
            }
        }
    }
}
