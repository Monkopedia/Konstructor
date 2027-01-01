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
import com.monkopedia.konstructor.common.Konstruction
import com.monkopedia.konstructor.common.Konstructor
import com.monkopedia.konstructor.common.Space
import com.monkopedia.konstructor.common.TaskStatus
import com.monkopedia.ksrpc.ksrpcEnvironment
import com.monkopedia.ksrpc.ktor.websocket.asWebsocketConnection
import com.monkopedia.ksrpc.toStub
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Ignore
import org.junit.Test

/**
 * Visual-regression coverage for the Compose migration (issue #3).
 *
 * The DOM-level chrome (Loading/Empty screens, index.html scaffolding) can be
 * screenshotted and pixel-diffed against `e2e/baselines/` via
 * [BaselineComparison]. Adding a new baseline check is one line:
 *
 * ```
 * assertBaseline("01-empty-state", maxDiffFraction = 0.40)
 * ```
 *
 * The harness runs a headed browser (under Xvfb in CI), so screenshots include
 * the WebGL/Skiko canvas and the rendered model is compared too. Camera-widget
 * arrows (#3) and editor line decorations (#4) are still `@Ignore`-d scaffolds
 * recording the intent and baseline mapping.
 */
class MigrationVisualRegressionTest : BaseE2eTest() {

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

    /** Capture the full page once two captures, ten frames apart, are identical. */
    private fun settledScreenshot(): ByteArray {
        val options = Page.ScreenshotOptions().setFullPage(true)
        var previous = page.screenshot(options)
        repeat(50) {
            forceRenderAndWait(frameCount = 10, waitMs = 0)
            val current = page.screenshot(options)
            if (current.contentEquals(previous)) return current
            previous = current
        }
        fail("Page never settled: no two consecutive screenshots were identical")
    }

    /**
     * Capture the current full page and diff it against a named baseline.
     *
     * A MISSING baseline is a FAILURE, not a silent pass — otherwise this gate
     * measures nothing (issue #82c). The sanctioned way to establish a baseline
     * is to run with `-PupdateBaselines` (or `-DupdateBaselines=true`): in that
     * mode a missing baseline is written from the captured actual and the test
     * SKIPs (so the next ordinary run compares against it). A plain run with a
     * missing baseline FAILS.
     */
    private fun assertBaseline(name: String, maxDiffFraction: Double) {
        val png = settledScreenshot()
        val result = BaselineComparison.compare(png, name)
        if (!result.baselineExists) {
            if (System.getProperty("updateBaselines") == "true") {
                val target = BaselineComparison.baselineFor(name)
                target.parentFile?.mkdirs()
                target.writeBytes(png)
                assumeTrue(
                    "Established new baseline '$name' at ${target.absolutePath}; " +
                        "re-run without -PupdateBaselines to compare against it.",
                    false
                )
                return
            }
            fail(
                "No baseline '$name' — run with -PupdateBaselines to establish it. " +
                    "Captured actual is under build/screenshots/$name-actual.png."
            )
        }
        assertTrue(
            result.sameSize,
            "Screenshot '$name' size differs from baseline — layout regression?"
        )
        assertTrue(
            result.diffFraction <= maxDiffFraction,
            "Screenshot '$name' diff ${result.diffFraction} exceeds tolerance " +
                "$maxDiffFraction (actual: ${result.diffImagePath})"
        )
    }

    /**
     * DOM-level smoke baseline for the empty state. This is the one screen whose
     * pixels do not depend on the WebGL canvas, so it can run headlessly with a
     * generous tolerance (Compose/Skiko is not pixel-identical to pre-migration
     * React). Primarily guards against gross layout/size regressions.
     */
    @Test
    @MigrationRegression(0, "Empty-state screen renders at the expected size/layout")
    fun emptyStateMatchesBaselineShape() {
        loadApp()
        waitForBridge()
        waitForNotLoading(20000.0)
        page.waitForTimeout(1500.0)
        // Tolerance is loose: this guards orientation/layout, not exact pixels.
        assertBaseline("01-empty-state", maxDiffFraction = 0.60)
    }

    /**
     * Finding #3 / commit ffd53fe: kcsg geometry must render Z-up (CAD), not with
     * the three.js default camera that showed it rotated 90° about X. Baseline:
     * `13-rendered-model-editor.png`.
     *
     * No differing pixels are allowed: the whole cube is under 1% of the page, and
     * the pre-ffd53fe camera changes only 0.18% of it. This covers the initial view
     * only; `camera.up` on its own does not affect it (it does affect orbiting).
     */
    @Test
    @MigrationRegression(3, "Rendered model uses Z-up orientation (not 90deg rotated)")
    fun renderedModelIsZUp() {
        val service = connectService()
        runBlocking {
            val ws = service.create(Space(id = "", name = "ZupWs"))
            val workspace = service.get(ws.id)
            val kon = workspace.create(Konstruction(name = "cube", workspaceId = ws.id, id = ""))
            val ks = service.konstruction(kon)
            ks.set(cubeScript)
            assert(ks.compile().status == TaskStatus.SUCCESS)
            assert(ks.konstruct("simpleCube").status == TaskStatus.SUCCESS)
        }
        loadApp()
        waitForBridge()
        bridgeAction("setCodePaneMode", "EDITOR")
        waitForMainScreen()
        // The editor reports its cursor line once the script is loaded into it.
        waitForState("globalThis.__konstructor.state.cursorLine === 1")
        waitForState("$THREE && $MESHES.length === 1", BUILD_TIMEOUT)
        assertBaseline("13-rendered-model-editor", maxDiffFraction = 0.0)
    }

    /**
     * Finding #3 (open): the camera orientation widget (red/green/blue XYZ
     * arrows from arrow.stl, gated on showCameraWidget) was replaced by a plain
     * three.js AxesHelper not wired to the setting. Baseline would be a new
     * capture with the widget enabled. Canvas-dependent + setting not wired, so
     * this stays @Ignore until both are addressed.
     */
    @Test
    @Ignore(
        "Open regression #3 — camera widget not wired + canvas not headless-readable. See $MIGRATION_ISSUE"
    )
    @MigrationRegression(3, "Camera-widget XYZ arrows show when showCameraWidget is on")
    fun cameraWidgetArrowsRenderWhenEnabled() {
        loadApp()
        waitForBridge()
        // Needs a `setShowCameraWidget` bridge action and canvas readback.
        error("showCameraWidget not wired to the renderer; canvas not headless-verifiable")
    }

    /**
     * Finding #4: pre-migration CodeMirrorDecorations marked error/warning lines
     * red/yellow with hover messages. The new editor wires kodemirror's
     * linter+lintGutter via [com.monkopedia.konstructor.frontend.ui.editor]'s
     * toDiagnostics (EditorDiagnostics.kt) — so the feature is RESTORED — but the
     * decorations paint on the Compose canvas and cannot be read headlessly. The
     * data-contract half (compile errors carry line numbers that toDiagnostics
     * maps) is asserted in BuildAndDownloadStlTest.testCompilationErrorReportsMessages
     * and MigrationRegressionStateTest.compileErrorsCarryLineForDecorations.
     * Baseline: `old-editor-highlighted.png`.
     */
    @Test
    @Ignore(
        "Decorations restored (EditorDiagnostics.kt) but paint on canvas; not headless-readable. See $MIGRATION_ISSUE"
    )
    @MigrationRegression(4, "Compile errors decorate the offending line (red), not just a count")
    fun compileErrorDecoratesLine() {
        error("Editor decorations render on the Compose canvas; verify on a real display")
    }

    companion object {
        private const val THREE = "globalThis.__konstructor_three"
        private const val MESHES = "$THREE.scene.children.filter(c => c.isMesh)"
    }
}
