package dev.droidcue.app.voice

interface VoiceEngineListener {
    fun onPartial(text: String)
    fun onFinal(text: String)
    fun onError(message: String)
    fun onListening(listening: Boolean)
    fun onStatus(status: String)
    /** Real speech start (onBeginningOfSpeech / VAD speech onset), distinct from listening start. */
    fun onSpeechStart() {}
    /** Utterance abandoned (NO_MATCH/timeout/restart/cancel) without producing a final result. */
    fun onUtteranceAbandoned() {}
}

interface VoiceEngine {
    fun isAvailable(): Boolean
    fun start(live: Boolean)
    fun stop()
    fun cancelUtterance()
    fun release()
}
