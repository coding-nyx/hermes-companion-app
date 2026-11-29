package app.hermes.hands

import android.app.Application
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** open_uri, intent.launch and packages.manage never reach protected apps, Hands, Settings or the package installer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class HandsLaunchGuardTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private var resolved: List<String> = emptyList()
    private val shellCalls = mutableListOf<String>()

    private fun tools() = HandsPackageIntentTools(
        ctx, isProtectedPackage = { it == "com.example.vault" || it == ctx.packageName },
        runShell = { shellCalls += it; JSONObject().put("exit_code", 0) },
        resolveTargets = { resolved })

    private fun run(action: String, args: JSONObject): Result<JSONObject?> = runCatching { tools().execute(action, args) {} }
    private fun open(uri: String, extra: JSONObject.() -> Unit = {}) = run("device.open_uri", JSONObject().put("uri", uri).apply(extra))
    private fun launch(args: JSONObject) = run("device.intent.launch", args)

    private fun assertRefused(result: Result<JSONObject?>, what: String) {
        val failure = result.exceptionOrNull()
        assertTrue("$what should be refused, got ${result.getOrNull()}", failure is IllegalStateException)
        assertEquals(what, "protected_package", failure!!.message)
        assertNull("$what must not start anything", shadowOf(ctx as Application).nextStartedActivity)
    }

    @Test fun anExplicitPackageThatIsProtectedOrIsAGuardedSystemAppIsRefused() {
        for (pkg in listOf("com.android.settings", "com.android.settings.intelligence", "com.android.packageinstaller", "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller", "com.android.permissioncontroller", "com.google.android.permissioncontroller", "com.example.vault")) {
            assertRefused(open("https://example.com") { put("package", pkg) }, "open_uri $pkg")
            assertRefused(launch(JSONObject().put("action", "android.intent.action.VIEW").put("data_uri", "https://example.com").put("package", pkg)), "intent.launch $pkg")
            assertRefused(launch(JSONObject().put("package", pkg).put("class_name", "$pkg.Main")), "component $pkg")
        }
        assertRefused(open("https://example.com") { put("package", ctx.packageName) }, "open_uri Hands itself")
        assertRefused(launch(JSONObject().put("package", ctx.packageName).put("class_name", "${ctx.packageName}.MainActivity")), "Hands itself")
    }

    @Test fun anImplicitIntentThatWouldOpenSettingsOrTheInstallerIsRefusedByItsAction() {
        for (action in listOf("android.settings.SETTINGS", "android.settings.WIFI_SETTINGS", "android.settings.APPLICATION_DETAILS_SETTINGS",
            "android.settings.ACCESSIBILITY_SETTINGS", "com.android.settings.something", "android.intent.action.DELETE",
            "android.intent.action.UNINSTALL_PACKAGE", "android.intent.action.INSTALL_PACKAGE", "android.intent.action.MANAGE_APP_PERMISSIONS",
            "android.intent.action.MANAGE_PERMISSIONS", "android.intent.action.REVIEW_PERMISSIONS")) {
            assertRefused(launch(JSONObject().put("action", action)), action)
            assertRefused(launch(JSONObject().put("action", action).put("broadcast", true)), "$action as a broadcast")
        }
    }

    @Test fun installingOrManagingAPackageThroughDataIsRefused() {
        assertRefused(open("package:com.example.app"), "package: link")
        assertRefused(open("content://downloads/x.apk") { put("mime_type", "application/vnd.android.package-archive") }, "apk install")
        assertRefused(launch(JSONObject().put("action", "android.intent.action.VIEW").put("data_uri", "file:///sdcard/x.apk")
            .put("mime_type", "application/vnd.android.package-archive")), "apk install by intent")
    }

    @Test fun linksThatCarryAWholeIntentAreJudgedByTheIntentInside() {
        assertRefused(open("intent://settings#Intent;package=com.android.settings;scheme=x;end"), "intent: link to Settings")
        assertRefused(open("intent:#Intent;action=android.settings.SETTINGS;end"), "intent: link with a Settings action")
        assertRefused(open("android-app://com.android.packageinstaller"), "android-app: link")
        assertRefused(open("intent://broken#Intent;"), "an intent: link that cannot be read")
    }

    @Test fun anImplicitIntentIsRefusedWhenItWouldResolveToAGuardedProtectedOrHandsApp() {
        for (target in listOf("com.android.settings", "com.android.packageinstaller", "com.example.vault", ctx.packageName)) {
            resolved = listOf("com.example.browser", target)
            assertRefused(open("https://example.com/page"), "open_uri resolving to $target")
            assertRefused(launch(JSONObject().put("action", "android.intent.action.SEND").put("mime_type", "text/plain")), "intent.launch resolving to $target")
        }
    }

    @Test fun ordinaryLaunchesStillWork() {
        resolved = listOf("com.example.browser")
        val opened = open("https://example.com/page").getOrThrow()!!
        assertTrue(opened.getBoolean("opened"))
        assertEquals("android.intent.action.VIEW", shadowOf(ctx as Application).nextStartedActivity.action)
        val launched = launch(JSONObject().put("action", "android.intent.action.SENDTO").put("data_uri", "mailto:someone@example.com")).getOrThrow()!!
        assertTrue(launched.getBoolean("launched"))
        assertEquals("android.intent.action.SENDTO", shadowOf(ctx as Application).nextStartedActivity.action)
        assertTrue(open("https://example.com", { put("package", "com.example.browser") }).getOrThrow()!!.getBoolean("opened"))
    }

    @Test fun refusalAppliesOnTheSeparateAgentScreenToo() {
        // display_id > 0 goes through the shell; the guard runs first, so no command is ever built.
        assertRefused(open("package:com.example.app") { put("display_id", 3) }, "package link on another display")
        assertRefused(open("https://example.com") { put("display_id", 3); put("package", "com.android.settings") }, "settings on another display")
        assertTrue(shellCalls.isEmpty())
    }

    @Test fun managingGuardedAppsIsRefusedToo() {
        for (pkg in listOf("com.android.settings", "com.android.packageinstaller", ctx.packageName, "com.example.vault")) {
            val failure = run("device.packages.manage", JSONObject().put("package", pkg).put("operation", "force_stop")).exceptionOrNull()
            assertEquals(pkg, "protected_package", failure?.message)
        }
        assertTrue(shellCalls.isEmpty())
    }

    @Test fun theGuardNamesAreExactSoSimilarPackagesAreNotCaught() {
        assertFalse(LaunchGuard.isGuardedPackage("com.android.settingsfake"))
        assertFalse(LaunchGuard.isGuardedPackage("com.example.settings"))
        assertTrue(LaunchGuard.isGuardedPackage("COM.ANDROID.SETTINGS"))
    }
}
