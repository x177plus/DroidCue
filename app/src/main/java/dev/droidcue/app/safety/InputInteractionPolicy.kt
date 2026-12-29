package dev.droidcue.app.safety

/**
 * Confirmation-noise policy for ordinary text-entry steps.
 *
 * Focusing an editable input and typing/clearing text are not send/pay/delete decisions, even when
 * the input's placeholder or label contains words like "发送消息" / "支付金额". The actual
 * irreversible step (tapping the send/pay button) is still assessed normally.
 */
object InputInteractionPolicy {
    fun isEditableFocusTap(
        actionName: String,
        editable: Boolean,
        checkable: Boolean,
        source: String,
    ): Boolean = actionName == "tap" && source != "ocr" && editable && !checkable

    fun isTextEditingAction(actionName: String): Boolean =
        actionName == "type" || actionName == "clear_text"

    fun isLowRiskInputAction(
        actionName: String,
        editable: Boolean,
        checkable: Boolean,
        source: String,
    ): Boolean = isTextEditingAction(actionName) ||
        isEditableFocusTap(actionName, editable, checkable, source)
}
