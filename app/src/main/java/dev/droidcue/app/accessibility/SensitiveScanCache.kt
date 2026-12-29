package dev.droidcue.app.accessibility

import dev.droidcue.app.safety.FieldScanState

/**
 * Three-state sensitive-field scan cache keyed by BOTH window-change and content-change versions.
 * UNKNOWN results are never cached so uncertainty cannot stick indefinitely; a cached CLEAN or
 * SENSITIVE result is only returned while both versions still match.
 */
class SensitiveScanCache {
    private var windowVersion: Long = -1L
    private var contentVersion: Long = -1L
    private var state: FieldScanState = FieldScanState.UNKNOWN

    @Synchronized
    fun get(windowVersion: Long, contentVersion: Long): FieldScanState? {
        if (state == FieldScanState.UNKNOWN) return null
        return if (this.windowVersion == windowVersion && this.contentVersion == contentVersion) state else null
    }

    @Synchronized
    fun put(windowVersion: Long, contentVersion: Long, state: FieldScanState) {
        if (state == FieldScanState.UNKNOWN) {
            // Do not cache uncertainty.
            this.windowVersion = -1L
            this.contentVersion = -1L
            this.state = FieldScanState.UNKNOWN
            return
        }
        this.windowVersion = windowVersion
        this.contentVersion = contentVersion
        this.state = state
    }

    @Synchronized
    fun invalidate() {
        windowVersion = -1L
        contentVersion = -1L
        state = FieldScanState.UNKNOWN
    }
}
