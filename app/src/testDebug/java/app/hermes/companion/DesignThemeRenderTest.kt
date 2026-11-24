package app.hermes.companion

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import app.hermes.companion.design.CompanionColor
import app.hermes.companion.design.CompanionTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class)
class DesignThemeRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    @Test fun defaultThemeUsesRoundedShapes() {
        var rounded = false
        rule.setContent { CompanionTheme {
            val shapes = androidx.compose.material3.MaterialTheme.shapes
            rounded = listOf(shapes.extraSmall, shapes.small, shapes.medium, shapes.large, shapes.extraLarge)
                .all { it is androidx.compose.foundation.shape.RoundedCornerShape }
            Text("Companion shapes")
        } }
        rule.runOnIdle { org.junit.Assert.assertTrue("Default theme must use rounded shapes", rounded) }
    }

    @Test fun signalAliasUsesTheActiveAccentInEveryStyleAndMode() {
        val captured = mutableMapOf<Pair<Boolean, app.hermes.companion.model.InterfaceStyle>, androidx.compose.ui.graphics.Color>()
        rule.setContent {
            for (dark in listOf(false, true)) for (style in app.hermes.companion.model.InterfaceStyle.entries) {
                CompanionTheme(mode = if (dark) app.hermes.companion.model.AppearanceMode.DARK else app.hermes.companion.model.AppearanceMode.LIGHT,
                    interfaceStyle = style) {
                    captured[dark to style] = CompanionColor.Signal
                }
            }
        }
        rule.runOnIdle {
            for ((key, alias) in captured) {
                assertEquals(app.hermes.companion.design.companionTokens(key.first, key.second).colors.accent, alias)
            }
            assertEquals(4, captured.size)
        }
    }

    @Test fun defaultTextAndPrimaryButtonsUseSemanticForegrounds() {
        var expectedText = androidx.compose.ui.graphics.Color.Unspecified
        var expectedOnAccent = androidx.compose.ui.graphics.Color.Unspecified
        rule.setContent { CompanionTheme {
            expectedText = CompanionColor.Text
            expectedOnAccent = app.hermes.companion.design.LocalCompanionTokens.current.colors.onAccent
            Column {
            Text("Canvas text")
            Button(onClick = {}) { Text("Primary action") }
        } } }
        fun textColor(label: String): androidx.compose.ui.graphics.Color {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            rule.onNodeWithText(label).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            return layouts.single().layoutInput.style.color
        }
        assertEquals(expectedText, textColor("Canvas text"))
        assertEquals(expectedOnAccent, textColor("Primary action"))
    }
}
