package dev.droidcue.app.task

import dev.droidcue.app.voice.VoiceCommandRouter

enum class ConfirmationPhraseAction { APPROVE, DENY }

/**
 * Maps a short spoken or typed confirmation answer to approve/deny. Only exact, normalized phrases
 * are accepted so ordinary speech during a pending confirmation can never accidentally approve.
 */
object ConfirmationPhraseRouter {
    private val APPROVE = setOf(
        "允许", "允许吧", "允许发送", "允许并发送", "允许继续", "允许并继续",
        "确认", "确认发送", "同意", "同意发送", "批准", "继续", "可以", "确定", "是的", "好的", "好",
        "我允许", "我确认", "我同意", "我批准",
        "yes", "ok", "okay", "allow", "approve", "confirm", "send", "continue",
    )
    private val DENY = setOf(
        "拒绝", "拒绝发送", "不允许", "不同意", "不批准", "取消", "不行", "不可以", "不要", "不发送",
        "不继续", "不发", "算了", "否", "不", "我拒绝", "我不同意", "我不允许",
        "no", "cancel", "deny", "reject", "donotsend", "dontsend",
    )

    fun normalize(text: String): String {
        val compact = VoiceCommandRouter.normalize(text)
        if (compact.isEmpty()) return ""
        return compact.trimEnd('吧', '了', '啊', '呀', '哦', '哈', '嘛')
    }

    fun match(text: String): ConfirmationPhraseAction? {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return null
        return when (normalized) {
            in APPROVE -> ConfirmationPhraseAction.APPROVE
            in DENY -> ConfirmationPhraseAction.DENY
            else -> null
        }
    }
}
