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
package com.monkopedia.konstructor.hostservices

import com.monkopedia.hauler.hauler
import com.monkopedia.hauler.warn
import com.monkopedia.konstructor.Config
import com.monkopedia.konstructor.KonstructionController
import com.monkopedia.konstructor.KonstructorManager
import com.monkopedia.konstructor.WorkspaceImpl
import com.monkopedia.konstructor.afterCompile
import com.monkopedia.konstructor.common.DirtyState.COMPILE_FAILED
import com.monkopedia.konstructor.common.DirtyState.NEEDS_COMPILE
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionType.CSGS
import com.monkopedia.konstructor.common.KonstructionType.STL
import com.monkopedia.konstructor.common.TaskStatus.SUCCESS
import com.monkopedia.konstructor.lib.HostService
import com.monkopedia.konstructor.lib.ScriptService
import com.monkopedia.konstructor.tasks.LibsJar
import java.io.File

class ScriptHostImpl(
    private val scriptManager: ScriptManager,
    private val config: Config,
    private val workspaceId: String,
    private val konstructionId: String,
    private val cacheDir: File
) : HostService {

    private val hauler by lazy { hauler() }

    /**
     * Cached STLs live under the identity of the lib jar that rendered them (#132): the
     * script hash alone can't tell that the library turning it into geometry changed.
     * Entries from any other lib build, including the pre-#132 `cacheDir/<hash>.stl` files,
     * are never read again.
     */
    private val libCacheDir by lazy {
        File(cacheDir, LibsJar.getLibsIdentity(config)).also { it.mkdirs() }
    }

    init {
        cacheDir.mkdirs()
    }

    override suspend fun supportsCaching(u: Unit): Boolean = config.cachingEnabled

    override suspend fun checkCached(hash: String): String? {
        val target = File(libCacheDir, "$hash.stl")
        if (target.exists()) {
            return target.absolutePath
        }
        return null
    }

    override suspend fun findStl(stlName: String): String? {
        val target = findTarget(stlName)?.takeIf { it.type == STL } ?: return null
        val controller = KonstructorManager(config).controllerFor(target)
        return controller.paths.contentFile.absolutePath
    }

    /**
     * Version token for the SOURCE STL konstruction (issue #11): its content file's
     * `lastModified:length`. This is the original STL content — the file [findStl] returns
     * and that [KcsgRemoteHostImpl][com.monkopedia.konstructor.lib.KcsgRemoteHostImpl] then
     * COPIES per resolve — so it changes only when the source konstruction is actually
     * edited, not on every build (the copy's mtime would over-invalidate). Null when
     * [stlName] doesn't resolve to an STL konstruction.
     */
    override suspend fun stlVersion(stlName: String): String? {
        val target = findTarget(stlName)?.takeIf { it.type == STL } ?: return null
        val controller = KonstructorManager(config).controllerFor(target)
        val contentFile = controller.paths.contentFile
        return if (contentFile.exists()) {
            "${contentFile.lastModified()}:${contentFile.length()}"
        } else {
            null
        }
    }

    override suspend fun storeCached(hash: String): String {
        val target = File(libCacheDir, "$hash.stl")
        return target.absolutePath
    }

    override suspend fun findScript(csgsName: String): ScriptService {
        val target = findTarget(csgsName)?.takeIf { it.type == CSGS }
            ?: error("$csgsName does not reference a target")
        val controller = KonstructorManager(config).controllerFor(target)
        compileImport(controller, csgsName)

        return scriptManager.getScript(controller.paths, controller.info.konstruction.name)
    }

    private suspend fun findTarget(targetName: String): Konstruction? {
        val workspace = WorkspaceImpl(config, workspaceId)
        val target = workspace.list().find {
            it.id == targetName || it.name == targetName
        } ?: return null
        if (target.id == konstructionId) {
            hauler.warn("Script cannot target itself")
            return null
        }
        return target
    }
}

/**
 * Compile an imported konstruction whose classes aren't current, and record it the way
 * `KonstructionServiceImpl.compile` does. Runs on every render of every importer, so an import
 * nobody opens (after a lib upgrade, #176, all of them) has to leave NEEDS_COMPILE here or it
 * recompiles each time. COMPILE_FAILED is retried, and still errors, as #139 requires.
 */
internal suspend fun compileImport(controller: KonstructionController, name: String) {
    val info = controller.info
    if (info.dirtyState != NEEDS_COMPILE && info.dirtyState != COMPILE_FAILED) return
    controller.compile()
    val succeeded = controller.lastCompileResult().status == SUCCESS
    controller.info = info.afterCompile(succeeded)
    if (!succeeded) error("$name does not compile successfully")
}
