package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement

/**
 * Deterministic resolver for semantic toggle targets. It only maps a target name to an existing
 * checkable accessibility element (or a unique checkable descendant of a clickable row); anything
 * ambiguous or missing returns null so the caller can fall back to visual localization instead of
 * clicking a guessed element.
 *
 * The legacy plan tap/type target resolvers (`resolveTap`/`resolveEditable`) were removed together
 * with the unused TextPlanner JSON plan parser; production uses [resolveToggle] only.
 */
object PlannedTargetResolver {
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
