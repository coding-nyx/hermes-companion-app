package app.hermes.companion.design

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.contentColorFor
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp

/**
 * The one bottom sheet every Companion and Hands surface uses. Material's sheet grows to the very top of an edge-to-edge window,
 * so a tall sheet (large text, long lists) put its title and close button under the status bar and the camera cutout. This
 * keeps the sheet's content at most as tall as the window minus the top inset; the content scrolls inside that. Material's sheet also
 * ignores the keyboard, so a sheet with a field slid under it; the content is lifted by the keyboard here (once: nested
 * imePadding calls see the inset already consumed).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompanionSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    sheetState: SheetState = rememberModalBottomSheetState(),
    shape: Shape = BottomSheetDefaults.ExpandedShape,
    containerColor: Color = BottomSheetDefaults.ContainerColor,
    contentColor: Color = contentColorFor(containerColor),
    tonalElevation: Dp = BottomSheetDefaults.Elevation,
    scrimColor: Color = BottomSheetDefaults.ScrimColor,
    dragHandle: (@Composable () -> Unit)? = { BottomSheetDefaults.DragHandle() },
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onDismissRequest, modifier = modifier, sheetState = sheetState, shape = shape,
        containerColor = containerColor, contentColor = contentColor, tonalElevation = tonalElevation,
        scrimColor = scrimColor, dragHandle = dragHandle,
    ) {
        val top = WindowInsets.statusBars.union(WindowInsets.displayCutout).getTop(LocalDensity.current)
        androidx.compose.foundation.layout.Column(Modifier.imePadding().belowTopInset(top)) { content() }
    }
}

/** Measures the content with a maximum height that leaves [topInset] px free above the sheet. */
private fun Modifier.belowTopInset(topInset: Int): Modifier = layout { measurable, constraints ->
    val max = (constraints.maxHeight - topInset).coerceAtLeast(constraints.minHeight)
    val placeable = measurable.measure(constraints.copy(maxHeight = max))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}
