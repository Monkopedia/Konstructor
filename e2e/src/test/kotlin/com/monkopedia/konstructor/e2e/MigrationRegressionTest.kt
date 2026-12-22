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
import com.microsoft.playwright.Page
import com.microsoft.playwright.options.FilePayload
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.KonstructionType
import com.monkopedia.konstructor.common.Konstructor
import com.monkopedia.konstructor.common.Space
import com.monkopedia.konstructor.common.TaskStatus
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.ktor.websocket.asWebsocketConnection
import com.monkopedia.ksrpc.toStub
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import java.net.HttpURLConnection
import java.net.URL
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Ignore
import org.junit.Test

/**
 * Codifies the Compose-migration regressions catalogued in issue #3.
 *
 * Tests split into two groups:
 *  - **Locked-in fixes** (passing): selection persistence (#0596479), render
 *    cache-busting (#7adf24c), the localStorage `konstructor.` prefix
 *    contract, "show code on left" pane swap, and STL upload. These fail if
 *    the fix regresses.
 *  - **Open regressions** (`@Ignore`): sync-conflict detection. The body
 *    encodes the *expected* pre-migration behavior; the `@Ignore` reason links
 *    the issue so CI stays green.
 *
 * Headless note: assertions here go through the TestBridge state, the ksrpc API,
 * HTTP, and DOM layout — none require reading the WebGL canvas, which cannot be verified
 * headlessly. Canvas-visual regressions live in [MigrationVisualRegressionTest].
 */
class MigrationRegressionTest : BaseE2eTest() {

    private val cubeScript = """
        val simpleCube by primitive {
            cube {
                dimensions = xyz(10.0, 10.0, 10.0)
            }
        }
        export("simpleCube")
    """.trimIndent()

    private fun connectService(): Konstructor = runBlocking {
        val env = ksrpcEnvironment { }
        val client = HttpClient { install(WebSockets) }
        val conn = client.asWebsocketConnection("${server.baseUrl}/konstructor", env)
        conn.defaultChannel().toStub<Konstructor, String>()
    }

    private fun localStorageKeys(): List<String> {
        val raw = page.evaluate(
            "() => JSON.stringify(Object.keys(globalThis.localStorage))"
        )?.toString() ?: "[]"
        return json.decodeFromString<List<String>>(raw)
    }

    // --- Locked-in fixes (must keep passing) --------------------------------

    /**
     * Finding #5b / commit 0596479: a fresh page load must restore the user's
     * last workspace selection instead of auto-selecting the first workspace.
     * Pre-migration GlobalFlows persisted this; the Compose-era ViewModels
     * originally used plain MutableStateFlow and lost it on reload.
     */
    @Test
    @MigrationRegression(5, "Workspace selection persists across reload")
    fun workspaceSelectionPersistsAcrossReload() {
        val service = connectService()
        // Two workspaces so "restored" differs from "auto-select first".
        runBlocking {
            service.create(Space(id = "", name = "First"))
            service.create(Space(id = "", name = "Second"))
        }

        loadApp()
        waitForBridge()
        waitForMainScreen()

        val ids = bridgeStateStringList("workspaceIds")
        assertEquals(2, ids.size, "expected two workspaces")
        // Select the SECOND workspace (not the default-first).
        val target = ids[1]
        bridgeAction("selectWorkspace", target)
        page.waitForTimeout(500.0)
        assertEquals(target, bridgeStateString("selectedWorkspaceId"))

        // Fresh page load.
        page.reload()
        waitForBridge()
        waitForMainScreen()

        assertEquals(
            target,
            bridgeStateString("selectedWorkspaceId"),
            "selection must survive reload (regression #3, fixed in 0596479)"
        )
    }

    /**
     * Finding #9 / commit 0596479: persisted state moved under a
     * `konstructor.`-prefixed namespace. Verify the prefix is actually used and
     * that the orphaned pre-migration unprefixed keys are not being written.
     */
    @Test
    @MigrationRegression(9, "Persisted localStorage keys use konstructor. prefix")
    fun persistedKeysUseKonstructorPrefix() {
        loadApp()
        waitForBridge()

        // Mutate a couple of persisted settings so their keys get written.
        bridgeAction("setEditorTheme", "ONE_DARK")
        bridgeAction("setKeymap", "EMACS")
        page.waitForTimeout(500.0)

        val keys = localStorageKeys()
        val persisted = keys.filter { it.startsWith("konstructor.") }
        assertTrue(
            persisted.any { it == "konstructor.editorTheme" },
            "editorTheme should persist under the prefix, got: $keys"
        )
        assertTrue(
            persisted.any { it == "konstructor.keymap" },
            "keymap should persist under the prefix, got: $keys"
        )
        // Pre-migration orphan keys must not be re-introduced.
        assertFalse(keys.contains("workspace"), "orphaned unprefixed 'workspace' key present")
        assertFalse(
            keys.contains("settings.showFps"),
            "orphaned unprefixed 'settings.showFps' key present"
        )
    }

    /**
     * Finding #5a / commit 7adf24c: rebuilt geometry keeps a stable path, so the
     * frontend appends a monotonic `?v=N` cache-bust token to force a reload.
     * The `/model/{target...}` route must resolve purely by path segments and
     * ignore the query, otherwise the cache-bust would 404.
     *
     * This is the server-side half of the render-reload fix and is the only part
     * verifiable headlessly (the canvas reload itself cannot be read back).
     */
    @Test
    @MigrationRegression(5, "Render model route ignores cache-bust query token")
    fun renderModelRouteIgnoresCacheBustQuery() {
        val service = connectService()
        val modelPath = runBlocking {
            val ws = service.create(Space(id = "", name = "RenderWs"))
            val workspace = service.get(ws.id)
            val kon = workspace.create(
                Konstruction(name = "cube", workspaceId = ws.id, id = "")
            )
            val ks = service.konstruction(kon)
            ks.set(cubeScript)
            assertEquals(TaskStatus.SUCCESS, ks.compile().status, "compile failed")
            assertEquals(TaskStatus.SUCCESS, ks.konstruct("simpleCube").status, "build failed")
            ks.konstructed("simpleCube")
        }
        assertNotNull(modelPath, "konstructed() should return a model path")

        val plain = fetchText("${server.baseUrl}/$modelPath")
        // Frontend appends a token like ?v=3; route must ignore it.
        val busted = fetchText("${server.baseUrl}/$modelPath?v=999")

        assertTrue(plain.first == 200, "plain model fetch should 200, got ${plain.first}")
        assertTrue(busted.first == 200, "cache-busted model fetch should 200, got ${busted.first}")
        assertEquals(
            plain.second,
            busted.second,
            "cache-bust query must not change the served bytes (regression #3, fixed in 7adf24c)"
        )
    }

    private fun fetchText(url: String): Pair<Int, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 5000
        val code = conn.responseCode
        val body = if (code in 200..299) {
            conn.inputStream.bufferedReader().readText()
        } else {
            ""
        }
        return code to body
    }

    /**
     * Finding #1 (fixed; locked in by issue #86): toggling "Show code on left"
     * swaps the code and GL panes. GlRenderer applies the setting to the DOM via
     * `setCodeOnLeft` (flex `order` on `#gl-pane` / `#compose-pane`). This reads
     * the panes' real on-screen positions, so it fails if the setting stops
     * reaching the layout.
     */
    @Test
    @MigrationRegression(1, "Toggling showCodeLeft swaps the code/GL panes")
    fun showCodeLeftSwapsPanes() {
        runBlocking { connectService().create(Space(id = "", name = "PaneWs")) }
        loadApp()
        waitForBridge()
        waitForMainScreen()

        assertCodePaneSide("RIGHT")
        bridgeAction("setShowCodeLeft", "true")
        assertCodePaneSide("LEFT")
        bridgeAction("setShowCodeLeft", "false")
        assertCodePaneSide("RIGHT")
    }

    private fun assertCodePaneSide(expected: String) {
        // The layout change lands on a later frame than the bridge version bump.
        runCatching {
            page.waitForFunction(
                "(side) => ($CODE_PANE_SIDE_JS) === side",
                expected,
                Page.WaitForFunctionOptions().setTimeout(5000.0)
            )
        }
        assertEquals(
            expected,
            page.evaluate("() => $CODE_PANE_SIDE_JS"),
            "#compose-pane (code) should be on the $expected of #gl-pane"
        )
    }

    /**
     * Finding #2 (fixed; locked in by issue #86): "Upload STL" opens a real
     * file picker and uploads the chosen file as an STL konstruction. Drives
     * `NavigationDialogViewModel.pickAndUploadStl` — the same call the
     * navigation pane's upload row makes — answers the native file chooser,
     * and checks the server received the file. Fails if the upload is stubbed
     * out again (no chooser opens) or the bytes never reach the backend.
     */
    @Test
    @MigrationRegression(2, "STL upload opens a file picker and uploads the chosen file")
    fun stlUploadOpensPickerAndUploadsFile() {
        val service = connectService()
        val wsId = runBlocking { service.create(Space(id = "", name = "UploadWs")).id }
        loadApp()
        waitForBridge()
        waitForMainScreen()

        val chooser = page.waitForFileChooser(
            Page.WaitForFileChooserOptions().setTimeout(10000.0)
        ) {
            bridgeActionNoWait("pickAndUploadStl", wsId)
        }
        chooser.setFiles(FilePayload("Wedge.stl", "model/stl", wedgeStl.toByteArray()))

        // The konstruction is created before its bytes are written; wait for both.
        val deadline = System.currentTimeMillis() + 10000
        var uploaded: Konstruction? = null
        var content: String? = null
        while (content != wedgeStl && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
            uploaded = runBlocking { service.get(wsId).list() }.singleOrNull()
            content = uploaded?.let { runBlocking { service.konstruction(it).fetch() } }
        }
        val kon = assertNotNull(uploaded, "picking a file should create a konstruction")
        assertEquals("Wedge", kon.name, "name should be the file name minus .stl")
        assertEquals(KonstructionType.STL, kon.type)
        assertEquals(wedgeStl, content, "uploaded STL bytes should round-trip")
    }

    private val wedgeStl = """
        solid wedge
        facet normal 0 0 1
          outer loop
            vertex 0 0 0
            vertex 1 0 0
            vertex 0 1 0
          endloop
        endfacet
        endsolid wedge
    """.trimIndent()

    // --- Open regressions (documented, @Ignore so CI stays green) -----------

    /**
     * Finding #5c: SyncConflictDialog exists (ui/dialogs/SyncConflictDialog.kt)
     * but is never invoked — `onContentChange` silently overwrites local edits
     * when the server copy diverges. Pre-migration detected the conflict and
     * prompted the user (Overwrite / Discard).
     *
     * Expected behavior: with unsaved local edits, a concurrent server-side
     * change to the same konstruction should raise the sync-conflict dialog
     * rather than clobbering local content.
     */
    @Test
    @Ignore("Open regression #5 — sync-conflict detection never fires; see $MIGRATION_ISSUE")
    @MigrationRegression(5, "Concurrent server edit raises the sync-conflict dialog")
    fun syncConflictDialogFiresOnConcurrentEdit() {
        loadApp()
        waitForBridge()
        // The dialog's visibility (NavigationDialogViewModel.showSyncConflict) is
        // never set true, and is not exposed in the bridge snapshot. When the
        // detection is wired, expose `state.syncConflictVisible` and assert it
        // flips to true after a concurrent server-side `ks.set(...)` lands while
        // the editor holds dirty local content.
        error("SyncConflictDialog is wired into MainScreen but never triggered")
    }
}

/** "LEFT" when the code pane (#compose-pane) is laid out left of #gl-pane, else "RIGHT". */
private const val CODE_PANE_SIDE_JS =
    "document.getElementById('compose-pane').getBoundingClientRect().left < " +
        "document.getElementById('gl-pane').getBoundingClientRect().left ? 'LEFT' : 'RIGHT'"
