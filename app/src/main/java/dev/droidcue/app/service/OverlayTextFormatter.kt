package dev.droidcue.app.service

/** Formats the single-line overlay label so the newest recognized words stay visible. */
internal object OverlayTextFormatter {
    private const val MAX_TRANSCRIPT_CHARS = 120
    private val WHITESPACE = Regex("\\s+")

    fun transcript(transcript: String): String {
        val clean = transcript.replace(WHITESPACE, " ").trim()
        if (clean.isEmpty()) return ""
        return if (clean.length > MAX_TRANSCRIPT_CHARS) {
            "…" + clean.takeLast(MAX_TRANSCRIPT_CHARS)
        } else {
            clean
        }
    }
}
