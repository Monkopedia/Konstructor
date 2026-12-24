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
package com.monkopedia.konstructor.lsp

import com.monkopedia.hauler.error
import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.info
import com.monkopedia.konstructor.Config
import com.monkopedia.konstructor.common.LspEngineState
import com.monkopedia.konstructor.common.LspStatus
import com.monkopedia.ksrpc.channels.SingleChannelConnection
import com.monkopedia.lsp.InitializeParams
import com.monkopedia.lsp.InitializeResult
import com.monkopedia.lsp.KsrpcLanguageClient
import com.monkopedia.lsp.KsrpcLanguageServer
import com.monkopedia.lsp.ksrpc.asLspConnection
import com.monkopedia.lsp.ksrpc.connectAsLspClient
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/**
 * A kotlin-lsp engine that has ANSWERED the LSP `initialize` handshake: the
 * subprocess-facing [server] stub and the [initializeResult] it replied with.
 *
 * [KotlinLspProcess.connect] hands out no other shape, so holding one of these is proof the
 * engine is *usable* rather than merely running.
 */
class EngineSession(val server: KsrpcLanguageServer, val initializeResult: InitializeResult)

/**
 * Manages ONE warm JetBrains `kotlin-lsp` (`intellij-server --stdio`) subprocess and
 * the dedicated stdio-LSP connection to it. This is the **backend↔subprocess leg** of
 * the Phase 2 bridge.
 *
 * The single managed instance is sufficient for Phase 2 because the classpath is fixed
 * (one `lib.jar`); true multi-konstruction multiplexing + keep-warm tuning is Phase 5
 * (#40). We spawn lazily on first use, persist the index with `--system-path` (so the
 * ~120s cold index warms once and later sessions get ~8s diagnostics), and wrap the
 * child's stdin/stdout with lsp-ksrpc's [asLspConnection] — the dedicated-connection
 * path those helpers are for.
 *
 * The subprocess-facing [KsrpcLanguageServer] stub is obtained via
 * [connectAsLspClient], passing a [forwarder] [KsrpcLanguageClient] (constructed by the
 * caller) whose `textDocumentPublishDiagnostics` forwards to the frontend editor.
 *
 * Everything here is gated on [Config.isKotlinLspAvailable]: if the binary is
 * unset/missing, [start] returns `null` and LSP stays off (never a crash).
 */
class KotlinLspProcess internal constructor(
    private val config: Config,
    /**
     * Milliseconds on a MONOTONIC clock with an arbitrary origin: the spawn window and the
     * cooldowns are intervals, and a wall clock stepped by NTP or by hand would stretch or
     * collapse them. Injectable so a test can show the spawn window both trip and age out.
     */
    internal val clock: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private val hauler = hauler("KotlinLspProcess")
    private val lock = Mutex()

    private var process: Process? = null
    private var connection: SingleChannelConnection<String>? = null

    /**
     * Consecutive spawns that failed to produce a *usable* engine, used to bound respawns.
     * Reset by an answered handshake — the same definition of usable [connect] uses — and
     * when it trips the cooldown; otherwise only by an explicit [shutdown], which no
     * production path calls (see its KDoc).
     */
    private var consecutiveFailures = 0

    /**
     * When each spawn inside the last [SPAWN_WINDOW_MILLIS] happened, oldest first. Unlike
     * [consecutiveFailures], nothing resets this except an explicit [shutdown], which no
     * production path calls (see its KDoc): it answers "are we spawning JVMs faster than
     * is reasonable", which an answered handshake says nothing about (#115).
     */
    private val recentSpawns = ArrayDeque<Long>()

    /**
     * While `now < until`, spawning is refused outright and the bridge stays inert; null when no
     * bound has tripped. One object rather than two fields so [status], which reads it without
     * [lock], always sees an `until` and a reason that belong together.
     */
    @Volatile
    private var cooldown: Cooldown? = null

    private class Cooldown(val until: Long, val reason: LspEngineState)

    /**
     * Lazily spawn (once) the warm subprocess, drive it through the LSP `initialize`
     * handshake with [params], and return the resulting [EngineSession] — a stub wired to
     * [forwarder] plus the engine's own [InitializeResult].
     *
     * Returns `null`, i.e. LSP degrades to off, whenever the engine is not *usable*. That
     * is one definition, and all three shapes an unusable engine takes collapse onto it:
     *  1. the binary is unset/missing/not executable ([Config.isKotlinLspAvailable]),
     *  2. it starts and immediately exits — an expired build (#84), or
     *  3. it starts, stays up, and never answers `initialize` (#109).
     *
     * Shape 3 is why the handshake belongs HERE and not in the caller: "still breathing a
     * moment later" is not readiness. An expired build that hangs rather than exits passes
     * that probe, so the connection was cached as live and the whole editor queued behind an
     * `initialize` that never returned — silently, with the LSP toggle still reading on.
     * Readiness therefore means *answered*, behind [Config.kotlinLspCallTimeout].
     *
     * The subprocess itself is a singleton; each call returns a stub bound to the given
     * forwarder so server→client pushes (diagnostics) for THIS session land on the right
     * editor. For Phase 2 we scope to the active konstruction, so a single warm process
     * suffices.
     *
     * With [queue] false, a connect already in flight (for any editor) makes this return `null`
     * at once instead of waiting for it. That wait can be a whole spawn plus handshake deadline
     * against a hung engine (#175), which is too long to hold up a request that only wanted to
     * know whether the engine is back.
     */
    suspend fun connect(
        forwarder: KsrpcLanguageClient,
        params: InitializeParams,
        queue: Boolean = true
    ): EngineSession? {
        if (!config.isKotlinLspAvailable) return null
        if (queue) {
            lock.lock()
        } else if (!lock.tryLock()) {
            return null
        }
        return try {
            val conn = ensureConnection() ?: return null
            val server = conn.connectAsLspClient(forwarder)
            val result = withTimeout(config.kotlinLspCallTimeout) { server.initialize(params) }
            // An answered handshake is the only thing that clears the respawn budget.
            consecutiveFailures = 0
            EngineSession(server, result)
        } catch (t: TimeoutCancellationException) {
            hauler.error(
                "kotlin-lsp did not answer `initialize` within " +
                    "${config.kotlinLspCallTimeout} — treating the engine as unavailable; " +
                    "LSP stays off. An expired build that hangs instead of exiting looks " +
                    "exactly like this."
            )
            // Discard the corpse rather than caching it: the next connect then respawns
            // (bounded by [admitSpawn]) instead of queueing behind an engine that has
            // already proved it will not answer.
            shutdownLocked()
            recordFailure()
            null
        } catch (t: Throwable) {
            // Our own cancellation must propagate; anything else degrades LSP to off.
            coroutineContext.ensureActive()
            hauler.error("Failed to connect to kotlin-lsp subprocess", t)
            null
        } finally {
            lock.unlock()
        }
    }

    /**
     * Must be called holding [lock]: it reads and writes every piece of spawn state. [connect]
     * is the only production caller and does; the single-threaded tests call it bare.
     *
     * Internal rather than private so a test can drive the spawn path directly, without
     * needing a [KsrpcLanguageClient] forwarder for a subprocess that is never going to
     * answer. Not part of the public surface.
     */
    internal suspend fun ensureConnection(): SingleChannelConnection<String>? {
        connection?.let { existing ->
            if (process?.isAlive == true) return existing
            // The warm process died; drop the stale handles and respawn below.
            shutdownLocked()
        }
        val binary = config.kotlinLspBinary ?: return null
        val now = clock()
        if (cooldown?.let { now < it.until } == true) return null
        if (!admitSpawn(now)) return null
        return try {
            val systemPath = config.kotlinLspSystemPath.absolutePath
            hauler.info("Spawning kotlin-lsp: ${binary.absolutePath} (system-path=$systemPath)")
            val proc = ProcessBuilder(
                binary.absolutePath,
                "--stdio",
                "--system-path",
                systemPath
            ).redirectInput(ProcessBuilder.Redirect.PIPE)
                .redirectOutput(ProcessBuilder.Redirect.PIPE)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start()
            // Owned from here on, so every failure path below — including the catch — tears THIS
            // process down via [shutdownLocked] instead of orphaning a live engine.
            process = proc
            if (!isStillRunning(proc)) {
                // An EXPIRED engine lands here (konstructor#84). It is present, executable,
                // and `start()` returns normally — it just prints "This build of
                // intellij-server has expired" and exits. Every other availability check
                // passes, so without this the connection is cached as live and the bridge
                // never degrades to inert.
                //
                // Deliberately "did it exit immediately" rather than "does stderr say
                // expired": it catches a bad launcher, a missing JRE and a wrong argument
                // the same way, and it does not depend on JetBrains' wording. A healthy
                // engine stays up for its ~120s cold index, so it is never confused with
                // one that dies in the first second.
                hauler.error(
                    "kotlin-lsp exited immediately (code ${proc.exitValue()}) — treating the " +
                        "engine as unavailable; LSP stays off. An expired build looks exactly " +
                        "like this."
                )
                shutdownLocked()
                recordFailure()
                return null
            }
            val conn = (proc.inputStream to proc.outputStream).asLspConnection()
            connection = conn
            conn
        } catch (t: Throwable) {
            hauler.error("Failed to spawn kotlin-lsp subprocess", t)
            shutdownLocked()
            recordFailure()
            null
        }
    }

    /**
     * True if [proc] is still alive after a short readiness window.
     *
     * Costs [READY_PROBE_MILLIS] once per spawn, not per request — and only on the spawn
     * path, which already takes seconds. `waitFor` returns as soon as the process exits,
     * so the full wait is only paid by an engine that is actually staying up.
     */
    private fun isStillRunning(proc: Process): Boolean =
        !proc.waitFor(READY_PROBE_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)

    /**
     * Bound respawns. Without this, a dead-but-startable engine is re-spawned on every
     * editor event — and `textDocumentHover` fires on every cursor move, so "paced by
     * request traffic" means paced by how fast someone moves the mouse. Each attempt is a
     * fresh ~2GB JVM; #84 records that taking prod down for six days.
     *
     * Counts CONSECUTIVE FAILURES ([recordFailure] trips that cooldown) rather than
     * spawns-per-time-window, because a window is a bound whose reachability depends on how long each failure takes: with a handshake
     * deadline in play a failed attempt costs the probe plus the deadline, so the earliest
     * attempts age out of the window before the last one arrives and the cap can never trip.
     * A failure count cannot be outrun that way, and it is the more accurate rule besides —
     * a healthy engine that crashes and respawns cleanly should not be counted against a cap
     * whose whole purpose is to stop hammering a BROKEN one.
     *
     * The failure count alone cannot bound an engine that answers `initialize` and THEN dies
     * (an expired build whose check runs late, an OOM, a crash on one file): every cycle
     * resets it (#115). So spawns are also capped at [MAX_SPAWNS_PER_WINDOW] per
     * [SPAWN_WINDOW_MILLIS], which nothing resets except an explicit [shutdown] (no production
     * path calls it; see its KDoc). The window is reachable for exactly the
     * shape it exists for — such a cycle costs the probe plus a fast handshake, seconds, not
     * minutes — while slow failures are still caught by the count above.
     *
     * `suspend` only because [hauler]'s logging is; nothing here waits.
     */
    private suspend fun admitSpawn(now: Long): Boolean {
        while (recentSpawns.isNotEmpty() && now - recentSpawns.first() >= SPAWN_WINDOW_MILLIS) {
            recentSpawns.removeFirst()
        }
        if (recentSpawns.size >= MAX_SPAWNS_PER_WINDOW) {
            // Refuse until the oldest spawn ages out; the cooldown keeps this to one log line
            // rather than one per cursor move.
            val until = recentSpawns.first() + SPAWN_WINDOW_MILLIS
            cooldown = Cooldown(until, LspEngineState.SPAWN_WINDOW)
            hauler.error(
                "kotlin-lsp was spawned $MAX_SPAWNS_PER_WINDOW times in " +
                    "${SPAWN_WINDOW_MILLIS / 1000}s — it keeps dying after starting. No " +
                    "further spawns for ${(until - now) / 1000}s. LSP is off until then."
            )
            return false
        }
        recentSpawns.addLast(now)
        return true
    }

    /**
     * Count a spawn that did not produce a usable engine, and start the failure cooldown the
     * moment the count reaches [MAX_CONSECUTIVE_FAILURES] — not on the next attempt — so
     * [status] reports the editor as dark as soon as it is.
     */
    private suspend fun recordFailure() {
        if (++consecutiveFailures < MAX_CONSECUTIVE_FAILURES) return
        cooldown = Cooldown(clock() + COOLDOWN_MILLIS, LspEngineState.FAILURE_COOLDOWN)
        consecutiveFailures = 0
        hauler.error(
            "kotlin-lsp failed to become usable $MAX_CONSECUTIVE_FAILURES times running — " +
                "no further spawns for ${COOLDOWN_MILLIS / 1000}s. LSP is off until then."
        )
    }

    /**
     * Whether a respawn bound is holding the engine back right now, and for how long (#159).
     * Lock-free on purpose: [connect] holds [lock] for up to a whole handshake deadline, and the
     * editor's status poll must not queue behind it.
     */
    fun status(): LspStatus {
        val current = cooldown ?: return LspStatus()
        val remaining = current.until - clock()
        return if (remaining > 0) LspStatus(current.reason, remaining) else LspStatus()
    }

    /**
     * Tear the subprocess down (best-effort, bounded) and clear every respawn bound, so the next
     * [connect] spawns afresh even mid-cooldown — the hook for "the engine was replaced, try
     * again" without restarting the backend. Safe to call multiple times.
     *
     * Clearing the bounds is why this must not become a routine per-request teardown: called
     * at that rate it would re-open the respawn storms [admitSpawn] exists to stop.
     */
    suspend fun shutdown() = lock.withLock {
        shutdownLocked()
        consecutiveFailures = 0
        recentSpawns.clear()
        cooldown = null
    }

    /**
     * Drop the handles and kill the process if still running. An already-exited process needs
     * nothing more: the JDK's reaper closes its pipes when it exits.
     */
    private fun shutdownLocked() {
        val proc = process
        process = null
        connection = null
        if (proc != null && proc.isAlive) {
            // The process is being killed either way; a pipe that fails to close changes nothing.
            try {
                proc.outputStream.close()
            } catch (_: IOException) {
            }
            try {
                proc.inputStream.close()
            } catch (_: IOException) {
            }
            proc.destroy()
            if (!proc.waitFor(GRACE_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
            }
        }
    }

    companion object {
        private const val GRACE_MILLIS = 1_000L

        /** How long a freshly spawned engine must stay up to count as usable. */
        internal const val READY_PROBE_MILLIS = 1_500L

        /** Failed spawns in a row before the cooldown kicks in. */
        internal const val MAX_CONSECUTIVE_FAILURES = 3

        internal const val COOLDOWN_MILLIS = 5 * 60_000L

        /** Spawns allowed in any [SPAWN_WINDOW_MILLIS], however each one ended. */
        internal const val MAX_SPAWNS_PER_WINDOW = 5

        internal const val SPAWN_WINDOW_MILLIS = 10 * 60_000L

        // One warm subprocess per Config (i.e. per backend). The classpath is fixed, so
        // a single instance serves all konstructions (Phase 5 hardens multiplexing).
        private val instances = mutableMapOf<Config, KotlinLspProcess>()

        @Synchronized
        fun forConfig(config: Config): KotlinLspProcess =
            instances.getOrPut(config) { KotlinLspProcess(config) }
    }
}
