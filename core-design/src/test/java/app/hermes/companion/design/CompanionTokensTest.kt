package app.hermes.companion.design

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.dp
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.InterfaceStyle
import org.junit.Assert.*
import org.junit.Test

class CompanionTokensTest {
    private fun paletteHex(p: CompanionPalette) = listOf(
        p.background, p.surface, p.surfaceElevated, p.surfaceMuted, p.textPrimary,
        p.textSecondary, p.textTertiary, p.accent, p.accentContainer, p.onAccent,
        p.success, p.successContainer, p.warning, p.warningContainer, p.danger,
        p.dangerContainer, p.border, p.borderStrong, p.focus,
    ).map { "%06X".format(it.toArgb() and 0xFFFFFF) }

    @Test fun defaultLightMatchesBindingTable() {
        assertEquals("F6F7F9 FFFFFF FFFFFF ECEEF2 1A1C1E 4A515A 5C656F 00677D E3EFF2 FFFFFF 157A43 E3F6EB 8A5300 FFF3D6 B42318 FDECEA D8DCE3 757B85 00677D".split(' '), paletteHex(companionTokens(false).colors))
        assertEquals(.48f, companionTokens(false).colors.scrim.alpha, .002f)
        assertEquals(.12f, companionTokens(false).colors.ripple.alpha, .002f)
    }

    @Test fun defaultDarkMatchesBindingTable() {
        assertEquals("121417 1C1F24 262A31 22262C F3F5F7 B4BBC4 8D95A0 77B7C5 122F36 072228 5CC88A 143325 F0B54A 3A2A0A FF8A80 3A1716 3A4049 8A919B 77B7C5".split(' '), paletteHex(companionTokens(true).colors))
        assertEquals(.6f, companionTokens(true).colors.scrim.alpha, .002f)
        assertEquals(.16f, companionTokens(true).colors.ripple.alpha, .002f)
    }

    @Test fun classicPreservesSignalDeckAndDecorativeContrastDebt() {
        assertEquals("F3F7FF FFFFFF FFFFFF E5EEFA 14253D 4B5F7C 556780 00677D DDF4FA F3F7FF 157A43 E3F6EB 8A5300 FFF3D6 B42318 FDECEA CCD4E4 71839F 00677D".split(' '), paletteHex(companionTokens(false, InterfaceStyle.CLASSIC).colors))
        assertEquals("080D17 101A2A 101A2A 17243A EDF6FF A9B8CE 91A2BC 5BE7FF 0C2C3B 080D17 5CC88A 143325 F0B54A 3A2A0A FF8A80 3A1716 2A3A54 657D9F 5BE7FF".split(' '), paletteHex(companionTokens(true, InterfaceStyle.CLASSIC).colors))
        assertEquals(Color(0xFFB9A0FF), companionTokens(true, InterfaceStyle.CLASSIC).colors.signatureAccent)
    }

    @Test fun successIsGreenAndDistinctFromAccentInEveryPalette() {
        for (dark in listOf(false, true)) for (style in InterfaceStyle.entries) {
            val p = companionTokens(dark, style).colors
            assertTrue(p.success.green > p.success.red)
            assertTrue(p.success.green > p.success.blue)
            assertNotEquals(p.success, p.accent)
            assertNotEquals(p.warning, p.accent)
            assertNotEquals(p.danger, p.accent)
        }
    }

    @Test fun defaultShapesAndElevationAreSemantic() {
        val tokens = companionTokens(false)
        val shapes = tokens.shapes.materialShapes
        assertTrue(listOf(shapes.extraSmall, shapes.small, shapes.medium, shapes.large, shapes.extraLarge).all { it is RoundedCornerShape })
        assertEquals(listOf(8.dp, 12.dp, 16.dp, 20.dp, 999.dp), with(tokens.shapes) { listOf(small, medium, large, extraLarge, pill) })
        assertEquals(2.dp, tokens.elevatedShadow)
        assertEquals(0.dp, companionTokens(true).elevatedShadow)
        assertFalse(tokens.decorativeMotion)
        assertEquals(LoadingIndicator.STANDARD, tokens.loadingIndicator)
        assertEquals(BrandSignature.NONE, tokens.brandSignature)
        val classic = companionTokens(false, InterfaceStyle.CLASSIC)
        assertTrue(classic.shapes.materialShapes.medium is CutCornerShape)
        assertEquals(LoadingIndicator.SIGNAL, classic.loadingIndicator)
        assertEquals(BrandSignature.SIGNAL, classic.brandSignature)
    }

    @Test fun appearancePinsWinOverOppositeSystemMode() {
        assertFalse(resolveDarkAppearance(AppearanceMode.LIGHT, true))
        assertTrue(resolveDarkAppearance(AppearanceMode.DARK, false))
        assertTrue(resolveDarkAppearance(AppearanceMode.SYSTEM, true))
        assertFalse(resolveDarkAppearance(AppearanceMode.SYSTEM, false))
    }

    @Test fun typographySpacingAndMotionMatchSpecification() {
        val t = companionTokens(false).typography
        assertEquals(22f, t.title.fontSize.value)
        assertEquals(28f, t.title.lineHeight.value)
        assertEquals(18f, t.titleSmall.fontSize.value)
        assertEquals(36f, t.display.lineHeight.value)
        assertEquals(16f, t.caption.lineHeight.value)
        assertEquals(12f, t.navigationLabel.fontSize.value)
        assertEquals(16.dp, CompanionSpace.pageInset(599.dp))
        assertEquals(24.dp, CompanionSpace.pageInset(600.dp))
        assertEquals(150, CompanionMotion.SnapMs)
        assertEquals(200, CompanionMotion.StandardMs)
        assertEquals(300, CompanionMotion.EmphasizedMs)
    }
}
