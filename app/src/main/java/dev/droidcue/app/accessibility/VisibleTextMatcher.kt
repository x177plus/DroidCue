package dev.droidcue.app.accessibility

import kotlin.math.max
import kotlin.math.min

/**
 * H-02/H-03: negation-aware visible-text / success semantics shared by deterministic features,
 * repair evidence readback and verification. Positive success words never match inside explicit
 * negations such as "发送不成功" / "未完成" / "Send unsuccessful" / "not successful" /
 * "Send not yet successful" / "发送成功：否" (result separators included).
 */
object VisibleTextMatcher {
    private val zhSuccessMarkers = listOf(
        "成功", "完成", "已发送", "已提交", "已保存", "已删除", "已开启", "已关闭", "已设置", "已连接",
        "已添加", "已移除", "已支付", "已安装", "已卸载", "已登录", "已通过", "已解锁", "已确认",
    )

    private val enSuccessMarkers = listOf(
        "success", "successful", "succeed", "succeeded", "done", "sent", "saved", "connected",
        "complete", "completed",
    )

    private val enSuccessNeedle = Regex(
        "(?i)\\b(success(?:ful(?:ly)?)?|succeed(?:ed)?|done|sent|saved|connected|complete(?:d)?)\\b",
    )

    private val zhFailureMarkers = listOf(
        "失败", "错误", "异常", "不成功", "未成功", "没成功", "没有成功", "未完成", "未找到",
        "未开启", "未关闭", "未发送", "未提交", "未保存", "未删除", "未连接", "无法", "不能",
        "拒绝", "取消", "超时", "重试", "禁止", "缺少", "无效", "不可用", "无响应", "失败提示", "出错",
    )

    private const val ZH_ACTION_WORDS = "成功|完成|发送|提交|保存|删除|开启|关闭|设置|连接|通过|确认"

    private val zhNegationSuccessPattern = Regex(
        "(不|未|没|没有|无法|不能|失败|错误|异常|禁止|拒绝|取消|尚未|并未|未能|不是|否).{0,8}($ZH_ACTION_WORDS)|" +
            "($ZH_ACTION_WORDS)[^。！？；.!?;\\n]{0,6}(不|未|没|失败|错误|否|不是|无|取消|拒绝)",
    )

    /**
     * English explicit negation: failure words, "not yet", and negated success phrases with short
     * adverbs/auxiliaries between the negation and the positive word ("not yet successful",
     * "has not been successful", "not fully complete").
     */
    private val enFailurePattern = Regex(
        "(?i)\\b(fail|failed|fails|failing|failure|failures|error|errors|errored|denied|invalid|pending|" +
            "retry|timeout|timed\\s*out|unsuccessful|unsuccessfully|rejected|aborted|unable|cannot|can't|" +
            "wasn't|isn't|didn't|doesn't|won't|not\\s+yet|not\\s+successful|not\\s+success|not\\s+sent|" +
            "not\\s+saved|not\\s+done|not\\s+completed|not\\s+connected|did\\s+not|does\\s+not|was\\s+not|" +
            "is\\s+not|were\\s+not)\\b",
    )

    private val enNegatedSuccessPattern = Regex(
        "(?i)\\b(?:not|no|never|without|cannot|can't|n't)(?:\\s+(?:yet|still|fully|completely|actually|really|quite|been|be|being)){0,3}\\s+" +
            "(?:successful(?:ly)?|success|succeed(?:ed|s|ing)?|done|sent|saved|connected|complete(?:d)?|finished)\\b",
    )

    private val zhNegatedBefore = Regex(
        "(不|未|没|没有|无法|不能|失败|错误|异常|禁止|拒绝|取消|尚未|并未|未能|不是|否)[^，。！？；,.!?;\\s]{0,4}$",
    )

    private val enNegatedBefore = Regex(
        "(?i)(?:\\b(?:not|no|never|without|none|cannot)|n't)" +
            "(?:\\s+(?:yet|still|fully|completely|actually|really|quite|been|be|being)){0,3}\\s*$",
    )

    /**
     * Explicit result negation after a success word, ignoring common separators and sentence-end
     * punctuation: "成功：否" / "成功 = 否" / "成功 - 否" / "成功, 否" / "成功 否" / "发送成功！\nfalse"
     * / "success: false" / "Send successful! false".
     */
    private val resultNegationAfter = Regex(
        "(?i)^[\\s:：=＝\\-—,，、;；/|()（）\\[\\]【】。！？.!?\"'“”]*(?:否|不是|未|没有|没|不|失败|错误|无|取消|拒绝|no\\b|false\\b|failed\\b|not\\b|denied\\b|rejected\\b)",
    )

    private fun isSuccessPhrase(text: String): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false
        if (zhSuccessMarkers.any { clean.contains(it) }) return true
        return enSuccessNeedle.containsMatchIn(clean)
    }

    private fun isNegatedOccurrence(haystack: String, start: Int, end: Int, needle: String): Boolean {
        val before = haystack.substring(0, start)
        val trimmedBefore = before.trimEnd()
        if (zhNegatedBefore.containsMatchIn(trimmedBefore.takeLast(16))) return true
        if (enNegatedBefore.containsMatchIn(trimmedBefore.takeLast(40))) return true
        val englishNeedle = needle.any { it.code < 128 && it.isLetter() }
        // English needle embedded inside a longer word, e.g. "success" inside "unsuccessful".
        if (englishNeedle && start > 0) {
            val prev = haystack[start - 1]
            if (prev in 'a'..'z' || prev in 'A'..'Z' || prev in '0'..'9') return true
        }
        // H-02/H-03: "success"/"complete" are prefixes of "successful"/"completed"; check the
        // result negation after the COMPLETE English word so "Send successful: false" and
        // "Send completed: no" cannot bypass via the shorter prefix, while "success" still
        // matches a positive "successful".
        var fullEnd = end
        if (englishNeedle) {
            while (fullEnd < haystack.length) {
                val ch = haystack[fullEnd]
                if (ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9') fullEnd++ else break
            }
        }
        // Success word directly followed by an explicit negative result ("成功：否" / "success: no").
        val after = haystack.substring(fullEnd)
        if (resultNegationAfter.containsMatchIn(after)) return true
        return false
    }

    /** Negation-aware substring search used by visible_text features / page text waits. */
    fun contains(haystack: String, needle: String?): Boolean {
        if (needle.isNullOrBlank() || haystack.isEmpty()) return false
        if (!isSuccessPhrase(needle)) return haystack.contains(needle)
        // M-1 residual (v0.15.25): a text whose line/field-paired result semantics are negative
        // never yields a positive visible match, even when a descriptive line sits between the
        // success title and its standalone negative result value line.
        if (looksLikeFailure(haystack)) return false
        var index = haystack.indexOf(needle)
        while (index >= 0) {
            if (!isNegatedOccurrence(haystack, index, index + needle.length, needle)) return true
            index = haystack.indexOf(needle, index + 1)
        }
        return false
    }

    private val enSuccessWordPattern = Regex(
        "(?i)\\b(?:success(?:ful(?:ly)?)?|succeed(?:ed)?|done|sent|saved|connected|complete(?:d)?)\\b",
    )

    private fun hasEnglishResultNegation(text: String): Boolean =
        enSuccessWordPattern.findAll(text).any { match ->
            resultNegationAfter.containsMatchIn(text.substring(match.range.last + 1))
        }

    /**
     * H-02/H-03 (round 10): Chinese success markers also check for an explicit result negation
     * immediately after the marker itself ("发送成功：false" / "发送成功：\nno"), so a following
     * negative boolean/English value cannot be separated from the Chinese title. Position-bound:
     * unrelated "false" elsewhere on the page is not considered.
     */
    private fun hasChineseResultNegation(text: String): Boolean =
        zhSuccessMarkers.any { marker ->
            var index = text.indexOf(marker)
            while (index >= 0) {
                if (resultNegationAfter.containsMatchIn(text.substring(index + marker.length))) return true
                index = text.indexOf(marker, index + 1)
            }
            false
        }

    fun looksLikeFailure(text: String?): Boolean {
        val raw = text.orEmpty()
        val clean = raw.replace(Regex("\\s+"), " ").trim()
        if (clean.isEmpty()) return false
        val lowered = clean.lowercase()
        if (zhFailureMarkers.any { lowered.contains(it) }) return true
        if (zhNegationSuccessPattern.containsMatchIn(lowered)) return true
        if (enFailurePattern.containsMatchIn(lowered)) return true
        if (enNegatedSuccessPattern.containsMatchIn(lowered)) return true
        if (hasEnglishResultNegation(clean)) return true
        if (hasChineseResultNegation(clean)) return true
        if (linesLookLikeFailure(raw)) return true
        return false
    }

    /**
     * H19-08/M-1: pure boolean / Chinese-or-English result/negation value only. Restricting the
     * adjacent control to a standalone result token prevents unrelated composite labels such as
     * "Auto backup: false" from being pulled into a success title's result context.
     */
    private val pureAdjacentResultValue = Regex(
        "(?i)^[\\s\"'“”‘’]*(" +
            "true|false|yes|no|ok|okay|success(?:ful(?:ly)?)?|succeed(?:ed)?|failed?|failure|error|" +
            "unsuccessful|denied|rejected|not\\s+yet|" +
            "not\\s+(?:successful|success|sent|saved|done|complete(?:d)?)|" +
            "是|否|对|不对|成功|失败|不成功|未成功|未完成|未发送|未保存|未提交|错误|异常|拒绝|取消|无|没有|不是|未|不" +
            ")[\\s。.!！]*$",
    )

    /**
     * M-1 residual (v0.15.24): negative pure result values adjacent to a success title. Uses the
     * same strict standalone-token boundary as [pureAdjacentResultValue] so unrelated composite
     * labels are never pulled in, while Chinese/English negatives stay classifiable even when a
     * secondary description or a following line separates the title from the value control.
     */
    private val negativeAdjacentResultValue = Regex(
        "(?i)^[\\s\"'“”‘’]*(" +
            "false|no|failed?|failure|error|unsuccessful|denied|rejected|" +
            "not\\s+yet|not\\s+(?:successful|success|sent|saved|done|complete(?:d)?)|" +
            "否|不对|失败|不成功|未成功|未完成|未发送|未保存|未提交|错误|异常|拒绝|取消|无|没有|不是|未|不" +
            ")[\\s。.!！]*$",
    )

    fun isNegativeResultStatusValue(value: String?): Boolean {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) return false
        if (negativeAdjacentResultValue.matches(clean)) return true
        return looksLikeFailure(clean)
    }

    /** True when [value] is a standalone result value token (positive or negative). */
    fun isPureResultStatusValue(value: String?): Boolean {
        val clean = value?.trim().orEmpty()
        return clean.isNotEmpty() && pureAdjacentResultValue.matches(clean)
    }

    /** Raw presence of any success marker token, ignoring negation/result state. */
    fun containsSuccessMarker(text: String?): Boolean {
        val clean = text.orEmpty()
        if (clean.isEmpty()) return false
        return zhSuccessMarkers.any { clean.contains(it) } || enSuccessWordPattern.containsMatchIn(clean)
    }

    /**
     * M-1 residual (v0.15.25): per-line/per-field result pairing. A positive success line followed
     * (after optional descriptive lines) by an adjacent standalone negative result value line is a
     * failure: "发送成功！\nfalse" / "发送成功\n点击查看\nfalse" / "Send successful!\nfalse".
     * A standalone positive value ("true"/"是") stops the scan, and composite labels such as
     * "Auto backup: false" are never treated as result values.
     */
    private fun lineHasPositiveSuccess(line: String): Boolean {
        for (marker in zhSuccessMarkers) {
            var index = line.indexOf(marker)
            while (index >= 0) {
                if (!isNegatedOccurrence(line, index, index + marker.length, marker)) return true
                index = line.indexOf(marker, index + 1)
            }
        }
        return enSuccessWordPattern.findAll(line).any { match ->
            !isNegatedOccurrence(line, match.range.first, match.range.last + 1, match.value)
        }
    }

    private fun linesLookLikeFailure(text: String): Boolean {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.size < 2) return false
        for (i in 0 until lines.lastIndex) {
            if (!lineHasPositiveSuccess(lines[i])) continue
            for (j in i + 1 until lines.size) {
                val candidate = lines[j]
                if (!pureAdjacentResultValue.matches(candidate)) continue
                if (negativeAdjacentResultValue.matches(candidate)) return true
                break
            }
        }
        return false
    }

    /**
     * H19-08/M-1: find a directly adjacent standalone result value (e.g. a TextView next to/below
     * the success title) that belongs to the same result region by container structure and bounds.
     * Shared by [UiSnapshot.containsText] (wait_for/expect/repeat until/Agent finish) and repair
     * readback evidence matching so adjacent controls have one rule everywhere.
     */
    fun adjacentResultStatusValue(
        elements: List<ScreenElement>,
        element: ScreenElement,
        elementIndex: Int,
    ): String? {
        for (i in elementIndex + 1 until elements.size) {
            val next = elements[i]
            val nextLabel = next.label.trim()
            if (nextLabel.isEmpty()) continue
            if (!pureAdjacentResultValue.matches(nextLabel)) return null
            if (!sameResultRegionDirectlyAdjacent(element, next)) return null
            return nextLabel
        }
        return null
    }

    fun sameResultRegionDirectlyAdjacent(anchor: ScreenElement, next: ScreenElement): Boolean {
        if (anchor.packageName.isNotBlank() && next.packageName.isNotBlank() &&
            anchor.packageName != next.packageName
        ) {
            return false
        }
        val anchorContext = anchor.formContext.trim()
        val nextContext = next.formContext.trim()
        if (anchorContext.isNotEmpty() && nextContext.isNotEmpty() && anchorContext != nextContext) {
            return false
        }
        val a = anchor.bounds
        val b = next.bounds
        if (a == null || b == null) {
            return anchorContext.isNotEmpty() && anchorContext == nextContext
        }
        val widthA = max(1, a.right - a.left)
        val widthB = max(1, b.right - b.left)
        val heightA = max(1, a.bottom - a.top)
        val heightB = max(1, b.bottom - b.top)
        val minWidth = min(widthA, widthB)
        val minHeight = min(heightA, heightB)
        val horizontalOverlap = min(a.right, b.right) - max(a.left, b.left)
        val verticalOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        // Directly stacked below (same result column) with a small gap.
        val verticalGap = b.top - a.bottom
        val stacked = verticalGap >= -minHeight && verticalGap <= max(24, minHeight) &&
            (horizontalOverlap >= minWidth * 0.6 || kotlin.math.abs(a.left - b.left) <= 24)
        // Directly beside the title on the same row (label + value).
        val horizontalGap = b.left - a.right
        val sideBySide = verticalOverlap >= minHeight * 0.6 && horizontalGap >= -minWidth &&
            horizontalGap <= max(24, minWidth)
        return stacked || sideBySide
    }

    /** True when [text] carries a positive (non-negated) success marker. */
    fun hasSuccessSemantics(text: String?): Boolean {
        val clean = text.orEmpty()
        if (clean.isBlank()) return false
        return zhSuccessMarkers.any { marker -> contains(clean, marker) } ||
            enSuccessMarkers.any { marker -> contains(clean, marker) }
    }
}
