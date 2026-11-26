package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
/** Every bundled symbol at 24 and 20 dp, beside a Geist label, for weight and fill review. Captures only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w412dp-h1500dp-night-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SymbolSheetRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun render(name: String) {
        rule.activity.actionBar?.hide()
        rule.setContent {
            CompanionTheme {
                FlowRow(Modifier.fillMaxSize().background(CompanionColor.Void).padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    symbolNames.forEach { symbol ->
                        Column(Modifier.width(62.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                StudioSymbol(symbol, CompanionColor.Text)
                                StudioSymbol(symbol, CompanionColor.Text, size = 20.dp)
                            }
                            Text(symbol, style = CompanionType.Caption, maxLines = 1)
                        }
                    }
                    Text("Bots · Chats · Device", style = CompanionType.Label)
                }
            }
        }
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { decor.draw(Canvas(bitmap)) }
        File("build/reports/symbols/$name.png").apply { parentFile?.mkdirs() }
            .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun darkSymbols() = render("symbols-dark")

    @Test
    @Config(qualifiers = "w412dp-h1500dp-notnight-xhdpi")
    fun lightSymbols() = render("symbols-light")
}
