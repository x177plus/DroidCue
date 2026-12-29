package dev.droidcue.app.accessibility

import dev.droidcue.app.data.Selector

/** View of one live/snapshot node used for strict, multi-field selector resolution. */
data class SelectorCandidate(
    val bounds: ElementBounds? = null,
    val viewId: String = "",
    val text: String = "",
    val description: String = "",
    val label: String = "",
    val className: String = "",
    val packageName: String = "",
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val enabled: Boolean = true,
    val visible: Boolean = true,
)

/**
 * Strict selector resolution (B1): every field present in the selector must match the SAME node.
 * A resource-id match never wins by itself when the selector also carries text/description/bounds.
 * Multiple matches are ambiguous and refused instead of returning the first node.
 */
object SelectorTargetResolver {
    /**
     * @param allowLooseSubstring when false (default) only exact label/description matches are
     * accepted; dangerous actions and readbacks must never silently fall back to substring hits
     * (e.g. "同意" matching "不同意").
     */
    fun resolve(
        selector: Selector,
        candidates: List<SelectorCandidate>,
        allowLooseSubstring: Boolean = false,
    ): ElementResolveResult {
        if (selector.isEmpty || candidates.isEmpty()) return ElementResolveResult.NotFound
        val visible = candidates.indices.filter { candidates[it].visible && candidates[it].enabled }
        if (visible.isEmpty()) return ElementResolveResult.NotFound
        val wantedBounds = selector.bounds?.trim()?.takeIf { it.isNotBlank() }?.let(::parseBounds)
        if (!selector.bounds.isNullOrBlank() && wantedBounds == null) return ElementResolveResult.NotFound
        val wantedId = selector.resourceId?.trim().orEmpty()
        val wantedText = selector.text?.trim().orEmpty()
        val wantedDesc = selector.contentDescription?.trim().orEmpty()

        fun matches(index: Int, loose: Boolean): Boolean {
            val c = candidates[index]
            if (wantedBounds != null && c.bounds != wantedBounds) return false
            if (wantedId.isNotEmpty()) {
                val exact = c.viewId == wantedId
                val suffix = c.viewId.endsWith(wantedId)
                if (!exact && !suffix) return false
            }
            if (wantedText.isNotEmpty()) {
                if (!matchesLabel(c, wantedText, loose)) return false
            }
            if (wantedDesc.isNotEmpty()) {
                if (!matchesDescription(c, wantedDesc, loose)) return false
            }
            return true
        }

        fun pick(indices: List<Int>): ElementResolveResult = when (indices.size) {
            0 -> ElementResolveResult.NotFound
            1 -> ElementResolveResult.Unique(indices.single())
            else -> ElementResolveResult.Ambiguous
        }

        val exact = visible.filter { matches(it, loose = false) }
        if (exact.isNotEmpty()) return pick(exact)
        if (!allowLooseSubstring) return ElementResolveResult.NotFound
        val loose = visible.filter { matches(it, loose = true) }
        return pick(loose)
    }

    private fun matchesLabel(c: SelectorCandidate, wanted: String, loose: Boolean): Boolean {
        val values = listOf(c.text, c.description, c.label).map { it.trim() }.filter { it.isNotEmpty() }
        if (values.any { it == wanted }) return true
        return loose && values.any { it.contains(wanted, ignoreCase = true) }
    }

    private fun matchesDescription(c: SelectorCandidate, wanted: String, loose: Boolean): Boolean {
        val desc = c.description.trim()
        if (desc == wanted) return true
        return loose && desc.contains(wanted, ignoreCase = true)
    }

    private fun parseBounds(text: String): ElementBounds? {
        val parts = text.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return null
        return ElementBounds(parts[0], parts[1], parts[2], parts[3])
    }
}
