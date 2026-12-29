package dev.droidcue.app.workflow

import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowStep

/**
 * H-08/H-11: pure step-edit mapping shared with the editor UI.
 *
 * Only fields the user ACTUALLY changed are rewritten. Unchanged composite selectors (all
 * text/resourceId/description/bounds fields) and Feature objects (type + selector + text) are
 * preserved byte-for-byte, so editing a title can never silently downgrade a composite selector
 * or drop a checked/selector precondition. Clearing a field requires an explicit edit (empty value
 * for a non-empty initial value).
 */
object WorkflowStepEditPolicy {
    private fun selectorSupportsTarget(type: String): Boolean =
        type in setOf("tap", "long_press", "type", "set_toggle", "scroll")

    fun targetModeOf(selector: Selector?): Int = when {
        selector?.text != null -> 0
        selector?.resourceId != null -> 1
        selector?.contentDescription != null -> 2
        selector?.bounds != null -> 3
        else -> 0
    }

    fun targetValueOf(selector: Selector?): String = when {
        selector?.text != null -> selector.text.orEmpty()
        selector?.resourceId != null -> selector.resourceId.orEmpty()
        selector?.contentDescription != null -> selector.contentDescription.orEmpty()
        selector?.bounds != null -> selector.bounds.orEmpty()
        else -> ""
    }

    fun featureTextOf(feature: Feature?): String {
        if (feature == null) return ""
        return feature.text
            ?: feature.selector?.text
            ?: feature.selector?.resourceId
            ?: feature.selector?.contentDescription
            ?: feature.selector?.bounds
            ?: ""
    }

    fun timeoutSecOf(step: WorkflowStep): Int =
        (step.timeoutMs / 1000).toInt().coerceIn(1, 60)

    fun targetSelector(
        type: String,
        targetMode: Int,
        targetValue: String,
    ): Selector? {
        if (!selectorSupportsTarget(type)) return null
        val value = targetValue.trim()
        if (value.isEmpty()) return null
        return when (targetMode) {
            0 -> Selector(text = value)
            1 -> Selector(resourceId = value)
            2 -> Selector(contentDescription = value)
            else -> Selector(bounds = value)
        }
    }

    private fun selectorWithField(
        initial: Selector?,
        mode: Int,
        value: String?,
    ): Selector? {
        val base = initial ?: Selector()
        val updated = when (mode) {
            0 -> base.copy(text = value)
            1 -> base.copy(resourceId = value)
            2 -> base.copy(contentDescription = value)
            else -> base.copy(bounds = value)
        }
        return updated.takeUnless { it.isEmpty }
    }

    private fun editedTargetSelector(
        initial: Selector?,
        type: String,
        targetMode: Int,
        targetValue: String,
    ): Selector? {
        if (!selectorSupportsTarget(type)) return null
        val trimmed = targetValue.trim()
        if (initial == null || initial.isEmpty) {
            return targetSelector(type, targetMode, targetValue)
        }
        val initialMode = targetModeOf(initial)
        val initialValue = targetValueOf(initial)
        if (targetMode == initialMode && targetValue == initialValue) return initial
        // The user explicitly changed the displayed field (including clearing it). Preserve every
        // other selector field that was not edited.
        val newValue = trimmed.takeIf { it.isNotEmpty() }
        return selectorWithField(initial, targetMode, newValue)
    }

    private fun editedFeature(initial: Feature?, incomingText: String): Feature? {
        val initialField = featureTextOf(initial)
        if (initial != null && incomingText == initialField) return initial
        val value = incomingText.trim().takeIf { it.isNotEmpty() } ?: return null
        if (initial == null) return Feature(type = "visible_text", text = value)
        // Update only the field that carried the displayed value; preserve Feature.type and any
        // other selector fields (e.g. checked + selector stays checked + selector).
        return when {
            initial.selector == null || initial.text != null -> initial.copy(text = value)
            initial.selector.text != null -> initial.copy(selector = initial.selector.copy(text = value))
            initial.selector.resourceId != null ->
                initial.copy(selector = initial.selector.copy(resourceId = value))
            initial.selector.contentDescription != null ->
                initial.copy(selector = initial.selector.copy(contentDescription = value))
            initial.selector.bounds != null ->
                initial.copy(selector = initial.selector.copy(bounds = value))
            else -> initial.copy(text = value)
        }
    }

    fun buildEditedStep(
        initial: WorkflowStep,
        type: String,
        label: String,
        packageName: String,
        targetMode: Int,
        targetValue: String,
        inputText: String,
        toggleValue: Boolean,
        direction: String,
        key: String,
        precondText: String,
        expectText: String,
        timeoutSec: Int,
        retry: Int,
        waitBeforeMs: Long,
        waitAfterMs: Long,
    ): WorkflowStep {
        val selector = editedTargetSelector(initial.target, type, targetMode, targetValue)
        val sameType = type == initial.type
        val initialPackage = initial.packageName.orEmpty()
        val nextPackage = if (packageName.trim() == initialPackage.trim()) {
            initial.packageName
        } else {
            packageName.trim().takeIf { it.isNotBlank() }
        }
        val nextText = when {
            type != "type" -> null
            sameType && inputText == initial.text.orEmpty() -> initial.text ?: inputText
            else -> inputText
        }
        val nextValue = when {
            type != "set_toggle" -> null
            sameType && toggleValue == (initial.value ?: true) -> initial.value ?: toggleValue
            else -> toggleValue
        }
        val nextDirection = when {
            type != "scroll" && type != "swipe" -> null
            sameType && direction == (initial.direction ?: "down") -> initial.direction ?: direction
            else -> direction
        }
        val nextKey = when {
            type != "press_key" -> null
            sameType && key == (initial.key ?: "back") -> initial.key ?: key
            else -> key
        }
        val nextTimeout = if (timeoutSec == timeoutSecOf(initial)) {
            initial.timeoutMs
        } else {
            timeoutSec * 1000L
        }
        val nextRetry = if (retry == initial.retry.coerceIn(0, 5) && initial.retry in 0..5) {
            initial.retry
        } else {
            retry.coerceIn(0, 5)
        }
        val nextWaitBefore = if (waitBeforeMs == initial.waitBeforeMs && initial.waitBeforeMs in 0..10_000) {
            initial.waitBeforeMs
        } else {
            waitBeforeMs.coerceIn(0, 10_000)
        }
        val nextWaitAfter = if (waitAfterMs == initial.waitAfterMs && initial.waitAfterMs in 0..10_000) {
            initial.waitAfterMs
        } else {
            waitAfterMs.coerceIn(0, 10_000)
        }
        return initial.copy(
            type = type,
            label = if (label == initial.label) initial.label else label.trim(),
            packageName = nextPackage,
            target = selector,
            text = nextText,
            value = nextValue,
            direction = nextDirection,
            key = nextKey,
            precondition = editedFeature(initial.precondition, precondText),
            expect = editedFeature(initial.expect, expectText),
            timeoutMs = nextTimeout,
            retry = nextRetry,
            waitBeforeMs = nextWaitBefore,
            waitAfterMs = nextWaitAfter,
        )
    }
}
