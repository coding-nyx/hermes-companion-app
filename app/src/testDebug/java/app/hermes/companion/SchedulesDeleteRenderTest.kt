package app.hermes.companion

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import app.hermes.companion.design.CompanionTheme
import app.hermes.companion.model.CronJob
import app.hermes.companion.reminders.RemindersScreen
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Captures only: writes build/reports/sched/<name>.png so the delete flow can be looked at. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31], application = android.app.Application::class, qualifiers = "w360dp-h780dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SchedulesDeleteRenderTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private var failure by mutableStateOf<CronDeleteFailure?>(null)
    private val jobs = listOf(
        CronJob("daily", "Daily project summary and outstanding work", prompt = "Summarise my inbox and list what is outstanding for the release.",
            scheduleDisplay = "Every weekday at 09:00", nextRunAt = "Tomorrow, 09:00", profile = "ash", lastRunAt = "Today, 09:00", lastStatus = "ok"),
        CronJob("weekly", "Weekly dependency review", scheduleDisplay = "Every Friday at 18:00", enabled = false, profile = "coder"))

    private fun mount(fontScale: Float) {
        org.robolectric.RuntimeEnvironment.setFontScale(fontScale)
        rule.activity.actionBar?.hide()
        rule.setContent { CompanionTheme {
            CompositionLocalProvider(LocalDensity provides Density(2f, fontScale)) {
                Box(Modifier.fillMaxSize()) { RemindersScreen(jobs, false, {}, {}, { _, _ -> }, onDeleteJob = {}, deleteFailure = failure) }
            }
        } }
        rule.mainClock.advanceTimeBy(500)
    }

    @After fun restoreFontScale() { org.robolectric.RuntimeEnvironment.setFontScale(1f) }

    private fun capture(name: String) {
        rule.mainClock.advanceTimeBy(600)
        rule.waitForIdle()
        val decor = rule.activity.window.decorView
        val bitmap = Bitmap.createBitmap(decor.width, decor.height, Bitmap.Config.ARGB_8888)
        rule.runOnIdle {
            val canvas = Canvas(bitmap)
            val windows = android.view.inspector.WindowInspector.getGlobalWindowViews().filter { it.isShown && it.width > 0 && it.height > 0 }
            if (windows.isEmpty()) decor.draw(canvas) else windows.forEach { it.draw(canvas) }
        }
        val file = File("build/reports/sched/$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun flow(font: Float, theme: String) {
        val s = "$theme-${font}x"
        mount(font)
        capture("list-$s")
        rule.onNodeWithTag("reminders.job.daily").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.delete").performScrollTo()
        capture("detail-$s")
        rule.onNodeWithTag("reminders.delete").performClick()
        capture("dialog-$s")
        rule.onNodeWithTag("reminders.delete.cancel").performClick()
        rule.waitForIdle()
        rule.runOnIdle { failure = CronDeleteFailure("daily", CRON_DELETE_FAILED) }
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.delete").performScrollTo()
        capture("failed-$s")
        rule.runOnIdle { failure = CronDeleteFailure("daily", CRON_DELETE_UNSUPPORTED) }
        rule.waitForIdle()
        rule.onNodeWithTag("reminders.delete").performScrollTo()
        capture("unsupported-$s")
    }

    @Test fun light() = flow(1f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun dark() = flow(1f, "dark")
    @Test fun lightLarge() = flow(1.5f, "light")
    @Config(qualifiers = "w360dp-h780dp-night-xhdpi") @Test fun darkLarge() = flow(1.5f, "dark")
}
