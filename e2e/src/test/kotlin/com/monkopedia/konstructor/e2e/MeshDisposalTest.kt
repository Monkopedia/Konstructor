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
package com.monkopedia.konstructor.e2e

import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.Konstructor
import com.monkopedia.konstructor.common.Space
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.ktor.websocket.asWebsocketConnection
import com.monkopedia.ksrpc.toStub
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * A mesh that leaves the three.js scene must release its GPU geometry and
 * material (issue #128): three.js frees neither on `scene.remove`. Observed via
 * the renderer/scene published at `globalThis.__konstructor_three`.
 */
class MeshDisposalTest : BaseE2eTest() {

    private val twoTargetsScript = """
        val cubeA by primitive {
            cube {
                dimensions = xyz(10.0, 10.0, 10.0)
            }
        }
        val cubeB by primitive {
            cube {
                dimensions = xyz(5.0, 5.0, 5.0)
            }
        }
        export("cubeA")
        export("cubeB")
    """.trimIndent()

    private lateinit var workspaceId: String

    private fun setupWithTwoMeshes() {
        runBlocking {
            val env = ksrpcEnvironment { }
            val client = HttpClient { install(WebSockets) }
            val conn = client.asWebsocketConnection("${server.baseUrl}/konstructor", env)
            val service = conn.defaultChannel().toStub<Konstructor, String>()
            val ws = service.create(Space(id = "", name = "DisposalWs"))
            workspaceId = ws.id
            val kon = service.get(ws.id).create(
                Konstruction(name = "Disposal", workspaceId = ws.id, id = "")
            )
            service.konstruction(kon).set(twoTargetsScript)
        }
        loadApp()
        waitForBridge()
        page.reload()
        waitForBridge()
        waitForMainScreen()
        waitForMeshes(2, BUILD_TIMEOUT)
    }

    /** Wait until the scene holds [count] meshes and a few frames have rendered them. */
    private fun waitForMeshes(count: Int, timeoutMs: Double = DEFAULT_STATE_TIMEOUT) {
        waitForState("$THREE && $MESHES.length === $count", timeoutMs)
        // Geometries are uploaded (and counted in renderer.info) on first render.
        forceRenderAndWait(frameCount = 5, waitMs = 200)
    }

    private fun gpuGeometryCount(): Int =
        (page.evaluate("() => $THREE.renderer.info.memory.geometries") as Number).toInt()

    /** Record dispose events for every mesh currently in the scene. */
    private fun trackSceneMeshes() {
        page.evaluate(
            """() => {
            globalThis.__disposeLog = [];
            globalThis.__tracked = $MESHES;
            for (const m of globalThis.__tracked) {
                m.geometry.addEventListener('dispose', () => __disposeLog.push('g:' + m.uuid));
                m.material.addEventListener('dispose', () => __disposeLog.push('m:' + m.uuid));
            }
        }"""
        )
    }

    /**
     * `{"removed":r,"events":e}`: how many tracked meshes are no longer in the
     * scene, and how many dispose events (geometry + material) those meshes fired.
     */
    private fun removedMeshDisposal(): String = page.evaluate(
        """() => {
        const live = $THREE ? $THREE.scene.children : [];
        const removed = __tracked.filter(m => !live.includes(m));
        const events = __disposeLog.filter(e => removed.some(m => e.endsWith(':' + m.uuid)));
        return JSON.stringify({ removed: removed.length, events: events.length });
    }"""
    ) as String

    @Test
    fun removedTargetMeshReleasesGeometryAndMaterial() {
        setupWithTwoMeshes()
        trackSceneMeshes()

        bridgeAction("setTargetEnabled", """{"name":"cubeA","enabled":"false"}""")
        waitForMeshes(1)

        // One mesh left the scene; both its geometry and its material were disposed.
        assertEquals("""{"removed":1,"events":2}""", removedMeshDisposal())
    }

    @Test
    fun reloadingTargetsDoesNotAccumulateGpuGeometries() {
        setupWithTwoMeshes()
        val baseline = gpuGeometryCount()

        repeat(5) {
            bridgeAction("setTargetEnabled", """{"name":"cubeA","enabled":"false"}""")
            waitForMeshes(1)
            bridgeAction("setTargetEnabled", """{"name":"cubeA","enabled":"true"}""")
            waitForMeshes(2)
        }

        assertEquals(baseline, gpuGeometryCount(), "GPU geometry count after 5 reload cycles")
    }

    @Test
    fun rendererTeardownReleasesMeshes() {
        setupWithTwoMeshes()
        trackSceneMeshes()

        // Deleting the only workspace leaves MainScreen, disposing the renderer.
        bridgeActionNoWait("deleteWorkspace", workspaceId)
        waitForState("globalThis.__konstructor.state.screen !== 'main'")
        page.waitForFunction("() => !globalThis.__konstructor_three")

        assertEquals("""{"removed":2,"events":4}""", removedMeshDisposal())
    }

    companion object {
        private const val THREE = "globalThis.__konstructor_three"
        private const val MESHES = "$THREE.scene.children.filter(c => c.isMesh)"
    }
}
