package app.hermes.hands

import android.content.pm.PackageManager

/**
 * Who is asking to connect, judged by something the calling app cannot choose. The approval title shows the app's label,
 * which any app can set to "Hermes Companion"; the signature cannot be copied. Verified means the caller is a Companion
 * package signed with the same key as this Hands (both apps are built and signed together).
 */
internal object CallerTrust {
    enum class Verdict { VERIFIED_COMPANION, LOOKALIKE, OTHER }

    val COMPANION_PACKAGES = setOf("app.hermes.companion", "app.hermes.companion.preview")

    fun evaluate(callerPackage: String, label: String, sameSigner: Boolean): Verdict = when {
        callerPackage in COMPANION_PACKAGES && sameSigner -> Verdict.VERIFIED_COMPANION
        // Uses the product name without proof: either an impostor or a Companion signed with another key. Say so either way.
        label.contains("hermes", ignoreCase = true) || callerPackage in COMPANION_PACKAGES -> Verdict.LOOKALIKE
        else -> Verdict.OTHER
    }

    @Suppress("DEPRECATION")
    fun sameSigner(pm: PackageManager, hands: String, caller: String): Boolean =
        runCatching { pm.checkSignatures(hands, caller) == PackageManager.SIGNATURE_MATCH }.getOrDefault(false)
}
