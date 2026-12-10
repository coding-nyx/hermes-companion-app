package app.hermes.companion.settings

import androidx.compose.ui.graphics.toArgb
import androidx.compose.foundation.clickable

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
    // Paint the bars with the page colour: some devices (One UI) never draw a full-screen dialog
    // under them, so a transparent bar shows the dialog's grey dim layer instead.
    val background = CompanionColor.Void.toArgb()
    SideEffect {
        window.setDimAmount(0f)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        @Suppress("DEPRECATION")
        window.statusBarColor = background
        @Suppress("DEPRECATION")
        window.navigationBarColor = background
    }
}

/** Stateless so previews and interaction tests exercise the same surface as the app. */
@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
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
    val inset = if (LocalConfiguration.current.screenWidthDp >= 600) 24.dp else CompanionSpace.Page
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
            .padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            Text("Choose how Hermes Deck looks. System follows your device appearance.", style = CompanionType.Body,
                color = CompanionColor.TextDim, modifier = Modifier.padding(horizontal = inset))
            Column(Modifier.fillMaxWidth().selectableGroup()) {
                Hairline()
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
            Column(Modifier.padding(horizontal = inset), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                Text("Preview", style = CompanionType.TitleSmall)
                Column(Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
                    .border(1.dp, CompanionColor.CardBorder, MaterialTheme.shapes.large)
                    .background(CompanionColor.VoidElevated).then(reveal).testTag("appearance.preview")) {
                    Text("Your deck, in your preferred light.", style = CompanionType.Body,
                        color = CompanionColor.TextDim, modifier = Modifier.padding(14.dp))
                    Hairline()
                    // A small chat in the shipped style: your turn as a right-aligned bubble, the bot's as plain text.
                    Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(CompanionSpace.Sm)) {
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                            val bubbleShape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp, 10.dp, 4.dp, 10.dp)
                            Text("Check the Hermes Deck layout.", style = CompanionType.Transcript,
                                modifier = Modifier.widthIn(max = 240.dp)
                                    .background(CompanionColor.BubbleUser, bubbleShape)
                                    .border(CompanionSpace.Hairline, CompanionColor.CardBorder, bubbleShape)
                                    .padding(horizontal = 14.dp, vertical = 10.dp))
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            app.hermes.companion.design.IdentityAvatar("coder", "coder", size = 20.dp)
                            Text("coder", style = CompanionType.Label, color = CompanionColor.TextDim)
                        }
                        Text("Ready to review.", style = CompanionType.Transcript)
                    }
                    Hairline()
                    FlowRow(Modifier.padding(14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Accent", style = CompanionType.Label, color = CompanionColor.Signal,
                            modifier = Modifier.background(CompanionColor.SignalDim,
                                androidx.compose.foundation.shape.RoundedCornerShape(50)).padding(horizontal = 12.dp, vertical = 8.dp))
                        ActionButton("Sample button", {}, kind = ActionKind.PRIMARY,
                            modifier = Modifier.testTag("appearance.preview.button"))
                    }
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
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_DISPLAY_SETTINGS))
            }.padding(horizontal = inset, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Text size and display settings", style = CompanionType.Secondary, modifier = Modifier.weight(1f))
                MaterialSymbol("open_in_new")
            }
        }
    }
}

@Composable
private fun AppearanceChoice(label: String, selected: Boolean, tag: String, description: String, onClick: () -> Unit) {
    Column {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp)
            .selectable(selected, role = Role.RadioButton, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = description }
            .testTag(tag).padding(horizontal = CompanionSpace.Page, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            MaterialSymbol(when (label) {
                "System" -> "brightness_auto"
                "Light" -> "light_mode"
                "Dark" -> "dark_mode"
                else -> "palette"
            })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(label, style = CompanionType.RowTitle)
                if (label == "System") Text("Follows your device appearance", style = CompanionType.Secondary,
                    color = CompanionColor.TextDim)
            }
            RadioButton(selected = selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = CompanionColor.Signal, unselectedColor = CompanionColor.TextMute))
        }
        Hairline()
    }
}
