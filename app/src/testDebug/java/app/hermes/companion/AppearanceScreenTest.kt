package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Process
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import app.hermes.companion.data.local.AppearancePreferencesStore
import app.hermes.companion.design.*
import app.hermes.companion.model.*
import app.hermes.companion.settings.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w412dp-h1080dp-notnight-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AppearanceScreenTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var storeJob: Job? = null
    private var storeFile: File? = null

    @After fun cleanup() {
        runBlocking { storeJob?.cancelAndJoin() }
        storeFile?.delete()
        CompanionAppearance.setMotionEnabled(rule.activity, false)
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        setAnimatorScale(1f)
    }

    private fun store(): AppearancePreferencesStore {
        val file = File.createTempFile("appearance-ui-", ".preferences_pb").also { it.delete(); storeFile = it }
        val job = SupervisorJob().also { storeJob = it }
        return AppearancePreferencesStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(job + Dispatchers.IO), produceFile = { file },
        ))
    }

    @Test fun modeChangeRecomposesRootWithoutRestartAndUnlockPersists() {
        val store = store()
        var activeStore by mutableStateOf(store)
        var mounted by mutableStateOf(true)
        var mode = AppearanceMode.SYSTEM
        var accent = androidx.compose.ui.graphics.Color.Unspecified
        var compositionIdentity: Any? = null
        rule.setContent { if (mounted) CompanionAppTheme(activeStore) {
            mode = LocalAppearancePreferences.current.mode
            accent = CompanionColor.Signal
            compositionIdentity = remember { Any() }
            val preferences = LocalAppearancePreferences.current
            val scope = rememberCoroutineScope()
            AppearanceScreen(preferences, { scope.launch { store.setMode(it) } },
                { scope.launch { store.setInterfaceStyle(it) } }, { scope.launch { store.unlockClassic() } }, {})
        } }
        rule.onNodeWithTag("appearance.styles").assertDoesNotExist()
        val identity = compositionIdentity
        val activity = rule.activity
        val pid = Process.myPid()
        rule.onNodeWithTag("appearance.mode.dark").performClick()
        rule.waitUntil { mode == AppearanceMode.DARK }
        rule.runOnIdle {
            assertSame(activity, rule.activity)
            assertSame(identity, compositionIdentity)
            assertEquals(pid, Process.myPid())
            assertEquals(companionTokens(true).colors.accent, accent)
        }
        rule.onNodeWithTag("appearance.heading").performTouchInput { longClick() }
        rule.waitUntil { runBlocking { store.preferences.firstValue().classicUnlocked } }
        rule.onNodeWithTag("appearance.style.classic").performScrollTo().performClick()
        rule.waitUntil { accent == companionTokens(true, InterfaceStyle.CLASSIC).colors.accent }
        // Release the disk owner, as a dead process would, then open the same file with a new owner.
        rule.runOnIdle { mounted = false }
        rule.waitForIdle()
        runBlocking { storeJob!!.cancelAndJoin() }
        val newJob = SupervisorJob().also { storeJob = it }
        val restored = AppearancePreferencesStore(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(newJob + Dispatchers.IO), produceFile = { storeFile!! },
        ))
        val values = runBlocking { restored.preferences.firstValue() }
        assertEquals(AppearancePreferences(AppearanceMode.DARK, InterfaceStyle.CLASSIC, true), values)
        rule.runOnIdle { accent = androidx.compose.ui.graphics.Color.Unspecified; activeStore = restored; mounted = true }
        rule.waitForIdle()
        rule.waitUntil(timeoutMillis = 5000) { accent == companionTokens(true, InterfaceStyle.CLASSIC).colors.accent }
        rule.onNodeWithTag("appearance.mode.dark").assertIsSelected()
        rule.onNodeWithTag("appearance.style.classic").performScrollTo().assertIsSelected()
    }

    @Test fun moreOpensTheSharedAppearanceDestinationAndBackClosesIt() {
        val store = store()
        var more by mutableStateOf(true)
        var appearance by mutableStateOf(false)
        rule.setContent { CompanionAppTheme(store) {
            if (more) NavigationMoreSheet(CompanionState(), {}, {}, { more = false }, onAppearance = { appearance = true })
            if (appearance) AppearanceDestination { appearance = false }
        } }
        rule.onNodeWithTag("nav.appearance").performScrollTo().performClick()
        rule.onNodeWithTag("appearance.screen").assertIsDisplayed()
        rule.onNodeWithTag("appearance.mode.dark").performClick()
        rule.waitUntil { runBlocking { store.preferences.firstValue().mode == AppearanceMode.DARK } }
        rule.onNodeWithContentDescription("Back").performClick()
        rule.onNodeWithTag("appearance.screen").assertDoesNotExist()
    }

    @Test fun accessibilityActionUnlocksClassicWithoutGesture() {
        var preferences by mutableStateOf(AppearancePreferences())
        rule.setContent { CompanionTheme {
            AppearanceScreen(preferences, {}, {}, { preferences = preferences.copy(classicUnlocked = true) }, {})
        } }
        rule.onNodeWithTag("appearance.styles").assertDoesNotExist()
        val actions = rule.onNodeWithTag("appearance.heading").fetchSemanticsNode().config[SemanticsActions.CustomActions]
        rule.runOnIdle { assertTrue(actions.single { it.label == "Show classic interface style" }.action()) }
        rule.onNodeWithTag("appearance.style.classic").performScrollTo().assertIsDisplayed()
    }

    @Test fun previewLongPressIsAnUnlockFallback() {
        var unlocked by mutableStateOf(false)
        rule.setContent { CompanionTheme {
            AppearanceScreen(AppearancePreferences(classicUnlocked = unlocked), {}, {}, { unlocked = true }, {})
        } }
        rule.onNodeWithText("Ready to review.").assertExists()
        rule.onNodeWithTag("appearance.preview").performTouchInput { longClick() }
        rule.onNodeWithTag("appearance.style.classic").performScrollTo().assertIsDisplayed()
    }

    @Test @Config(qualifiers = "w412dp-h1080dp-night-xhdpi")
    fun pinnedLightOverridesSystemDark() = assertPin(AppearanceMode.LIGHT, false)

    @Test fun pinnedDarkOverridesSystemLight() = assertPin(AppearanceMode.DARK, true)

    private fun assertPin(mode: AppearanceMode, dark: Boolean) {
        var palette: CompanionPalette? = null
        var alias = androidx.compose.ui.graphics.Color.Unspecified
        rule.setContent { CompanionTheme(mode = mode) {
            palette = LocalCompanionTokens.current.colors
            alias = CompanionColor.Signal
        } }
        rule.runOnIdle {
            assertEquals(companionTokens(dark).colors, palette)
            assertEquals(palette!!.accent, alias)
        }
    }

    @Test fun changingModeUpdatesSystemBarContrastWithoutRecreatingActivity() {
        var mode by mutableStateOf(AppearanceMode.DARK)
        val activity = rule.activity
        rule.setContent { CompanionTheme(mode = mode) { CompanionSystemBars(activity.window) } }
        fun assertBarIcons(light: Boolean) {
            val controller = androidx.core.view.WindowCompat.getInsetsController(activity.window, activity.window.decorView)
            assertEquals(light, controller.isAppearanceLightStatusBars)
            assertEquals(light, controller.isAppearanceLightNavigationBars)
        }
        rule.runOnIdle { assertBarIcons(false); mode = AppearanceMode.LIGHT }
        rule.waitForIdle()
        rule.runOnIdle { assertBarIcons(true); assertSame(activity, rule.activity) }
    }

    @Test fun animatorZeroDisablesDecorativeLoopsInBothStyles() {
        CompanionAppearance.setMotionEnabled(rule.activity, true)
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        setAnimatorScale(1f)
        var style by mutableStateOf(InterfaceStyle.DEFAULT)
        var motion = true
        rule.setContent { CompanionTheme(interfaceStyle = style) { motion = LocalCompanionMotion.current } }
        rule.runOnIdle { assertFalse(motion); style = InterfaceStyle.CLASSIC }
        rule.waitForIdle()
        rule.waitUntil { motion }
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        setAnimatorScale(0f)
        rule.activity.contentResolver.notifyChange(Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), null)
        rule.waitUntil { !motion }
        rule.runOnIdle { style = InterfaceStyle.DEFAULT }
        rule.waitForIdle()
        assertFalse(motion)
    }

    private fun setAnimatorScale(scale: Float) {
        // Settings.Global and ValueAnimator's cached scale are separate in Robolectric.
        android.animation.ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(null, scale)
    }

    private fun render(name: String, mode: AppearanceMode, style: InterfaceStyle = InterfaceStyle.DEFAULT,
        fontScale: Float = 1f, unlocked: Boolean = false) {
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme(mode, style) {
            val density = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale)) {
                AppearanceScreen(AppearancePreferences(mode, style, unlocked), {}, {}, {}, {})
            }
        } }
        rule.onNodeWithContentDescription("Appearance, System").assertHasClickAction().assertHeightIsAtLeast(androidx.compose.ui.unit.Dp(48f))
        rule.onNodeWithTag("appearance.preview.button").performScrollTo().assertIsDisplayed()
        if (!unlocked) rule.onNodeWithText("Classic").assertDoesNotExist()
        rule.onNodeWithTag("appearance.scroll").performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -10000f) }
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle { decor.draw(Canvas(bitmap)) }
        File("build/reports/appearance/$name.png").apply { parentFile.mkdirs() }.outputStream().use {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        try { assertPixelGolden(name, bitmap) } finally { bitmap.recycle() }
    }

    @Test fun defaultLightGolden() = render("appearance-default-light", AppearanceMode.LIGHT)
    @Test fun defaultDarkGolden() = render("appearance-default-dark", AppearanceMode.DARK)
    @Test @Config(qualifiers = "w320dp-h800dp-notnight-xhdpi")
    fun largeTextLightGolden() = render("appearance-large-light", AppearanceMode.LIGHT, fontScale = 1.5f)
    @Test @Config(qualifiers = "w320dp-h800dp-night-xhdpi")
    fun largeTextDarkGolden() = render("appearance-large-dark", AppearanceMode.DARK, fontScale = 1.5f)
    @Test fun classicLightGolden() = render("appearance-classic-light", AppearanceMode.LIGHT, InterfaceStyle.CLASSIC, unlocked = true)
    @Test fun classicDarkGolden() = render("appearance-classic-dark", AppearanceMode.DARK, InterfaceStyle.CLASSIC, unlocked = true)
}

private suspend fun kotlinx.coroutines.flow.Flow<AppearancePreferences>.firstValue() = first()
