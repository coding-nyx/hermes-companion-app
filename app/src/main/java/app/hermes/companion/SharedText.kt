package app.hermes.companion

import android.content.Intent

/**
 * Text another app shares to Companion. It is untrusted input: it only ever lands in the visible
 * composer draft for the operator to review, never auto-sends and never changes host, profile or
 * conversation.
 */
internal object SharedText {
    /** Larger shares are cut so a stray paste cannot freeze the composer. */
    const val MAX_CHARS = 20_000

    fun from(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        if (intent.type?.startsWith("text/plain") != true) return null
        return extract(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(), intent.getStringExtra(Intent.EXTRA_SUBJECT))
    }

    fun extract(text: String?, subject: String? = null): String? {
        val body = text?.trim().orEmpty()
        val title = subject?.trim().orEmpty()
        val combined = when {
            body.isEmpty() -> title
            title.isEmpty() || body.contains(title) -> body
            else -> "$title\n$body"
        }
        return combined.take(MAX_CHARS).ifBlank { null }
    }

    /** Appends to an existing draft on a new paragraph, so nothing the operator typed is lost. */
    fun append(draft: String, shared: String): String =
        if (draft.isBlank()) shared else draft.trimEnd() + "\n\n" + shared
}
