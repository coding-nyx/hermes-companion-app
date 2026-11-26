package app.hermes.companion.design

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val symbolFont = FontFamily(Font(R.font.material_symbols_outlined, FontWeight.Light))
private val symbolNames = listOf(
    "chat_bubble", "smartphone", "more_horiz", "graphic_eq", "mic", "mic_off",
    "volume_up", "volume_off", "call_end", "groups", "done_all", "schedule", "help",
    "error", "verified_user", "arrow_upward", "arrow_back", "settings", "close",
    "chevron_right", "check", "add", "reply", "refresh", "search", "attach_file", "send",
    "description", "power_settings_new", "shield", "computer", "notifications", "tune",
    "palette", "check_circle", "warning", "mic_filled", "error_filled", "check_circle_filled",
    "brightness_auto", "light_mode", "dark_mode", "edit", "open_in_new", "pan_tool",
    "turn_right", "stop", "lightbulb", "content_copy", "terminal", "code", "format_list_bulleted", "open_in_full", "lock",
    "smart_toy", "folder", "expand_more", "hub", "difference", "sms", "contacts", "call_log",
    "bar_chart", "do_not_disturb_on",
)

/** Official Material Symbols Outlined, optical size 24, weight 300, bundled Apache-2.0.
 * Parent controls own their accessible names; glyphs are never announced as private-use text.
 */
@Composable
fun MaterialSymbol(name: String, color: Color = CompanionColor.TextDim, modifier: Modifier = Modifier,
    filled: Boolean = false, size: Dp = 24.dp) {
    val variant = if (filled && "${name}_filled" in symbolNames) "${name}_filled" else name
    val index = symbolNames.indexOf(variant).let { if (it >= 0) it else symbolNames.indexOf("help") }
    val iconSp = (size.value / androidx.compose.ui.platform.LocalDensity.current.fontScale).sp
    Box(modifier.size(size).clearAndSetSemantics { }, contentAlignment = Alignment.Center) {
        Text((0xE000 + index).toChar().toString(), color = color,
            style = TextStyle(fontFamily = symbolFont, fontWeight = FontWeight.Light,
                fontSize = iconSp, lineHeight = iconSp), maxLines = 1)
    }
}

@Composable
fun StudioSymbol(name: String, color: Color = CompanionColor.TextDim, modifier: Modifier = Modifier,
    filled: Boolean = false, size: Dp = 24.dp) = MaterialSymbol(name, color, modifier, filled, size)
