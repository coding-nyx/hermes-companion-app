package app.hermes.companion.settings

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermes.companion.data.local.AppearancePreferencesStore
import app.hermes.companion.design.*
import app.hermes.companion.model.AppearanceMode
import app.hermes.companion.model.AppearancePreferences
import app.hermes.companion.model.InterfaceStyle
import kotlinx.coroutines.launch

/** One install-scoped store drives the root theme and every Appearance entry point. */
val LocalAppearancePreferences = staticCompositionLocalOf { AppearancePreferences() }
internal val LocalAppearanceStore = staticCompositionLocalOf<AppearancePreferencesStore?> { null }

@Composable
internal fun CompanionAppTheme(
    store: AppearancePreferencesStore? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val preferencesStore = store ?: remember(context.applicationContext) {
        AppearancePreferencesStore(context.applicationContext)
    }
    val preferences by preferencesStore.preferences.collectAsStateWithLifecycle(AppearancePreferences())
    CompositionLocalProvider(
        LocalAppearancePreferences provides preferences,
        LocalAppearanceStore provides preferencesStore,
    ) {
        CompanionTheme(mode = preferences.mode, interfaceStyle = preferences.interfaceStyle, content = content)
    }
}

@Composable
internal fun AppearanceDestination(onDismiss: () -> Unit) {
    val store = checkNotNull(LocalAppearanceStore.current)
    val preferences = LocalAppearancePreferences.current
    val scope = rememberCoroutineScope()
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        if (dialogWindow != null) CompanionSystemBars(dialogWindow)
        Surface(Modifier.fillMaxSize(), color = CompanionColor.Void) {
            AppearanceScreen(
                preferences = preferences,
                onMode = { scope.launch { store.setMode(it) } },
                onStyle = { scope.launch { store.setInterfaceStyle(it) } },
                onUnlockClassic = { scope.launch { store.unlockClassic() } },
                onClose = onDismiss,
                modifier = Modifier.safeDrawingPadding(),
            )
        }
    }
}

/** Theme pins also control system bar contrast, independently of the device's mode. */
@Composable
internal fun CompanionSystemBars(window: android.view.Window) {
    val dark = LocalCompanionTokens.current.dark
    SideEffect {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
    }
}

/** Stateless so previews and interaction tests exercise the same surface as the app. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AppearanceScreen(
    preferences: AppearancePreferences,
    onMode: (AppearanceMode) -> Unit,
    onStyle: (InterfaceStyle) -> Unit,
    onUnlockClassic: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val inset = if (LocalConfiguration.current.screenWidthDp >= 600) 24.dp else 16.dp
    val reveal = Modifier.combinedClickable(onClick = {}, onLongClick = onUnlockClassic)
    Column(modifier.fillMaxSize().background(CompanionColor.Void).testTag("appearance.screen")) {
        PageToolbar(
            title = "Appearance", subtitle = "",
            titleModifier = reveal.testTag("appearance.heading").semantics {
                heading()
                customActions = listOf(CustomAccessibilityAction("Show classic interface style") {
                    onUnlockClassic(); true
                })
            },
            leading = {
                IconButton(onClick = onClose, modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics { contentDescription = "Back" }) { ControlIcon(ControlGlyph.BACK) }
            },
        )
        Column(Modifier.fillMaxWidth().weight(1f).testTag("appearance.scroll").verticalScroll(rememberScrollState())
            .padding(horizontal = inset).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Text("Choose how Companion looks. System follows your device appearance.", style = CompanionType.Body)
            Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                AppearanceMode.entries.forEach { mode ->
                    val label = when (mode) {
                        AppearanceMode.SYSTEM -> "System"
                        AppearanceMode.LIGHT -> "Light"
                        AppearanceMode.DARK -> "Dark"
                    }
                    AppearanceChoice(label, mode == preferences.mode, "appearance.mode.${mode.wireValue}",
                        if (mode == AppearanceMode.SYSTEM) "Appearance, System" else label) { onMode(mode) }
                }
            }
            Column(Modifier.fillMaxWidth().border(1.dp, CompanionColor.LineStrong, MaterialTheme.shapes.large)
                .background(CompanionColor.VoidElevated, MaterialTheme.shapes.large)
                .then(reveal).padding(16.dp).testTag("appearance.preview"),
                verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Preview", style = CompanionType.TitleSmall)
                Text("Your conversations, in your preferred light.", style = CompanionType.Body)
                Text("Accent", style = CompanionType.Label, color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.background(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.shapes.small)
                        .padding(horizontal = 12.dp, vertical = 8.dp))
                Button(onClick = {}, shape = MaterialTheme.shapes.small, modifier = Modifier.heightIn(min = 48.dp).testTag("appearance.preview.button")) {
                    Text("Sample button")
                }
            }
            if (preferences.classicUnlocked) {
                Column(Modifier.fillMaxWidth().selectableGroup().testTag("appearance.styles"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Interface style", style = CompanionType.TitleSmall, modifier = Modifier.padding(bottom = 4.dp))
                    InterfaceStyle.entries.forEach { style ->
                        val label = style.wireValue.replaceFirstChar { it.titlecase() }
                        AppearanceChoice(label, style == preferences.interfaceStyle,
                            "appearance.style.${style.wireValue}", label) { onStyle(style) }
                    }
                }
            }
            TextButton(onClick = {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS))
            }) { Text("Text size and display settings") }
        }
    }
}

@Composable
private fun AppearanceChoice(label: String, selected: Boolean, tag: String, description: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(MaterialTheme.shapes.medium)
        .border(1.dp, if (selected) CompanionColor.Signal else CompanionColor.LineStrong, MaterialTheme.shapes.medium)
        .background(if (selected) CompanionColor.SignalDim else CompanionColor.VoidElevated, MaterialTheme.shapes.medium)
        .selectable(selected, role = Role.RadioButton, onClick = onClick)
        .semantics(mergeDescendants = true) { contentDescription = description }
        .testTag(tag).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        RadioButton(selected = selected, onClick = null)
        Text(label, style = CompanionType.Body, modifier = Modifier.weight(1f))
    }
}
