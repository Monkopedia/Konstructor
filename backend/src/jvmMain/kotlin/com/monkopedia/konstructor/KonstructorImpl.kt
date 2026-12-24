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
@file:OptIn(ExperimentalSerializationApi::class)

package com.monkopedia.konstructor

import com.monkopedia.hauler.Flatbed
import com.monkopedia.hauler.Shipper
import com.monkopedia.hauler.attach
import com.monkopedia.hauler.route
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionService
import com.monkopedia.konstructor.common.Konstructor
import com.monkopedia.konstructor.common.LogFormatter
import com.monkopedia.konstructor.common.Space
import com.monkopedia.konstructor.common.Workspace
import com.monkopedia.konstructor.logging.LoggingService
import com.monkopedia.konstructor.logging.WarehouseWrapper
import com.monkopedia.konstructor.logging.callContext
import com.monkopedia.konstructor.logging.writeBinary
import com.monkopedia.konstructor.logging.writeText
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi

class KonstructorImpl(
    private val config: Config,
    /**
     * Bounds the log plumbing's lifetime; null (production) means the life of the process. Tests
     * must pass one they cancel: the plumbing routes the process-wide `Garage` to stdout, so an
     * instance left running echoes every later test's logging — once per leaked instance — into
     * whichever test result happens to be open (konstructor#130).
     */
    logLifetime: Job? = null
) : Konstructor,
    LoggingService {
    private val mutex = Mutex()
    private val konstructionLookup = mutableMapOf<Pair<String, String>, KonstructionService>()
    private val warehouse = WarehouseWrapper()
    override val serviceName: String
        get() = "Konstructor"

    /**
     * The log plumbing runs here until `logLifetime` ends (by default, for as long as the process
     * does, like the `GlobalScope` it replaces), but a failure in it is reported as a
     * log-plumbing failure instead of reaching the JVM's default uncaught handler
     * (konstructor#107), and one failed collector does not cancel its siblings. Printed, not logged, for the same reason as [WarehouseWrapper]'s delivery
     * errors: what failed may be the logging itself.
     */
    private val scope = CoroutineScope(
        SupervisorJob(logLifetime) + CoroutineExceptionHandler { _, thrown ->
            System.err.println("Log plumbing failed: $thrown")
            thrown.printStackTrace()
        }
    )

    init {
        scope.launch {
            warehouse.requestPickup().attach(scope)
            warehouse.writeBinary(File(config.dataDir, "log.bin"), scope)
            warehouse.writeText(File(config.dataDir, "log.txt"), scope)
            warehouse.deliveries().streamDeliveries().route(scope, Flatbed, LogFormatter)
        }
    }

    override suspend fun list(u: Unit): List<Space> = callContext("list") {
        config.dataDir.listInfo<Space>(config.json)
    }

    override suspend fun konstruction(id: Konstruction): KonstructionService =
        callContext("konstruction") {
            mutex.withLock {
                konstructionLookup.getOrPut(id.workspaceId to id.id) {
                    KonstructionServiceImpl(config, id.workspaceId, id.id, warehouse) {
                        mutex.withLock {
                            konstructionLookup.remove(id.workspaceId to id.id)
                        }
                    }
                }
            }
        }

    override suspend fun get(id: String): Workspace = callContext("get") {
        WorkspaceImpl(config, id)
    }

    override suspend fun create(newItem: Space): Space = callContext("create") {
        // The id is chosen and claimed in one atomic step; see createWithClaimedId. Doing
        // it as "pick a free id, then write" let two concurrent creates pick the same id
        // and silently overwrite each other (konstructor#102).
        val claimedId = createWithClaimedId(config.dataDir, newItem.id, config.json) { id ->
            newItem.copy(id = id)
        }
        newItem.copy(id = claimedId)
    }

    override suspend fun delete(item: Space): Unit = callContext("delete") {
        val targetInfo = item.infoFile
        if (!targetInfo.exists()) {
            throw IllegalArgumentException("Can't find workspace $item")
        }
        targetInfo.parentFile.deleteKeepingId()
    }

    override suspend fun getGlobalShipper(u: Unit): Shipper = callContext("getGlobalShipper") {
        warehouse
    }

    override suspend fun ping(u: Unit) = Unit

    fun getInputStream(target: String): InputStream = File(config.dataDir, target).inputStream()

    private val Space.infoFile: File
        get() = File(File(config.dataDir, id), INFO_JSON)
}
