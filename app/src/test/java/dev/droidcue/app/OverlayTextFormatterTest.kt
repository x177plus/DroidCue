package dev.droidcue.app

import dev.droidcue.app.service.OverlayTextFormatter
import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayTextFormatterTest {
    @Test
    fun blankTranscriptReturnsEmpty() {
        assertEquals("", OverlayTextFormatter.transcript(""))
        assertEquals("", OverlayTextFormatter.transcript("  \n "))
    }

    @Test
    fun transcriptStaysSingleLine() {
        assertEquals(
            "打开设置 然后进入 WLAN",
            OverlayTextFormatter.transcript(" 打开设置\n然后进入\r\n WLAN "),
        )
    }

    @Test
    fun longTranscriptKeepsNewestTail() {
        val long = "一二三四五六七八九十".repeat(15)
        assertEquals("…" + long.takeLast(120), OverlayTextFormatter.transcript(long))
    }
}
