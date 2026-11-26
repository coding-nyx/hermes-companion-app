package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermes.companion.design.*
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalLayoutApi::class)
/** Release-revamp primitives with synthetic values: avatars, chips, segments, empty state. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class,
    qualifiers = "w412dp-h1400dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesignSystemSpecimenRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val bots = listOf("default", "ash", "coder", "knight", "research", "ops", "notes", "scout")

    @Composable
    private fun AtFontScale(scale: Float, content: @Composable () -> Unit) {
        val density = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(density.density, scale), content = content)
    }

    private fun render(name: String) {
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme {
                Column(
                    Modifier.fillMaxSize().background(CompanionColor.Void).padding(vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        SectionHeader("Identity tints")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            bots.forEach { IdentityAvatar(it, it) }
                            IdentityAvatar("room", "Room", group = true)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            IdentityAvatar("coder", "coder", size = 28.dp)
                            IdentityAvatar("coder", "coder", size = 20.dp)
                            Row(horizontalArrangement = Arrangement.spacedBy((-8).dp)) {
                                listOf("coder", "ops", "ash").forEach { IdentityAvatar(it, it, size = 24.dp, ringed = true) }
                            }
                        }
                        SectionHeader("Status")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusChip("Off", StatusTone.IDLE)
                            StatusChip("Ready", StatusTone.READY)
                            StatusChip("Agent in control", StatusTone.LIVE)
                            StatusChip("Private entry", StatusTone.CAUTION)
                        }
                        HeaderContext(ConnectionStatus.SAMPLE, "Hermes", "coder", {}, {})
                        SectionHeader("Segmented control")
                        SegmentedControl(listOf("Hermes", "OpenClaw", "Codync"), 0, {})
                        SegmentedControl(listOf("Control", "Clients", "Access", "Alerts"), 2, {}, role = Role.Tab)
                    }
                    FilterChipRow(listOf("All" to null, "Unread" to 3, "Rooms" to 0, "Archived" to null), 0, {},
                        trailing = { FilterChip("Sort: Recent", false, {}, trailingSymbol = "expand_more") })
                    TopScrollEdge(visible = true)
                    Column(Modifier.padding(horizontal = 20.dp)) {
                        SectionHeader("Segmented control at 1.5× text")
                        AtFontScale(1.5f) { SegmentedControl(listOf("Hermes", "OpenClaw", "Codync"), 1, {}) }
                    }
                    Box(Modifier.fillMaxWidth().height(320.dp)) {
                        EmptyState("chat_bubble", "No chats yet", "Start a conversation with one of your bots.", "New chat", {})
                    }
                    Text("Synthetic specimens · no connected host.", style = CompanionType.Caption,
                        modifier = Modifier.padding(horizontal = 20.dp))
                }
            }
        }
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithTag("empty.action").assertHasClickAction()
        rule.onAllNodesWithTag("filter.chip.1").onFirst().assert(hasText("Unread 3"))
        rule.onNodeWithText("Rooms 0").assertDoesNotExist()
        rule.onNodeWithContentDescription("Status: Agent in control").assertExists()
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { decor.draw(Canvas(bitmap)) }
        File("build/reports/design-system/$name.png").apply { parentFile?.mkdirs() }
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertPixelGolden(name, bitmap)
        bitmap.recycle()
    }

    @Test fun darkPrimitives() = render("primitives-dark")

    @Test
    @Config(qualifiers = "w412dp-h1400dp-notnight-xhdpi")
    fun lightPrimitives() = render("primitives-light")
}
