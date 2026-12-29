package dev.droidcue.app

import dev.droidcue.app.task.ConfirmationPhraseAction
import dev.droidcue.app.task.ConfirmationPhraseRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConfirmationPhraseRouterTest {
    @Test
    fun approvePhrasesAndParticles() {
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("允许"))
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("允许并发送"))
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("允许吧！"))
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("确认，发送。"))
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("好的"))
        assertEquals(ConfirmationPhraseAction.APPROVE, ConfirmationPhraseRouter.match("OK"))
    }

    @Test
    fun denyPhrases() {
        assertEquals(ConfirmationPhraseAction.DENY, ConfirmationPhraseRouter.match("拒绝"))
        assertEquals(ConfirmationPhraseAction.DENY, ConfirmationPhraseRouter.match("不允许"))
        assertEquals(ConfirmationPhraseAction.DENY, ConfirmationPhraseRouter.match("取消吧"))
        assertEquals(ConfirmationPhraseAction.DENY, ConfirmationPhraseRouter.match("不要"))
        assertEquals(ConfirmationPhraseAction.DENY, ConfirmationPhraseRouter.match("No"))
    }

    @Test
    fun unrelatedSpeechIsNotTreatedAsAnswer() {
        assertNull(ConfirmationPhraseRouter.match("打开设置"))
        assertNull(ConfirmationPhraseRouter.match("你可以帮我打开微信吗"))
        assertNull(ConfirmationPhraseRouter.match(""))
        assertNull(ConfirmationPhraseRouter.match("停止"))
    }
}
