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
    val ink: Color = textPrimary, val onInk: Color = background,
    val onDanger: Color = onAccent, val action: Color = ink, val onAction: Color = onInk,
    /** Bot identity tints, indexed by [identityIndex]. Used only inside avatars. */
    val identity: List<IdentityTint> = identityLight,
)

/** A muted avatar tint: [content] on [container] is at least 4.5:1. */
@Immutable
data class IdentityTint(val container: Color, val content: Color)

/** Number of identity tints; groups and rooms always use the last one (stone). */
const val IdentityTintCount = 8
const val IdentityGroupTint = IdentityTintCount - 1

/**
 * Stable tint index for a bot or client id (FNV-1a 32-bit). Hash the id, never the display
 * name, so a rename keeps its colour across devices. Bots use tints 0–6; [IdentityGroupTint]
 * (stone) is reserved for groups and rooms so a bot never reads as a group.
 */
fun identityIndex(id: String): Int {
    var h = 0x811C9DC5.toInt()
    for (b in id.encodeToByteArray()) h = (h xor (b.toInt() and 0xFF)) * 0x01000193
    return Math.floorMod(h, IdentityGroupTint)
}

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
            CompanionShapeTokens(CornerFamily.ROUNDED, 6.dp, 8.dp, 10.dp, 14.dp, 14.dp, 999.dp),
            0.dp, LoadingIndicator.STANDARD, BrandSignature.NONE, false)
        InterfaceStyle.CLASSIC -> CompanionTokens(dark, if (dark) classicDark else classicLight,
            CompanionShapeTokens(CornerFamily.CUT, 4.dp, 6.dp, 10.dp, 14.dp, 18.dp, 18.dp),
            0.dp, LoadingIndicator.SIGNAL, BrandSignature.SIGNAL, true)
    }
}

private fun color(hex: Long) = Color(hex or 0xFF000000)
private fun tint(container: Long, content: Long) = IdentityTint(color(container), color(content))
// Sage, Slate, Plum, Ochre, Lagoon, Rosewood, Iris, Stone. None is orange, so none competes with the accent.
private val identityLight = listOf(
    tint(0xE3EBDF, 0x4A6741), tint(0xE1E7EF, 0x3F5675), tint(0xECE1EA, 0x6B4562), tint(0xF1E8D2, 0x7A5D1E),
    tint(0xDDEAE8, 0x36625D), tint(0xEEDFDC, 0x7D4740), tint(0xE6E3F0, 0x4F4878), tint(0xE9E6E1, 0x57534E),
)
private val identityDark = listOf(
    tint(0x2C3B27, 0xA9C49F), tint(0x27344A, 0xA3B6D1), tint(0x3D2938, 0xCDA6C3), tint(0x3F331B, 0xD9C08A),
    tint(0x213B37, 0x99C6C0), tint(0x412825, 0xDDAAA4), tint(0x302B48, 0xB5ADDC), tint(0x33302D, 0xC9C3BC),
)
private val defaultLight = CompanionPalette(
    color(0xFAFAF9), color(0xFFFFFF), color(0xFFFFFF), color(0xF2F2F0),
    color(0x161514), color(0x57534E), color(0x6F6A65),
    color(0xB04A0B), color(0xFBEEE4), color(0xFFFFFF),
    color(0x161514), color(0xF2F2F0), color(0x8F5B00), color(0xFFF3D6),
    color(0xB42318), color(0xFDECEA), color(0xE5E3E0), color(0x6F6A65),
    color(0x161514), color(0x161514).copy(alpha = .48f), color(0x161514).copy(alpha = .12f),
    color(0xB04A0B), color(0xFBEEE4), onInk = color(0xFFFFFF), onDanger = color(0xFFFFFF),
    identity = identityLight,
)
private val defaultDark = CompanionPalette(
    color(0x111110), color(0x1A1918), color(0x1A1918), color(0x232220),
    color(0xEDEDEB), color(0xABA6A1), color(0x8F8984),
    color(0xF59A52), color(0x3A2516), color(0x111110),
    color(0xEDEDEB), color(0x232220), color(0xE5B454), color(0x3A2A0A),
    color(0xF97066), color(0x3A1716), color(0x2E2C2A), color(0x8F8984),
    color(0xEDEDEB), Color.Black.copy(alpha = .60f), color(0xEDEDEB).copy(alpha = .16f),
    color(0xF59A52), color(0x3A2516), onInk = color(0x111110), onDanger = color(0x1F0A07),
    identity = identityDark,
)
private val classicLight = defaultLight.copy(
    success = color(0x157A43), successContainer = color(0xE3F6EB), warning = color(0x8A5300),
    scrim = color(0x1A1C1E).copy(alpha = .48f), ripple = color(0x00677D).copy(alpha = .12f),
    ink = color(0x14253D), onInk = color(0xF3F7FF), action = color(0x00677D), onAction = color(0xF3F7FF),
    background = color(0xF3F7FF), surface = color(0xFFFFFF), surfaceElevated = color(0xFFFFFF), surfaceMuted = color(0xE5EEFA),
    textPrimary = color(0x14253D), textSecondary = color(0x4B5F7C), textTertiary = color(0x556780),
    accent = color(0x00677D), accentContainer = color(0xDDF4FA), onAccent = color(0xF3F7FF),
    border = color(0xCCD4E4), borderStrong = color(0x71839F), focus = color(0x00677D),
    signatureAccent = color(0x6744B8), signatureContainer = color(0xEEE8FF),
)
private val classicDark = defaultDark.copy(
    success = color(0x5CC88A), successContainer = color(0x143325), warning = color(0xF0B54A),
    danger = color(0xFF8A80), ink = color(0xEDF6FF), onInk = color(0x080D17), onDanger = color(0x080D17), action = color(0x5BE7FF), onAction = color(0x080D17),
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
    // User turns are quiet fills; the accent stays rare.
    val BubbleUser @Composable @ReadOnlyComposable get() = palette.surfaceMuted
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
    val Ink @Composable @ReadOnlyComposable get() = palette.ink
    val Action @Composable @ReadOnlyComposable get() = palette.action
    val OnAction @Composable @ReadOnlyComposable get() = palette.onAction
    val OnInk @Composable @ReadOnlyComposable get() = palette.onInk
    val OnDanger @Composable @ReadOnlyComposable get() = palette.onDanger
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
    val Page = 20.dp
    fun pageInset(width: Dp): Dp = if (width >= 600.dp) 24.dp else Page
    val RadiusChrome = 8.dp
    val RadiusChip = 6.dp
    val RadiusSmall = 8.dp
    val RadiusCard = 10.dp
    val RadiusBubble = 10.dp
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
