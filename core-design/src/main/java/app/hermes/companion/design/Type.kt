package app.hermes.companion.design

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Platform typography; sizes and line heights scale with the user's font setting. */
@Immutable
data class CompanionTypographyTokens(
    val display: TextStyle = role(28, 36, FontWeight.Bold),
    val title: TextStyle = role(22, 28, FontWeight.SemiBold),
    val titleSmall: TextStyle = role(18, 24, FontWeight.SemiBold),
    val body: TextStyle = role(16, 24),
    val bodyEmphasis: TextStyle = role(16, 24, FontWeight.Medium),
    val label: TextStyle = role(14, 20, FontWeight.Medium),
    val caption: TextStyle = role(12, 16),
    val mono: TextStyle = role(13, 20).copy(fontFamily = FontFamily.Monospace, fontFeatureSettings = "tnum"),
    val navigationLabel: TextStyle = role(12, 16, FontWeight.Medium),
)

private fun role(size: Int, lineHeight: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(
    fontFamily = FontFamily.SansSerif, fontWeight = weight, fontSize = size.sp,
    lineHeight = lineHeight.sp, letterSpacing = 0.sp,
)

/** Existing role names remain aliases to the active semantic typography. */
object CompanionType {
    private val roles @Composable @ReadOnlyComposable get() = LocalCompanionTokens.current.typography
    val Display @Composable @ReadOnlyComposable get() = roles.display.copy(color = CompanionColor.Text)
    val Title @Composable @ReadOnlyComposable get() = roles.title.copy(color = CompanionColor.Text)
    val TitleSmall @Composable @ReadOnlyComposable get() = roles.titleSmall.copy(color = CompanionColor.Text)
    val Body @Composable @ReadOnlyComposable get() = roles.body.copy(color = CompanionColor.Text)
    val BodyEmphasis @Composable @ReadOnlyComposable get() = roles.bodyEmphasis.copy(color = CompanionColor.Text)
    val RowTitle @Composable @ReadOnlyComposable get() = BodyEmphasis
    val Label @Composable @ReadOnlyComposable get() = roles.label.copy(color = CompanionColor.Text)
    val Caption @Composable @ReadOnlyComposable get() = roles.caption.copy(color = CompanionColor.TextDim)
    val Mono @Composable @ReadOnlyComposable get() = roles.mono.copy(color = CompanionColor.Text)
    val NavigationLabel @Composable @ReadOnlyComposable get() = roles.navigationLabel.copy(color = CompanionColor.Text)
    val MonoSmall @Composable @ReadOnlyComposable get() = Mono.copy(color = CompanionColor.TextDim)
}
