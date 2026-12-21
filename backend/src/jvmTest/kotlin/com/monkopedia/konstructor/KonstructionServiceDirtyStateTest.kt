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

import com.monkopedia.konstructor.common.DirtyState.CLEAN
import com.monkopedia.konstructor.common.DirtyState.COMPILE_FAILED
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.DirtyState.NEEDS_EXEC
import com.monkopedia.konstructor.common.DirtyState.RENDER_FAILED
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.KonstructionTarget
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus
import com.monkopedia.konstructor.hostservices.compileImport
import com.monkopedia.konstructor.logging.WarehouseWrapper
import com.monkopedia.konstructor.testutil.FakeKonstructionListener
import com.monkopedia.konstructor.testutil.TestEnvironment
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * The konstruction-level [KonstructionInfo.dirtyState] after a render (#117) or a compile (#139).
 *
 * `konstruct()` used to write `dirtyState = CLEAN` unconditionally, so a konstruction whose
 * render had just failed reported itself clean — misleading on its own, and actively wrong for
 * [com.monkopedia.konstructor.hostservices.ScriptHostImpl.findScript], which reads the flag as
 * "the last build was good" to decide whether an imported konstruction needs recompiling.
 *
 * The render is driven through a [FakeController] rather than kotlinc plus a script
 * subprocess: the behaviour under test lives entirely in how [KonstructionServiceImpl] turns
 * what a render reported into dirty state, and the fake reproduces exactly the contract
 * [com.monkopedia.konstructor.tasks.ExecuteTask] produces (built targets in
 * [TaskResult.taskArguments], FAILURE as soon as any attempted target errors). That keeps
 * these in the ordinary `:backend:jvmTest` run instead of behind `-Dintegration=true`.
 *
 * Every case asserts [FakeController.renderCalls] as well as the state. Dirty-state tests in
 * this repo have passed vacuously before by never entering `render()` at all — the `:263`
 * guard skips it silently — so "the render actually ran" is part of what is being asserted,
 * not an assumption. The compile cases assert [FakeController.compileCalls] for the same
 * reason: `compile()` is skipped silently unless the konstruction is NEEDS_COMPILE.
 */
class KonstructionServiceDirtyStateTest {

    private lateinit var env: TestEnvironment
    private lateinit var controller: FakeController
    private lateinit var service: KonstructionServiceImpl

    @BeforeTest
    fun setUp() {
        env = TestEnvironment()
        env.createWorkspaceDir("ws1", "Test")
        controller = FakeController(
            config = env.config,
            allTargets = listOf("good", "bad"),
            attemptedTargets = listOf("good", "bad"),
            info = KonstructionInfo(
                Konstruction(name = "test", workspaceId = "ws1", id = "k1"),
                // Straight out of a successful compile: the konstruction owes a render and
                // both of its targets do too, which is what lets `konstruct()` past the guard.
                dirtyState = NEEDS_EXEC,
                targets = listOf(
                    KonstructionTarget("good", NEEDS_EXEC),
                    KonstructionTarget("bad", NEEDS_EXEC)
                )
            )
        )
        installController(env.config, "ws1", "k1", controller)
        service = newService()
    }

    @AfterTest
    fun tearDown() {
        env.close()
    }

    /**
     * The defect: a render in which a target failed to build left the konstruction CLEAN.
     */
    @Test
    fun failedRenderDoesNotLeaveTheKonstructionClean() = runBlocking {
        controller.failing += "bad"

        val result = service.konstruct("bad")

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        assertEquals(TaskStatus.FAILURE, result.status, "the render failed. Result: $result")
        val info = service.getInfo(Unit)
        assertNotEquals(
            CLEAN,
            info.dirtyState,
            "a konstruction whose render just failed must not report itself clean. Info: $info"
        )
        assertEquals(
            RENDER_FAILED,
            info.dirtyState,
            "the failure has to be stated, not just 'not clean'. Info: $info"
        )
    }

    /**
     * The other direction: nothing failed, so the konstruction really is clean. Without this,
     * "never CLEAN" would satisfy the test above.
     */
    @Test
    fun successfulRenderLeavesTheKonstructionClean() = runBlocking {
        val result = service.konstruct("good")

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        assertEquals(TaskStatus.SUCCESS, result.status, "the render succeeded. Result: $result")
        assertEquals(
            CLEAN,
            service.getInfo(Unit).dirtyState,
            "a render in which everything built is clean"
        )
    }

    /**
     * The per-target states #113 established are untouched: the target that built is CLEAN and
     * the one that failed stays NEEDS_EXEC, which is the retry route (#104).
     */
    @Test
    fun failedRenderKeepsThePerTargetStatesFromIssue113() = runBlocking {
        controller.failing += "bad"

        service.konstruct("bad")

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        val targets = service.getInfo(Unit).targets.associate { it.name to it.state }
        assertEquals(CLEAN, targets["good"], "the target that built. Targets: $targets")
        assertEquals(NEEDS_EXEC, targets["bad"], "the target that failed. Targets: $targets")
    }

    /**
     * The konstruction-level state a failed render leaves must not close the retry route: the
     * `:263` guard's second clause reads the per-target states, so a re-request still has to
     * re-enter `render()`. This is what would break if the fix reached for CLEAN's opposite
     * without checking what the guard actually keys on.
     */
    @Test
    fun aFailedRenderCanStillBeRetried() = runBlocking {
        controller.failing += "bad"
        service.konstruct("bad")
        assertEquals(1, controller.renderCalls, "first render")
        assertEquals(RENDER_FAILED, service.getInfo(Unit).dirtyState, "first render failed")

        controller.failing -= "bad"
        val retry = service.konstruct("bad")

        assertEquals(2, controller.renderCalls, "the retry has to re-enter render()")
        assertEquals(TaskStatus.SUCCESS, retry.status, "the retry built. Result: $retry")
        assertEquals(
            CLEAN,
            service.getInfo(Unit).dirtyState,
            "a konstruction that has recovered goes back to clean"
        )
    }

    /**
     * The defect in #139: a compile that failed left the konstruction CLEAN, so
     * `ScriptHostImpl.findScript` (which compiles an import only when it is not CLEAN) skipped
     * compiling a broken import.
     */
    @Test
    fun failedCompileDoesNotLeaveTheKonstructionClean() = runBlocking {
        controller.needsCompile()
        controller.compileStatus = TaskStatus.FAILURE

        val result = service.compile(Unit)

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEquals(TaskStatus.FAILURE, result.status, "the compile failed. Result: $result")
        val info = service.getInfo(Unit)
        assertNotEquals(
            CLEAN,
            info.dirtyState,
            "a konstruction whose compile just failed must not report itself clean. Info: $info"
        )
        assertEquals(
            COMPILE_FAILED,
            info.dirtyState,
            "the failure has to be stated, not just 'not clean'. Info: $info"
        )
    }

    /** The other direction: a compile that worked still hands over to the render. */
    @Test
    fun successfulCompileNeedsExec() = runBlocking {
        controller.needsCompile()

        val result = service.compile(Unit)

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEquals(TaskStatus.SUCCESS, result.status, "the compile succeeded. Result: $result")
        assertEquals(NEEDS_EXEC, service.getInfo(Unit).dirtyState)
    }

    /**
     * COMPILE_FAILED must not start a loop. The frontend's only reaction to it is the
     * load-time `requestCompile` (it is not a settled state there); that has to re-deliver
     * the stored result without compiling again or broadcasting an info change, which is what
     * would re-trigger the frontend.
     */
    @Test
    fun aFailedCompileIsNotRecompiledOnRequest() = runBlocking {
        controller.needsCompile()
        controller.compileStatus = TaskStatus.FAILURE
        val listener = FakeKonstructionListener()
        service.register(listener)
        service.compile(Unit)
        awaitUntil { listener.taskCompletes.size == 1 && listener.infoChanges.size == 1 }

        val again = service.compile(Unit)

        awaitUntil { listener.taskCompletes.size == 2 }
        assertEquals(1, controller.compileCalls, "the second request must not recompile")
        assertEquals(TaskStatus.FAILURE, again.status, "the stored failure is re-delivered")
        assertEquals(COMPILE_FAILED, service.getInfo(Unit).dirtyState)
        assertEquals(1, listener.infoChanges.size, "no info change for the second request")
    }

    /**
     * #176: an import `findScript` compiled is left NEEDS_EXEC. Opening it sends the load-time
     * `requestCompile`, and the frontend builds only on `onInfoChanged(NEEDS_EXEC)`, so the
     * compile request has to say so, or the viewer stays blank. It must not recompile.
     */
    @Test
    fun compileOnAKonstructionAwaitingARenderAsksForTheBuild() = runBlocking {
        controller.needsCompile()
        compileImport(controller, "test")
        val listener = FakeKonstructionListener()
        service.register(listener)

        service.compile(Unit)

        awaitUntil { listener.taskCompletes.size == 1 }
        runCatching { awaitUntil { listener.infoChanges.isNotEmpty() } }
        assertEquals(1, controller.compileCalls, "the classes are current; no recompile")
        assertEquals(
            listOf(NEEDS_EXEC),
            listener.infoChanges.map { it.dirtyState },
            "the frontend's build trigger"
        )
    }

    /**
     * #182: an edit that lands while a compile is running has not been compiled, so it must
     * leave the konstruction NEEDS_COMPILE. The compile used to write the state it read before
     * compiling, moved on to NEEDS_EXEC, over the edit's NEEDS_COMPILE, and the edit was never
     * compiled.
     */
    @Test
    fun anEditDuringACompileStillNeedsCompile() = runBlocking {
        controller.needsCompile()

        editWhileCompiling { service.compile(Unit) }

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /** #182, the same race through the compile `findScript` runs for an import. */
    @Test
    fun anEditDuringAnImportCompileStillNeedsCompile() = runBlocking {
        controller.needsCompile()

        editWhileCompiling { compileImport(controller, "test") }

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /** Control: with no edit in the way, the same compile does move on to NEEDS_EXEC. */
    @Test
    fun aCompileWithNoEditNeedsExec() = runBlocking {
        controller.needsCompile()
        controller.content = "original"

        compileImport(controller, "test")

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEquals(NEEDS_EXEC, service.getInfo(Unit).dirtyState)
    }

    /**
     * #187: the render side of #182. An edit that lands while a render is running has not been
     * compiled, so it must leave the konstruction NEEDS_COMPILE. The render used to write CLEAN
     * onto the info it read before rendering, over the edit's NEEDS_COMPILE.
     */
    @Test
    fun anEditDuringARenderStillNeedsCompile() = runBlocking {
        editWhileRendering()

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /** #187, through a render that failed, which wrote RENDER_FAILED over the edit instead. */
    @Test
    fun anEditDuringAFailedRenderStillNeedsCompile() = runBlocking {
        controller.failing += "bad"

        editWhileRendering()

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /**
     * `editLock` itself, which the content check alone does not cover: an edit that lands after
     * the compile has found the source unchanged, but before it records, must not be recorded
     * over. `set()` is started inside that window and has to wait it out. Without the lock it
     * marks NEEDS_COMPILE there, and the record moves that on to NEEDS_EXEC.
     */
    @Test
    fun anEditCannotLandBetweenTheSourceCheckAndTheRecord() = runBlocking {
        controller.needsCompile()
        controller.content = "original"
        coroutineScope {
            var edit: Deferred<Unit>? = null
            controller.duringCompile = {
                // The next read is the record's check of the source.
                controller.duringRead = {
                    controller.duringRead = {}
                    edit = async(start = CoroutineStart.UNDISPATCHED) { service.set("edited") }
                }
            }

            service.compile(Unit)
            checkNotNull(edit) { "the edit has to have been started inside the window" }.await()
        }

        assertEquals(1, controller.compileCalls, "the compile has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /**
     * #187: an edit that lands after `konstruct()` has seen NEEDS_EXEC but before it snapshots
     * the source. The render still runs the classes from before the edit, so the edit must be
     * left NEEDS_COMPILE. With the snapshot taken apart from the state it was already the edited
     * source, so the render's record found nothing changed and wrote CLEAN over the edit.
     */
    @Test
    fun anEditBeforeTheRenderSnapshotsTheSourceStillNeedsCompile() = runBlocking {
        controller.content = "original"
        coroutineScope {
            var edit: Deferred<Unit>? = null
            // The first read is konstruct()'s snapshot of the source.
            controller.beforeRead = {
                controller.beforeRead = {}
                edit = async(start = CoroutineStart.UNDISPATCHED) { service.set("edited") }
            }

            service.konstruct("good")
            checkNotNull(edit) { "the edit has to have been started before the snapshot" }.await()
        }

        assertEquals(1, controller.renderCalls, "the render has to have been attempted")
        assertEditStillNeedsCompile()
    }

    /**
     * #187/#192: `konstruct()` snapshots the source and the state together under `editLock`.
     * An edit that `set()` has written but not yet marked NEEDS_COMPILE must hold the snapshot
     * off; taken apart from that lock, the snapshot is already the edited source with the state
     * still NEEDS_EXEC, so the render runs and its record puts CLEAN over the edit.
     */
    @Test
    fun konstructCannotSnapshotAnEditSetHasNotMarkedYet() = runBlocking {
        controller.content = "original"
        coroutineScope {
            val written = CompletableDeferred<Unit>()
            val finish = CompletableDeferred<Unit>()
            controller.duringWrite = {
                controller.duringWrite = {}
                written.complete(Unit)
                finish.await()
            }
            val edit = async { service.set("edited") }
            withTimeout(5_000) { written.await() }
            val build = async(start = CoroutineStart.UNDISPATCHED) { service.konstruct("good") }
            assertTrue(
                controller.renderLock.isLocked && !build.isCompleted,
                "the build has to be inside konstruct(), waiting on the edit"
            )
            finish.complete(Unit)
            edit.await()
            build.await()
        }

        assertEquals("edited", controller.content)
        assertEditStillNeedsCompile()
    }

    /**
     * #183: two build requests for the same konstruction, the second arriving while the first is
     * rendering, render once. The second used to read NEEDS_EXEC before the first had recorded
     * CLEAN and render it all again. Two services, as two open viewers have: the render is
     * per konstruction, not per connection.
     */
    @Test
    fun aBuildRequestedDuringARenderDoesNotRenderAgain() = runBlocking {
        val results = buildTwiceWhileRendering(during = {})

        assertEquals(1, controller.renderCalls, "the second request must not render again")
        assertEquals(listOf(TaskStatus.SUCCESS, TaskStatus.SUCCESS), results.map { it.status })
        val info = service.getInfo(Unit)
        assertEquals(
            listOf(CLEAN, CLEAN, CLEAN),
            listOf(info.dirtyState) + info.targets.map { it.state },
            "Info: $info"
        )
    }

    /**
     * #183 with #187: an edit that lands during the first render is not blocked by the waiting
     * build, and the waiting build, finding NEEDS_COMPILE, leaves it for the compile.
     */
    @Test
    fun aBuildRequestedDuringARenderLeavesAnEditNeedingCompile() = runBlocking {
        controller.content = "original"

        buildTwiceWhileRendering(during = { service.set("edited") })

        assertEquals(1, controller.renderCalls, "the second request must not render again")
        assertEditStillNeedsCompile()
    }

    /**
     * #183: the waiting build skips the render, but its viewer is another connection, and the
     * render's broadcasts went only to the first. It still has to hear the konstruction is CLEAN,
     * or it stays at NEEDS_EXEC with no geometry: the frontend loads the CLEAN targets' renders
     * from that info change.
     */
    @Test
    fun aBuildThatWaitedOutARenderTellsItsViewerTheResult() = runBlocking {
        val other = newService()
        val listener = FakeKonstructionListener()
        other.register(listener)

        buildTwiceWhileRendering(other, during = {})

        awaitUntil { listener.taskCompletes.size == 1 }
        runCatching { awaitUntil { listener.infoChanges.isNotEmpty() } }
        assertEquals(1, controller.renderCalls, "the second request must not render again")
        assertEquals(
            listOf(listOf(CLEAN, CLEAN, CLEAN)),
            listener.infoChanges.map { info ->
                listOf(info.dirtyState) + info.targets.map { it.state }
            },
            "the second viewer's info change"
        )
    }

    /**
     * Start a build, and once it is rendering start a second through [other], run [during],
     * then let the render finish. Returns both builds' results.
     */
    private suspend fun buildTwiceWhileRendering(
        other: KonstructionServiceImpl = newService(),
        during: suspend () -> Unit
    ) = coroutineScope {
        val rendering = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        controller.duringRender = {
            rendering.complete(Unit)
            finish.await()
        }
        val first = async { service.konstruct("good") }
        rendering.await()
        val second = async(start = CoroutineStart.UNDISPATCHED) { other.konstruct("good") }
        withTimeout(5_000) { during() }
        finish.complete(Unit)
        withTimeout(5_000) { listOf(first.await(), second.await()) }
    }

    /** Run a render with `set()` landing after it has started rendering and before it ends. */
    private suspend fun editWhileRendering() = coroutineScope {
        controller.content = "original"
        val rendering = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        controller.duringRender = {
            rendering.complete(Unit)
            finish.await()
        }
        val running = async { service.konstruct("good") }
        rendering.await()
        service.set("edited")
        finish.complete(Unit)
        running.await()
    }

    /** Run [compile] with `set()` landing after it has started compiling and before it ends. */
    private suspend fun editWhileCompiling(compile: suspend () -> Unit) = coroutineScope {
        controller.content = "original"
        val compiling = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        controller.duringCompile = {
            compiling.complete(Unit)
            finish.await()
        }
        val running = async { compile() }
        compiling.await()
        service.set("edited")
        finish.complete(Unit)
        running.await()
    }

    /** Another connection's service on the same konstruction, as a second open viewer has. */
    private fun newService() = KonstructionServiceImpl(
        config = env.config,
        workspaceId = "ws1",
        id = "k1",
        warehouseWrapper = WarehouseWrapper(),
        onClose = {}
    )

    private suspend fun assertEditStillNeedsCompile() {
        val info = service.getInfo(Unit)
        assertEquals(
            listOf(NEEDS_COMPILE, NEEDS_COMPILE, NEEDS_COMPILE),
            listOf(info.dirtyState) + info.targets.map { it.state },
            "the edit has not been built. Info: $info"
        )
    }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        withTimeout(5_000) {
            while (!condition()) {
                delay(10)
            }
        }
    }

    /**
     * Put [controller] into the process-wide [KonstructorManager] cache so the
     * [KonstructionServiceImpl] built afterwards picks it up.
     *
     * There is no injection seam — the service resolves its controller through
     * `KonstructorManager(config).controllerFor(...)` — and the cache is keyed by the [Config]
     * instance (identity: `Config` is not a data class), so a fresh [TestEnvironment] cannot
     * collide with another test's entry.
     */
    private fun installController(
        config: Config,
        workspaceId: String,
        id: String,
        controller: KonstructionController
    ) {
        val manager = KonstructorManager(config)
        val field = KonstructorManager::class.java.getDeclaredField("controllers")
        field.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val controllers =
            field.get(manager) as MutableMap<Pair<String, String>, KonstructionController>
        synchronized(controllers) {
            controllers[workspaceId to id] = controller
        }
    }
}
