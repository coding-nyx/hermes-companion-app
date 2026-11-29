package app.hermes.hands

import android.content.pm.PackageManager

/**
 * Who is asking to connect, judged by something the calling app cannot choose. The approval title shows the app's label,
 * which any app can set to "Hermes Companion"; the signature cannot be copied. Verified means the caller is a Companion
 * package signed with the same key as this Hands (both apps are built and signed together).
 */
internal object CallerTrust {
    enum class Verdict {
        /** The Companion package, signed with the same key as Hands. */
        VERIFIED_COMPANION,
        /** The Companion package, signed with another key (for example a test build next to a release build). Never "verified". */
        DIFFERENT_KEY,
        /** A different package that uses the Hermes name: possibly an impostor. */
        LOOKALIKE,
        OTHER,
    }

    val COMPANION_PACKAGES = setOf("app.hermes.companion", "app.hermes.companion.preview")

    fun evaluate(callerPackage: String, label: String, sameSigner: Boolean): Verdict = when {
        callerPackage in COMPANION_PACKAGES && sameSigner -> Verdict.VERIFIED_COMPANION
        // The right package name with another signing key is most often a debug build beside a release build: say it is
        // unverified without sounding an alarm. A different package that borrows the name gets the warning.
        callerPackage in COMPANION_PACKAGES -> Verdict.DIFFERENT_KEY
        label.contains("hermes", ignoreCase = true) -> Verdict.LOOKALIKE
        else -> Verdict.OTHER
    }

    @Suppress("DEPRECATION")
    fun sameSigner(pm: PackageManager, hands: String, caller: String): Boolean =
        runCatching { pm.checkSignatures(hands, caller) == PackageManager.SIGNATURE_MATCH }.getOrDefault(false)
}
