package app.hermes.companion.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.InterfaceStyle

fun resolveDarkAppearance(mode: AppearanceMode, systemDark: Boolean): Boolean =
    mode == AppearanceMode.DARK || (mode == AppearanceMode.SYSTEM && systemDark)

private fun companionScheme(tokens: CompanionTokens) = with(tokens.colors) {
    (if (tokens.dark) darkColorScheme() else lightColorScheme()).copy(
        primary = accent, onPrimary = onAccent,
        primaryContainer = accentContainer, onPrimaryContainer = textPrimary,
        secondary = accent, onSecondary = onAccent,
        secondaryContainer = accentContainer, onSecondaryContainer = textPrimary,
        tertiary = accent, onTertiary = onAccent,
        tertiaryContainer = accentContainer, onTertiaryContainer = textPrimary,
        background = background, onBackground = textPrimary,
        surface = surface, onSurface = textPrimary,
        surfaceVariant = surfaceMuted, onSurfaceVariant = textSecondary,
        surfaceContainer = surface, surfaceContainerLowest = background,
        surfaceContainerLow = surface, surfaceContainerHigh = surfaceElevated,
        surfaceContainerHighest = surfaceMuted,
        surfaceBright = surfaceElevated, surfaceDim = background, surfaceTint = accent,
        outline = borderStrong, outlineVariant = border,
        error = danger, onError = if (tokens.dark) background else androidx.compose.ui.graphics.Color.White,
        errorContainer = dangerContainer, onErrorContainer = danger,
        scrim = scrim,
    )
}

private fun companionTypography(roles: CompanionTypographyTokens) = Typography(
    displayLarge = roles.display, displayMedium = roles.display, displaySmall = roles.display,
    headlineLarge = roles.display, headlineMedium = roles.display, headlineSmall = roles.title,
    titleLarge = roles.title, titleMedium = roles.titleSmall, titleSmall = roles.label,
    bodyLarge = roles.body, bodyMedium = roles.body, bodySmall = roles.caption,
    labelLarge = roles.label, labelMedium = roles.caption, labelSmall = roles.caption,
)

/** Legacy local retained for callers while the single token object is the theme source. */
val LocalCompanionColors = staticCompositionLocalOf { CompanionColor }

@Composable
fun CompanionTheme(
    mode: AppearanceMode = AppearanceMode.SYSTEM,
    interfaceStyle: InterfaceStyle = InterfaceStyle.DEFAULT,
    content: @Composable () -> Unit,
) {
    val dark = resolveDarkAppearance(mode, isSystemInDarkTheme())
    val tokens = remember(dark, interfaceStyle) { companionTokens(dark, interfaceStyle) }
    CompositionLocalProvider(
        LocalCompanionTokens provides tokens,
        LocalCompanionColors provides CompanionColor,
        LocalCompanionMotion provides rememberCompanionMotion(tokens.decorativeMotion),
        androidx.compose.material3.LocalContentColor provides tokens.colors.textPrimary,
    ) {
        MaterialTheme(colorScheme = companionScheme(tokens), typography = companionTypography(tokens.typography),
            shapes = tokens.shapes.materialShapes, content = content)
    }
}
