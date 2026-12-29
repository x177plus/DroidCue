package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement

/**
 * Deterministic resolver for semantic plan targets. It only maps a plan step to an existing
 * accessibility/OCR element; anything ambiguous or missing returns null so the caller can fall back
 * to OCR or vision instead of clicking a guessed element.
 */
object PlannedTargetResolver {
    private val GENERIC_INPUT_ALIASES = setOf(
        "输入框", "文本框", "输入栏", "输入区域", "input", "textbox", "text field",
    )
    private val SEARCH_INPUT_ALIASES = setOf("搜索框", "搜索栏", "search")
    private val MESSAGE_INPUT_ALIASES = setOf("消息输入框", "聊天输入框")
    private val INPUT_ALIASES = GENERIC_INPUT_ALIASES + SEARCH_INPUT_ALIASES + MESSAGE_INPUT_ALIASES
    private val SEND_TARGETS = setOf(
        "发送", "发送消息", "发送按钮", "发送消息按钮", "提交", "提交按钮", "send", "submit",
    )
    private val SEND_WORDS = listOf("发送", "提交", "send", "submit")
    private val SEND_ACTION_LABELS = setOf("发送", "发送消息", "提交", "send", "submit")
    private val SEND_NEGATIVE_WORDS = listOf("方式", "类型", "选项", "设置", "管理", "时间", "位置", "记录", "历史", "列表")

    fun resolveTap(elements: List<ScreenElement>, target: String, role: String): ScreenElement? {
        val wanted = normalizeTarget(target)
        val searchLike = isSearchLikeTarget(wanted)
        val inputLike = role.equals("input", true) || isInputTarget(wanted)
        if (inputLike) {
            resolveEditable(elements, wanted, role)?.let { return it }
            // Search-like targets are common on home pages where a hidden zero-size app-bar
            // container carries the label "搜索" while the visible search box is a fake EditText
            // (non-editable) that only opens the real input on tap. Only accept a visible,
            // clickable search entry here; otherwise hand off to screenshot/vision localization
            // instead of resolving an invisible node (which can never be tapped safely).
            if (searchLike) {
                visibleClickableSearchEntry(elements, wanted)?.let { return it }
                return null
            }
            // A labeled search row can be clickable while its real EditText appears only afterwards.
            if (wanted.isBlank() || wanted in INPUT_ALIASES) return null
        }
        val enabled = elements.filter { it.enabled }
        val clickable = enabled.filter { it.clickable }
        if (isSendTarget(wanted)) {
            // OrbDrop and similar apps expose both "发送方式" (settings) and "发送消息" (send button).
            // Rank candidates and reject option/menu-like "发送…" buttons instead of clicking the wrong one.
            return resolveSendButton(clickable, wanted)
        }
        if (role.equals("button", true)) {
            // TextPlanner sometimes returns role="text" or role="button" for the same "搜索"
            // target; never let a hidden zero-size container win over the visible search entry.
            findUnique(if (searchLike) clickable.filter { it.bounds != null } else clickable, wanted)?.let { return it }
            if (searchLike) {
                visibleClickableSearchEntry(elements, wanted)?.let { return it }
                return null
            }
        }
        if (searchLike) {
            findUnique(clickable.filter { it.bounds != null }, wanted)?.let { return it }
            visibleClickableSearchEntry(elements, wanted)?.let { return it }
            return null
        }
        FastCommands.resolveTarget(elements, wanted)?.let { return it }
        return null
    }

    private fun isSearchLikeTarget(wanted: String): Boolean {
        val lower = wanted.lowercase()
        return lower in SEARCH_INPUT_ALIASES || wanted.contains("搜索") || lower.contains("search")
    }

    /**
     * Visible search entry for search-like tap targets whose real editable field is not exposed in
     * the tree (e.g. a fake EditText search bar that only opens the search page on tap). Elements
     * with zero/empty bounds are never accepted; hidden app-bar containers are ignored.
     */
    private fun visibleClickableSearchEntry(elements: List<ScreenElement>, wanted: String): ScreenElement? {
        val wantedNorm = normalizeLoose(wanted)
        fun matchesSearch(element: ScreenElement): Boolean =
            semanticFields(element).any { field ->
                val norm = normalizeLoose(field)
                norm == wantedNorm || norm.contains("搜索") || norm.contains("search", ignoreCase = true)
            } || element.viewId.contains("search", ignoreCase = true) ||
                element.label.contains("搜索") || element.label.contains("search", ignoreCase = true)
        fun visible(element: ScreenElement): Boolean =
            element.enabled && element.source != "ocr" &&
                element.bounds != null && element.boundsText.isNotBlank() && matchesSearch(element)
        fun unique(list: List<ScreenElement>): ScreenElement? {
            val distinct = list.distinctBy { it.logicalKey() }
            return if (distinct.size == 1) distinct.first() else null
        }
        val visibleMatches = elements.filter(::visible)
        if (visibleMatches.isEmpty()) return null
        // A fake EditText search box is the most precise visible search entry even when the app
        // does not mark it clickable/editable until the search page opens.
        unique(visibleMatches.filter { it.className.contains("EditText", ignoreCase = true) })?.let { return it }
        unique(visibleMatches.filter { it.clickable || it.checkable })?.let { return it }
        return null
    }

    /** Resolves an editable field for type/clear_text. Never returns OCR nodes. */
    fun resolveEditable(elements: List<ScreenElement>, target: String, role: String): ScreenElement? {
        val editables = elements.filter { it.enabled && it.editable && it.source != "ocr" }
        if (editables.isEmpty()) return null
        val wanted = normalizeTarget(target)
        if (role.equals("text", true) || role.equals("button", true)) return null
        val wantedLower = wanted.lowercase()
        val genericAlias = wanted.isBlank() || wantedLower in GENERIC_INPUT_ALIASES
        // H8-05: specific semantic targets (search/message boxes) never fall back to an arbitrary
        // unique editable; generic/blank requests accept only a strictly unique editable.
        if (genericAlias) {
            return strictUniqueEditable(editables)
        }
        if (wantedLower in SEARCH_INPUT_ALIASES ||
            wanted.contains("搜索") || wanted.contains("search", ignoreCase = true)
        ) {
            val searchMatches = editables.filter { element ->
                semanticFields(element).any {
                    it.contains("搜索", ignoreCase = true) || it.contains("search", ignoreCase = true)
                } || element.viewId.contains("search", ignoreCase = true)
            }
            strictUniqueEditable(searchMatches)?.let { return it }
            // OEM browser search pages expose the query field as a generic URL bar EditText whose
            // hint/description is a rotating hot-search placeholder, paired with an explicit
            // "搜索" submit button on the same screen. Accept only the strictly unique editable
            // when such a search submit control is visibly present; otherwise fail closed.
            val hasSearchSubmit = elements.any { element ->
                element.enabled && element.clickable && element.source != "ocr" &&
                    element.bounds != null && !element.editable &&
                    (element.label.trim().equals("搜索", ignoreCase = true) ||
                        element.text.trim().equals("搜索", ignoreCase = true) ||
                        element.description.trim().equals("搜索", ignoreCase = true))
            }
            if (hasSearchSubmit) return strictUniqueEditable(editables)
            return null
        }
        if (wantedLower in MESSAGE_INPUT_ALIASES ||
            wanted.contains("消息") || wanted.contains("聊天") ||
            wanted.contains("message", ignoreCase = true) || wanted.contains("chat", ignoreCase = true)
        ) {
            val messageMatches = editables.filter { element ->
                semanticFields(element).any {
                    it.contains("消息", ignoreCase = true) || it.contains("聊天", ignoreCase = true) ||
                        it.contains("message", ignoreCase = true) || it.contains("chat", ignoreCase = true)
                } || element.viewId.contains("message", ignoreCase = true) ||
                    element.viewId.contains("chat", ignoreCase = true)
            }
            return strictUniqueEditable(messageMatches)
        }
        return findUniqueEditable(editables, wanted)
    }

    /** H8-05: editable matching uses only field semantics (never current typed text). */
    private fun semanticFields(element: ScreenElement): List<String> =
        listOf(element.description, element.hint, element.labelHint).filter { it.isNotBlank() }

    /**
     * H7-05/H8-05: strict editable target match. Compares whole normalized field-semantic values
     * (never current text or loose substrings), so 标题 can never resolve a 「副标题」/「正文」
     * control and a typed value of 「标题」 is not treated as the field's name.
     */
    private fun findUniqueEditable(editables: List<ScreenElement>, wanted: String): ScreenElement? {
        val targetNorm = normalizeLoose(wanted)
        if (targetNorm.isEmpty()) return null
        val matches = editables.filter { element ->
            semanticFields(element).any { field -> normalizeLoose(field) == targetNorm }
        }
        return strictUniqueEditable(matches)
    }

    /** H8-05: editing-control uniqueness ignores clickable/checkable priority disambiguation. */
    private fun strictUniqueEditable(matches: List<ScreenElement>): ScreenElement? {
        if (matches.isEmpty()) return null
        val unique = matches.distinctBy { it.logicalKey() }
        return if (unique.size == 1) unique.first() else null
    }

    fun normalizeTarget(raw: String): String {
        var target = raw.trim()
        val quotes = listOf(
            "「" to "」", "『" to "』", "“" to "”", "‘" to "’",
            "\"" to "\"", "'" to "'", "【" to "】", "[" to "]",
        )
        val leadingVerbs = listOf("点击进入", "点击打开", "点击", "点开", "点一下", "进入", "打开", "选择")
        val trailingSuffixes = listOf("页面", "界面", "设置项", "选项卡", "标签页", "按钮", "选项", "图标", "入口", "菜单项", "菜单", "开关")
        var changed = true
        while (changed) {
            changed = false
            for ((open, close) in quotes) {
                if (target.startsWith(open) && target.endsWith(close) && target.length > open.length + close.length) {
                    target = target.substring(open.length, target.length - close.length).trim()
                    changed = true
                    break
                }
            }
            if (changed) continue
            leadingVerbs.firstOrNull { target.startsWith(it) && target.length > it.length + 1 }?.let { verb ->
                target = target.removePrefix(verb).trim()
                changed = true
            }
            if (changed) continue
            trailingSuffixes.firstOrNull { target.endsWith(it) && target.length > it.length + 1 }?.let { suffix ->
                target = target.removeSuffix(suffix).trim()
                changed = true
            }
        }
        return target.trim()
    }

    fun isInputTarget(target: String): Boolean {
        val normalized = normalizeTarget(target).lowercase()
        if (normalized in INPUT_ALIASES) return true
        return INPUT_ALIASES.any { alias -> alias.length >= 2 && normalized.contains(alias) }
    }

    /**
     * Resolves a switch target from tree elements, preferring checkable elements whose label matches
     * the requested name (including labels inferred from the surrounding row). If only a clickable
     * row matches, a unique checkable descendant sharing its bounds is returned.
     */
    fun resolveToggle(elements: List<ScreenElement>, target: String): ScreenElement? {
        val wanted = normalizeTarget(target)
        if (wanted.isBlank()) return null
        val enabled = elements.filter { it.enabled && it.source != "ocr" }
        val checkables = enabled.filter { it.checkable }
        findUnique(checkables, wanted)?.let { return it }
        val row = findUnique(enabled, wanted) ?: return null
        if (row.checkable) return row
        val outer = parseBounds(row.boundsText) ?: return null
        val inside = checkables.filter { candidate ->
            val inner = parseBounds(candidate.boundsText) ?: return@filter false
            inner[0] >= outer[0] && inner[1] >= outer[1] && inner[2] <= outer[2] && inner[3] <= outer[3]
        }
        return pickUnique(inside)
    }

    private fun parseBounds(text: String): IntArray? {
        val parts = text.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return null
        return intArrayOf(parts[0], parts[1], parts[2], parts[3])
    }

    private fun isSendTarget(target: String): Boolean {
        val normalized = normalizeTarget(target).lowercase()
            .replace(Regex("[\\s「」『』“”\"'《》()（）]"), "")
        return normalized in SEND_TARGETS
    }

    private fun resolveSendButton(clickable: List<ScreenElement>, wanted: String): ScreenElement? {
        val wantedNorm = normalizeLoose(wanted)
        val scored = clickable.mapNotNull { element ->
            val label = normalizeLoose(element.label)
            if (label.isBlank()) return@mapNotNull null
            val exact = label == wantedNorm
            val hasSendWord = SEND_WORDS.any { label.contains(it) }
            if (!exact && !hasSendWord) return@mapNotNull null
            if (!exact && SEND_NEGATIVE_WORDS.any { label.contains(it) }) return@mapNotNull null
            val score = when {
                exact -> 100
                label in SEND_ACTION_LABELS -> 90
                SEND_WORDS.any { label.startsWith(it) } -> 80
                else -> 60
            }
            element to score
        }
        val best = scored.maxOfOrNull { it.second } ?: return null
        return pickUnique(scored.filter { it.second == best }.map { it.first })
    }

    private fun normalizeLoose(text: String): String =
        text.trim().lowercase().replace(Regex("[\\s「」『』“”\"'《》()（）:：]"), "")

    private fun findUnique(elements: List<ScreenElement>, wanted: String): ScreenElement? {
        if (elements.isEmpty() || wanted.isBlank()) return null
        val exact = elements.filter {
            it.text.equals(wanted, ignoreCase = true) ||
                it.description.equals(wanted, ignoreCase = true) ||
                it.label.equals(wanted, ignoreCase = true)
        }
        pickUnique(exact)?.let { return it }
        val contains = elements.filter {
            it.text.contains(wanted, ignoreCase = true) ||
                it.description.contains(wanted, ignoreCase = true) ||
                it.label.contains(wanted, ignoreCase = true)
        }
        return pickUnique(contains)
    }

    private fun pickUnique(matches: List<ScreenElement>): ScreenElement? {
        if (matches.isEmpty()) return null
        if (matches.size == 1) return matches.first()
        val checkable = matches.filter { it.checkable }
        if (checkable.size == 1) return checkable.first()
        val uniqueCheckable = checkable.distinctBy { it.logicalKey() }
        if (uniqueCheckable.size == 1) return uniqueCheckable.first()
        val clickableCheckable = matches.filter { it.clickable && it.checkable }
        if (clickableCheckable.size == 1) return clickableCheckable.first()
        val clickable = matches.filter { it.clickable }
        if (clickable.size == 1) return clickable.first()
        val uniqueClickable = clickable.distinctBy { it.logicalKey() }
        if (uniqueClickable.size == 1) return uniqueClickable.first()
        val unique = matches.distinctBy { it.logicalKey() }
        return if (unique.size == 1) unique.first() else null
    }

    private fun ScreenElement.logicalKey(): String =
        boundsText.ifBlank { "$text|$description|$viewId" }
}
