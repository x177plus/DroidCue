package dev.droidcue.app.voice

object VoiceCommandRouter {
    private val LONG_PHRASES = listOf(
        "终止操作", "停止操作", "停止任务", "取消任务", "取消当前任务", "取消操作", "不要做了", "别做了", "结束任务",
    )
    // Standalone "取消" is intentionally NOT a stop phrase: it usually means clicking the
    // on-screen Cancel button. Stop explicitly with "取消任务"/"终止操作"/"停下" etc.
    private val SHORT_FINAL = listOf("停下", "停", "停止")

    fun normalize(text: String): String =
        text.lowercase().replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’]"), "")

    /**
     * Long phrases may fire on partial results; short words only on final results.
     */
    fun matchStop(text: String, isFinal: Boolean): Boolean {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return false
        if (LONG_PHRASES.any { normalized.contains(it) }) return true
        if (!isFinal) return false
        if (normalized in SHORT_FINAL) return true
        return SHORT_FINAL.any { short ->
            normalized.endsWith("${short}吧") || normalized == "${short}一下"
        }
    }
}
