package app.hermes.companion.insets

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.File

/**
 * System-bar and keyboard sizes a real phone reports, in dp. Compose reads these through the same
 * WindowInsets APIs the production code uses, so a control placed under a bar fails here.
 */
data class InsetProfile(val name: String, val statusDp: Int, val navDp: Int, val cutoutDp: Int = 0, val imeDp: Int = 0) {
    val keyboard get() = imeDp > 0
}

object InsetProfiles {
    /** Gesture navigation, punch-hole status bar (the S22 in practice). */
    val Gesture = InsetProfile("gesture", statusDp = 32, navDp = 24)
    /** Three-button navigation with a short status bar. */
    val ThreeButton = InsetProfile("3button", statusDp = 24, navDp = 48)
    /** A tall notch that extends below a short status bar, so only display-cutout handling clears it. */
    val Notch = InsetProfile("notch", statusDp = 24, navDp = 24, cutoutDp = 44)
    /** Gesture navigation with the keyboard open. */
    val Keyboard = InsetProfile("keyboard", statusDp = 32, navDp = 24, imeDp = 300)
    val Everyday = listOf(Gesture, ThreeButton, Notch)
}

typealias ComposeRule = AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>

data class InsetViolation(val screen: String, val profile: String, val kind: String, val node: String, val detail: String, val bounds: Rect? = null) {
    override fun toString() = "[$screen @ ${profile}] $kind: $node ($detail)"
}

/** Call before `setContent` so the window lays out edge-to-edge like the real activities do. */
fun prepareEdgeToEdge(rule: ComposeRule) {
    rule.runOnUiThread { WindowCompat.setDecorFitsSystemWindows(rule.activity.window, false) }
}

private fun windowRoots() = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.width > 0 && it.height > 0 }

/** Injects [p] into every window of the activity (the main window and any sheet or dialog windows). */
fun applyInsets(rule: ComposeRule, density: Float, p: InsetProfile) {
    fun px(dp: Int) = (dp * density).toInt()
    val builder = WindowInsetsCompat.Builder()
        .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, px(p.statusDp), 0, 0))
        .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, px(p.navDp)))
    if (p.cutoutDp > 0) builder.setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(0, px(p.cutoutDp), 0, 0))
    if (p.imeDp > 0) builder.setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, px(p.imeDp)))
        .setVisible(WindowInsetsCompat.Type.ime(), true)
    val insets = builder.build()
    // Compose registers its inset listener on first composition and a screen switch can drop it briefly, so deliver twice:
    // once to (re)attach the listeners, once to hand over the values.
    repeat(2) {
        rule.runOnUiThread { windowRoots().forEach { ViewCompat.dispatchApplyWindowInsets(it, insets) } }
        rule.mainClock.advanceTimeBy(300)
        rule.waitForIdle()
    }
}

private class Box(val node: SemanticsNode, val rect: Rect, val textField: Boolean)

private fun describe(n: SemanticsNode): String {
    val c = n.config
    val text = c.getOrNull(SemanticsProperties.Text)?.joinToString("/") { it.text }
    val desc = c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("/")
    val tag = c.getOrNull(SemanticsProperties.TestTag)
    return listOfNotNull(tag?.let { "#$it" }, text?.take(32)?.let { "\"$it\"" }, desc?.take(32)?.let { "<$it>" }).joinToString(" ").ifBlank { "node ${n.id}" }
}

/** True when an ancestor scrolls vertically and the content is not at the matching end. */
private fun scrolledAway(n: SemanticsNode, top: Boolean): Boolean {
    var p: SemanticsNode? = n.parent
    while (p != null) {
        val range = p.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        if (range != null) {
            val v = range.value(); val max = range.maxValue()
            if (max > 0f) return if (top) v > 0.5f else v < max - 0.5f
        }
        p = p.parent
    }
    return false
}

private fun inMainWindow(n: SemanticsNode, mainWidth: Int, mainHeight: Int): Boolean {
    val view = (n.root as? ViewRootForTest)?.view?.rootView ?: return true
    return view.width == mainWidth && view.height == mainHeight
}

/** Every interactive node that breaks a safe-area or overlap rule for [p]. */
fun findViolations(rule: ComposeRule, screen: String, density: Float, p: InsetProfile): List<InsetViolation> {
    val decor = rule.activity.window.decorView
    val w = decor.width.toFloat(); val h = decor.height.toFloat()
    fun px(dp: Int) = dp * density
    val topUnsafe = maxOf(px(p.statusDp), px(p.cutoutDp))
    val bottomUnsafe = if (p.keyboard) maxOf(px(p.navDp), px(p.imeDp)) else px(p.navDp)
    val safeTop = topUnsafe; val safeBottom = h - bottomUnsafe
    val interactive = hasClickAction() or hasSetTextAction() or SemanticsMatcher.keyIsDefined(SemanticsActions.OnClick)
    val fullScreen = rule.onAllNodes(interactive).fetchSemanticsNodes().filter { inMainWindow(it, decor.width, decor.height) }
    // A modal sheet or dialog covers the page behind it: check only the topmost modal window, never both windows at once.
    fun rootView(n: SemanticsNode) = (n.root as? ViewRootForTest)?.view?.rootView
    val modal = fullScreen.filter { rootView(it) != null && rootView(it) !== decor }
    val scope = if (modal.isNotEmpty()) modal else fullScreen
    // Backdrops and scrims span the whole window on purpose; they are not controls to keep clear of the bars.
    val boxes = scope.map { Box(it, it.boundsInRoot, it.config.contains(SemanticsActions.SetText)) }
        .filter { it.rect.width > 1f && it.rect.height > 1f }
        .filter { it.rect.width * it.rect.height < 0.85f * w * h }
        // A shorter backdrop (the keyboard shrinks the window) is still a scrim: full width, starting at the top, tall.
        .filter { !(it.rect.top <= 0.5f && it.rect.width >= 0.98f * w && it.rect.height > 0.4f * h) }
    val out = mutableListOf<InsetViolation>()
    boxes.forEach { b ->
        val r = b.rect
        val clipped = r.top < -0.5f || r.bottom > h + 0.5f || r.left < -0.5f || r.right > w + 0.5f
        if (clipped) return@forEach
        val name = describe(b.node)
        if (r.top < safeTop - 0.5f && !scrolledAway(b.node, top = true))
            out += InsetViolation(screen, p.name, "under the status bar or cutout", name, "top=${"%.0f".format(r.top / density)}dp, safe from ${"%.0f".format(safeTop / density)}dp", r)
        if (r.bottom > safeBottom + 0.5f && !scrolledAway(b.node, top = false))
            out += InsetViolation(screen, p.name, if (p.keyboard) "under the keyboard or navigation bar" else "under the navigation bar", name,
                "bottom=${"%.0f".format(r.bottom / density)}dp, safe to ${"%.0f".format(safeBottom / density)}dp", r)
        if (r.left < -0.5f || r.right > w + 0.5f) out += InsetViolation(screen, p.name, "outside the screen sides", name, "", r)
    }
    // Overlapping hit targets: partial overlap only (a clickable row that contains a button is fine).
    for (i in boxes.indices) for (j in i + 1 until boxes.size) {
        val a = boxes[i].rect; val c = boxes[j].rect
        val inter = a.intersect(c)
        if (inter.width <= 1f || inter.height <= 1f) continue
        val contained = (a.left <= c.left + 0.5f && a.top <= c.top + 0.5f && a.right >= c.right - 0.5f && a.bottom >= c.bottom - 0.5f) ||
            (c.left <= a.left + 0.5f && c.top <= a.top + 0.5f && c.right >= a.right - 0.5f && c.bottom >= a.bottom - 0.5f)
        if (!contained && inter.width * inter.height > 16f)
            out += InsetViolation(screen, p.name, "overlapping tap targets", "${describe(boxes[i].node)} x ${describe(boxes[j].node)}",
                "${"%.0f".format(inter.width / density)}x${"%.0f".format(inter.height / density)}dp", inter)
    }
    return out
}

/** Draws every window plus the unsafe bands (red top/bottom, blue keyboard) and outlines each violation. */
fun captureWithInsets(rule: ComposeRule, name: String, density: Float, p: InsetProfile, violations: List<InsetViolation>, dir: String = "build/reports/insets") {
    rule.waitForIdle()
    val decor = rule.activity.window.decorView
    val bmp = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
    rule.runOnIdle {
        val canvas = Canvas(bmp)
        val roots = windowRoots().filter { it.isShown }
        if (roots.isEmpty()) decor.draw(canvas) else roots.forEach { it.draw(canvas) }
        val band = Paint().apply { color = Color.argb(70, 255, 0, 0) }
        val ime = Paint().apply { color = Color.argb(70, 0, 80, 255) }
        fun px(dp: Int) = dp * density
        canvas.drawRect(0f, 0f, bmp.width.toFloat(), maxOf(px(p.statusDp), px(p.cutoutDp)), band)
        canvas.drawRect(0f, bmp.height - px(p.navDp), bmp.width.toFloat(), bmp.height.toFloat(), band)
        if (p.keyboard) canvas.drawRect(0f, bmp.height - px(p.imeDp), bmp.width.toFloat(), bmp.height.toFloat(), ime)
        val outline = Paint().apply { color = Color.MAGENTA; style = Paint.Style.STROKE; strokeWidth = 4f }
        violations.forEach { v -> v.bounds?.let { canvas.drawRect(RectF(it.left, it.top, it.right, it.bottom), outline) } }
    }
    File(dir, "$name.png").apply { parentFile?.mkdirs() }.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    bmp.recycle()
}

/** Writes all violations to a report file and returns them, so a test can assert on the whole set at once. */
fun writeReport(fileName: String, violations: List<InsetViolation>) {
    File("build/reports/insets", fileName).apply { parentFile?.mkdirs() }
        .writeText(if (violations.isEmpty()) "no violations\n" else violations.joinToString("\n") + "\n")
}
