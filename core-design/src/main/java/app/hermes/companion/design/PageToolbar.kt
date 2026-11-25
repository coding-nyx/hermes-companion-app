package app.hermes.companion.design

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A single toolbar owns the title, connection context and actions on every main page. */
@Composable
fun PageToolbar(title: String, subtitle: String, modifier: Modifier = Modifier,
    titleModifier: Modifier = Modifier, onTitleClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null, compactTitle: Boolean = false, titleSuffix: String = "",
    /** Connection context under the title (status and host/agent controls); replaces [subtitle] when set. */
    context: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {}) {
    Column(modifier.fillMaxWidth()) {
    Row(Modifier.fillMaxWidth().heightIn(min = if (context != null) 56.dp else 64.dp)
        .padding(horizontal = CompanionSpace.Page, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        leading?.invoke()
        Column(titleModifier.weight(1f).heightIn(min = 48.dp)
            .then(if (onTitleClick != null) Modifier.clickable(role = Role.Button, onClick = onTitleClick) else Modifier),
            verticalArrangement = Arrangement.Center) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Conversation titles can be long; one line keeps the transcript, not the header, in view.
                Text(title, style = if (compactTitle) CompanionType.BarTitle else CompanionType.Title,
                    maxLines = if (compactTitle) 1 else Int.MAX_VALUE,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false))
                if (titleSuffix.isNotBlank()) Text(titleSuffix, style = CompanionType.Meta)
            }
            if (context == null && subtitle.isNotBlank()) {
                if (leading == null && LocalCompanionTokens.current.brandSignature == BrandSignature.SIGNAL) SignalSignature(label = subtitle, modifier = Modifier.fillMaxWidth().testTag("toolbar.signature"))
                else Text(subtitle, style = CompanionType.Meta, modifier = Modifier.testTag("toolbar.signature"))
            }
        }
        actions()
    }
    // Full width, so status and the host/agent controls never compete with toolbar actions.
    if (context != null) Box(Modifier.fillMaxWidth().padding(horizontal = CompanionSpace.Page).padding(bottom = 4.dp)) { context() }
    }
}
