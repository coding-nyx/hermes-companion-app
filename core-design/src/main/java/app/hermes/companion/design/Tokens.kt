package app.hermes.companion.design

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.hermes.companion.model.InterfaceStyle

/** All visual choices cross the theme boundary as semantic tokens, never a style name. */
@Immutable
data class CompanionPalette(
    val background: Color, val surface: Color, val surfaceElevated: Color, val surfaceMuted: Color,
    val textPrimary: Color, val textSecondary: Color, val textTertiary: Color,
    val accent: Color, val accentContainer: Color, val onAccent: Color,
    val success: Color, val successContainer: Color, val warning: Color, val warningContainer: Color,
    val danger: Color, val dangerContainer: Color, val border: Color, val borderStrong: Color,
    val focus: Color, val scrim: Color, val ripple: Color,
    val signatureAccent: Color, val signatureContainer: Color,
)

enum class LoadingIndicator { STANDARD, SIGNAL }
enum class BrandSignature { NONE, SIGNAL }
enum class CornerFamily { ROUNDED, CUT }

@Immutable
data class CompanionShapeTokens(
    val family: CornerFamily,
    val extraSmall: Dp, val small: Dp, val medium: Dp, val large: Dp, val extraLarge: Dp, val pill: Dp,
) {
    fun shape(radius: Dp): CornerBasedShape = when (family) {
        CornerFamily.ROUNDED -> RoundedCornerShape(radius)
        CornerFamily.CUT -> CutCornerShape(radius)
    }
    val materialShapes: Shapes get() = Shapes(shape(extraSmall), shape(small), shape(medium), shape(large), shape(extraLarge))
}

@Immutable
data class CompanionTokens(
    val dark: Boolean,
    val colors: CompanionPalette,
    val shapes: CompanionShapeTokens,
    val elevatedShadow: Dp,
    val loadingIndicator: LoadingIndicator,
    val brandSignature: BrandSignature,
    val decorativeMotion: Boolean,
    val typography: CompanionTypographyTokens = CompanionTypographyTokens(),
)

/** The only style-name dispatch is the theme factory. Components consume the result. */
fun companionTokens(dark: Boolean, interfaceStyle: InterfaceStyle = InterfaceStyle.DEFAULT): CompanionTokens {
    val c = if (dark) defaultDark else defaultLight
    return when (interfaceStyle) {
        InterfaceStyle.DEFAULT -> CompanionTokens(dark, c,
            CompanionShapeTokens(CornerFamily.ROUNDED, 8.dp, 8.dp, 12.dp, 16.dp, 20.dp, 999.dp),
            if (dark) 0.dp else 2.dp, LoadingIndicator.STANDARD, BrandSignature.NONE, false)
        InterfaceStyle.CLASSIC -> CompanionTokens(dark, if (dark) classicDark else classicLight,
            CompanionShapeTokens(CornerFamily.CUT, 4.dp, 6.dp, 10.dp, 14.dp, 18.dp, 18.dp),
            0.dp, LoadingIndicator.SIGNAL, BrandSignature.SIGNAL, true)
    }
}

private fun color(hex: Long) = Color(hex or 0xFF000000)
private val defaultLight = CompanionPalette(
    color(0xF6F7F9), color(0xFFFFFF), color(0xFFFFFF), color(0xECEEF2),
    color(0x1A1C1E), color(0x4A515A), color(0x5C656F),
    color(0x00677D), color(0xE3EFF2), color(0xFFFFFF),
    color(0x157A43), color(0xE3F6EB), color(0x8A5300), color(0xFFF3D6),
    color(0xB42318), color(0xFDECEA), color(0xD8DCE3), color(0x757B85),
    color(0x00677D), color(0x1A1C1E).copy(alpha = .48f), color(0x00677D).copy(alpha = .12f),
    color(0x00677D), color(0xE3EFF2),
)
private val defaultDark = CompanionPalette(
    color(0x121417), color(0x1C1F24), color(0x262A31), color(0x22262C),
    color(0xF3F5F7), color(0xB4BBC4), color(0x8D95A0),
    color(0x77B7C5), color(0x122F36), color(0x072228),
    color(0x5CC88A), color(0x143325), color(0xF0B54A), color(0x3A2A0A),
    color(0xFF8A80), color(0x3A1716), color(0x3A4049), color(0x8A919B),
    color(0x77B7C5), Color.Black.copy(alpha = .60f), color(0x77B7C5).copy(alpha = .16f),
    color(0x77B7C5), color(0x122F36),
)
private val classicLight = defaultLight.copy(
    background = color(0xF3F7FF), surface = color(0xFFFFFF), surfaceElevated = color(0xFFFFFF), surfaceMuted = color(0xE5EEFA),
    textPrimary = color(0x14253D), textSecondary = color(0x4B5F7C), textTertiary = color(0x556780),
    accent = color(0x00677D), accentContainer = color(0xDDF4FA), onAccent = color(0xF3F7FF),
    border = color(0xCCD4E4), borderStrong = color(0x71839F), focus = color(0x00677D),
    signatureAccent = color(0x6744B8), signatureContainer = color(0xEEE8FF),
)
private val classicDark = defaultDark.copy(
    background = color(0x080D17), surface = color(0x101A2A), surfaceElevated = color(0x101A2A), surfaceMuted = color(0x17243A),
    textPrimary = color(0xEDF6FF), textSecondary = color(0xA9B8CE), textTertiary = color(0x91A2BC),
    accent = color(0x5BE7FF), accentContainer = color(0x0C2C3B), onAccent = color(0x080D17),
    border = color(0x2A3A54), borderStrong = color(0x657D9F), focus = color(0x5BE7FF),
    ripple = color(0x5BE7FF).copy(alpha = .16f),
    signatureAccent = color(0xB9A0FF), signatureContainer = color(0x29233E),
)

val LocalCompanionTokens = staticCompositionLocalOf { companionTokens(false) }

/** Source-compatible aliases. Palette access is composition-scoped, including pinned modes. */
object CompanionColor {
    private val palette @Composable @ReadOnlyComposable get() = LocalCompanionTokens.current.colors
    val Void @Composable @ReadOnlyComposable get() = palette.background
    val VoidElevated @Composable @ReadOnlyComposable get() = palette.surface
    val VoidSurface @Composable @ReadOnlyComposable get() = palette.surfaceMuted
    val SurfaceElevated @Composable @ReadOnlyComposable get() = palette.surfaceElevated
    val CardBorder @Composable @ReadOnlyComposable get() = palette.border
    val BubbleUser @Composable @ReadOnlyComposable get() = palette.accentContainer
    val BubbleAssistant @Composable @ReadOnlyComposable get() = palette.surface
    val Line @Composable @ReadOnlyComposable get() = palette.border
    val LineStrong @Composable @ReadOnlyComposable get() = palette.borderStrong
    val Text @Composable @ReadOnlyComposable get() = palette.textPrimary
    val TextDim @Composable @ReadOnlyComposable get() = palette.textSecondary
    val TextMute @Composable @ReadOnlyComposable get() = palette.textTertiary
    val Signal @Composable @ReadOnlyComposable get() = palette.accent
    // Violet is available only through the explicit brand-signature tokens.
    val Accent @Composable @ReadOnlyComposable get() = palette.accent
    val AccentDim @Composable @ReadOnlyComposable get() = palette.accentContainer
    val SignalDim @Composable @ReadOnlyComposable get() = palette.accentContainer
    val OnAccent @Composable @ReadOnlyComposable get() = palette.onAccent
    val SignalSubtle @Composable @ReadOnlyComposable get() = palette.ripple
    val SignalGlow @Composable @ReadOnlyComposable get() = palette.accent.copy(alpha = .2f)
    val Success @Composable @ReadOnlyComposable get() = palette.success
    val Warn @Composable @ReadOnlyComposable get() = palette.warning
    val Danger @Composable @ReadOnlyComposable get() = palette.danger
}

object CompanionSpace {
    val Hairline: Dp = 1.dp
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 12.dp
    val Lg = 16.dp
    val Tight = 20.dp
    val Xl = 24.dp
    val Xxl = 32.dp
    val Xxxl = 40.dp
    val Touch = 48.dp
    val Page = 16.dp
    fun pageInset(width: Dp): Dp = if (width >= 600.dp) 24.dp else Page
    val RadiusChrome = 8.dp
    val RadiusChip = 6.dp
    val RadiusSmall = 8.dp
    val RadiusCard = 12.dp
    val RadiusBubble = 16.dp
    val RadiusPill = 24.dp
}

object CompanionMotion {
    const val SnapMs = 150
    const val StandardMs = 200
    const val EmphasizedMs = 300
    const val CrossfadeMs = StandardMs
    const val BlinkMs = 420
    const val ScanMs = 1400
    val StandardEasing = CubicBezierEasing(.2f, 0f, 0f, 1f)
    val EmphasizedEasing = CubicBezierEasing(.05f, .7f, .1f, 1f)
}
