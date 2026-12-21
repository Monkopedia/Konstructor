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
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.KonstructionInfo
import com.monkopedia.konstructor.common.TaskResult
import com.monkopedia.konstructor.common.TaskStatus
import io.ktor.utils.io.ByteReadChannel
import java.io.File
import kotlinx.coroutines.sync.Mutex

/**
 * A [KonstructionController] whose `render` reports what [ExecuteTask] would report, without
 * kotlinc or a script subprocess. `compile` just reports [compileStatus].
 *
 * Targets named in [failing] error out; the rest build. Matching the real pipeline, the STL of
 * every attempted target is deleted up front and only written back for the ones that built,
 * and the render's [TaskResult] carries the built targets in `taskArguments` with FAILURE as
 * soon as one target fails.
 */
internal class FakeController(
    config: Config,
    private val allTargets: List<String>,
    private val attemptedTargets: List<String>,
    override var info: KonstructionInfo
) : KonstructionController {
    override val callSign: CallSign = CallSign("test.fake")
    override val paths: PathController.Paths = PathController(config)["ws1", "k1"]
    override val scriptLock: Mutex = Mutex()
    override val editLock: Mutex = Mutex()
    override val renderLock: Mutex = Mutex()

    /** Targets that error out at execute time. Mutable so a test can un-break one. */
    val failing: MutableSet<String> = mutableSetOf()

    /** How many times `render` was entered — a render that never ran proves nothing. */
    var renderCalls: Int = 0
        private set

    private var renderResult: TaskResult? = null

    /** What the next `compile` reports. */
    var compileStatus: TaskStatus = TaskStatus.SUCCESS

    /** Run inside `compile`, so a test can hold a compile open while something else lands. */
    var duringCompile: suspend () -> Unit = {}

    /** Run inside `render`, so a test can hold a render open while something else lands. */
    var duringRender: suspend () -> Unit = {}

    /** Run inside `read`, before it reads the source, so a test can land an edit just ahead of it. */
    var beforeRead: suspend () -> Unit = {}

    /**
     * Run inside `read`, after it has the source and before it returns it, so a test can land
     * something between a check of the source and what the caller does with it.
     */
    var duringRead: suspend () -> Unit = {}

    /**
     * Run inside `write`, after the source is written, so a test can hold an edit open between
     * its write and `set()` marking it NEEDS_COMPILE.
     */
    var duringWrite: suspend () -> Unit = {}

    /** The konstruction's source, as `read`/`write` see it. */
    var content: String = ""

    /** How many times `compile` was entered. */
    var compileCalls: Int = 0
        private set

    private var compileResult: TaskResult? = null

    /** Put the konstruction and its targets where an edit leaves them, so `compile()` runs. */
    fun needsCompile() {
        info = info.copy(
            dirtyState = NEEDS_COMPILE,
            targets = info.targets.map { it.copy(state = NEEDS_COMPILE) }
        )
    }

    override suspend fun render(targets: List<String>): RenderedTargets {
        renderCalls++
        duringRender()
        paths.renderOutput.mkdirs()
        val built = attemptedTargets.filter { it !in failing }
        for (target in attemptedTargets) {
            val file = File(paths.renderOutput, "$target.stl")
            file.delete()
            if (target in built) {
                file.writeText("solid $target\nendsolid $target\n")
            }
        }
        renderResult = TaskResult(
            taskArguments = built,
            status = if (built.size == attemptedTargets.size) {
                TaskStatus.SUCCESS
            } else {
                TaskStatus.FAILURE
            }
        )
        return RenderedTargets(allTargets, attemptedTargets)
    }

    override suspend fun hasRenderResult(): Boolean = renderResult != null

    override suspend fun lastRenderResult(): TaskResult = renderResult ?: error("no render")

    override suspend fun renderFile(target: String): File? =
        File(paths.renderOutput, "$target.stl").takeIf { it.exists() }

    override suspend fun read(): String {
        beforeRead()
        return content.also { duringRead() }
    }

    override suspend fun write(content: String) {
        this.content = content
        duringWrite()
    }

    override suspend fun write(content: ByteReadChannel) = unsupported("write")

    override suspend fun compile() {
        compileCalls++
        duringCompile()
        compileResult = TaskResult(status = compileStatus)
    }

    override suspend fun lastCompileResult(): TaskResult = compileResult ?: error("no compile")

    override suspend fun close() = Unit

    private fun unsupported(name: String): Nothing =
        throw UnsupportedOperationException("$name is not part of the paths under test")
}
