package dev.droidcue.app.agent

import dev.droidcue.app.accessibility.ScreenElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Pure JVM policy for the host-side counted repeat loop (`repeat` tool, FR-D11).
 *
 * v1 deliberately stays narrow: only repeatable element taps/switches and page scrolls.
 * Selector fields are flat (`text`/`resourceId`/`description`) and must all match the same
 * visible, enabled element; multiple matches are resolved in visual order (top, then left).
 * Everything that needs Android (capture, SafetyGate, confirmations, dispatch, readback) stays
 * in AgentEngine and is exercised through the normal executeTool pipeline.
 *
 * Review fixes:
 * - selector fields are strictly field-scoped (`text` never hits descriptions; resourceId suffix
 *   requires a name boundary, e.g. `agree` matches `:id/agree` but not `disagree`);
 * - target identity is row/item-context aware, merges tree/OCR duplicates and reports ambiguity
 *   instead of mis-skipping or double-clicking shifted rows;
 * - repeat anchors bind package + window identity + page context (non-target/non-row evidence).
 */
internal object RepeatPolicy {
    const val TOOL_NAME = "repeat"
    const val MIN_COUNT = 1
    const val MAX_COUNT = 20

    const val ACTION_TAP = "tap"
    const val ACTION_SET_TOGGLE = "set_toggle"
    const val ACTION_SCROLL = "scroll"
    val ACTIONS = setOf(ACTION_TAP, ACTION_SET_TOGGLE, ACTION_SCROLL)
    val DIRECTIONS = setOf("up", "down")

    const val STOP_NO_TARGET = "未找到更多匹配目标"
    const val STOP_TARGET_NOT_CHECKABLE = "目标元素不是可切换开关"
    const val STOP_TARGET_AMBIGUOUS = "无法可靠区分剩余目标（目标可能已移动或替换），已停止并交回重新观察"
    const val STOP_SCROLL_CONTEXT_AMBIGUOUS = "无法可靠区分页面滚动容器角色（内容列表与导航容器不确定），已停止并交回重新观察"

    data class Params(
        val action: String,
        val count: Int,
        val text: String? = null,
        val resourceId: String? = null,
        val description: String? = null,
        val value: Boolean? = null,
        val direction: String? = null,
    )

    /** One snapshot element projected into pure data (bounds parsed from `l,t,r,b` text). */
    data class Candidate(
        val id: Int,
        val text: String = "",
        val description: String = "",
        val labelHint: String = "",
        val viewId: String = "",
        val className: String = "",
        val boundsLeft: Int? = null,
        val boundsTop: Int? = null,
        val boundsRight: Int? = null,
        val boundsBottom: Int? = null,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val enabled: Boolean = true,
        val source: String = "tree",
        val packageName: String = "",
        val hint: String = "",
        val clickable: Boolean = false,
        val longClickable: Boolean = false,
        val scrollable: Boolean = false,
        val editable: Boolean = false,
    ) {
        val hasBounds: Boolean
            get() = boundsLeft != null && boundsTop != null && boundsRight != null && boundsBottom != null

        val boundsText: String
            get() = if (hasBounds) "$boundsLeft,$boundsTop,$boundsRight,$boundsBottom" else ""

        val label: String
            get() = labelHint.trim().ifBlank { text.trim().ifBlank { description.trim() } }

        val width: Int
            get() = ((boundsRight ?: 0) - (boundsLeft ?: 0)).coerceAtLeast(0)

        val height: Int
            get() = ((boundsBottom ?: 0) - (boundsTop ?: 0)).coerceAtLeast(0)

        val area: Long
            get() = width.toLong() * height.toLong()
    }

    /**
     * Anchor package/window/page-context that a repeat run may not leave; adopts the first
     * concrete value. [pageContext] binds non-target/non-row page evidence (H1).
     */
    data class WindowAnchor(
        val packageName: String,
        val windowIdentity: String?,
        val pageContext: String? = null,
    )

    fun initialAnchor(
        basePackage: String,
        baseWindowIdentity: String,
        pageContext: String? = null,
    ): WindowAnchor = WindowAnchor(
        packageName = basePackage.trim(),
        windowIdentity = baseWindowIdentity.trim().takeIf { it.isNotEmpty() },
        pageContext = pageContext?.takeIf { it.isNotBlank() },
    )

    fun adoptAnchor(
        anchor: WindowAnchor,
        snapshotPackage: String,
        snapshotWindowIdentity: String,
        snapshotPageContext: String? = null,
    ): WindowAnchor {
        val nextPackage = anchor.packageName.ifBlank { snapshotPackage.trim() }
        val nextWindow = anchor.windowIdentity
            ?: snapshotWindowIdentity.trim().takeIf { it.isNotEmpty() }
        val nextPage = anchor.pageContext
            ?: snapshotPageContext?.takeIf { it.isNotBlank() }
        return if (nextPackage == anchor.packageName && nextWindow == anchor.windowIdentity &&
            nextPage == anchor.pageContext
        ) {
            anchor
        } else {
            WindowAnchor(nextPackage, nextWindow, nextPage)
        }
    }

    fun windowMatches(anchor: WindowAnchor, snapshotPackage: String, snapshotWindowIdentity: String): Boolean {
        if (anchor.packageName.isNotBlank() && snapshotPackage != anchor.packageName) return false
        val expectedWindow = anchor.windowIdentity ?: return true
        return snapshotWindowIdentity == expectedWindow
    }

    /** Unified repeat anchor check: package + window identity + page context when bound. */
    fun anchorMatches(
        anchor: WindowAnchor,
        snapshotPackage: String,
        snapshotWindowIdentity: String,
        snapshotPageContext: String? = null,
    ): Boolean {
        if (!windowMatches(anchor, snapshotPackage, snapshotWindowIdentity)) return false
        val expectedPage = anchor.pageContext ?: return true
        return snapshotPageContext == expectedPage
    }

    /** The scroll iteration stops cleanly only when a post-action snapshot proves no change. */
    fun isScrollNoChange(screenChanged: Boolean?): Boolean = screenChanged == false

    fun remainingActions(maxActions: Int, actionCount: Int): Int =
        (maxActions - actionCount).coerceAtLeast(0)

    fun effectiveIterationLimit(requested: Int, remainingActions: Int): Int =
        requested.coerceAtMost(remainingActions.coerceAtLeast(0))

    /** Semantic validation shared by ToolArgumentValidator for every provider. */
    fun semanticError(args: JsonObject): String? {
        val action = stringValue(args, "action")?.trim()
            ?: return "repeat 的 action 不能为空"
        if (action !in ACTIONS) {
            return "repeat 的 action 必须是 tap/set_toggle/scroll"
        }
        val count = integralValue(args["count"])
            ?: return "repeat 的 count 必须为 1-$MAX_COUNT 的整数"
        if (count !in MIN_COUNT..MAX_COUNT) {
            return "repeat 的 count 需在 $MIN_COUNT-$MAX_COUNT 范围内"
        }
        val hasValue = args.containsKey("value") && args["value"] !is JsonNull
        val hasDirection = args.containsKey("direction") && args["direction"] !is JsonNull
        val providedSelectors = listOf("text", "resourceId", "description").filter {
            args.containsKey(it) && args[it] !is JsonNull
        }

        if (hasValue) {
            if (action != ACTION_SET_TOGGLE) return "repeat 的 value 仅适用于 set_toggle"
            val raw = args["value"]
            if (raw !is JsonPrimitive || raw.isString || raw.booleanOrNull == null) {
                return "repeat 的 value 必须为布尔值"
            }
        }

        if (action == ACTION_SCROLL) {
            val direction = stringValue(args, "direction")?.trim()
            if (direction.isNullOrEmpty()) return "repeat scroll 需要 direction（up/down）"
            if (direction !in DIRECTIONS) return "repeat 的 direction 必须是 up 或 down"
            if (providedSelectors.isNotEmpty()) {
                return "repeat scroll 不支持 text/resourceId/description"
            }
            return null
        }

        if (hasDirection) return "repeat 的 direction 仅适用于 scroll"
        if (providedSelectors.isEmpty()) {
            return "repeat $action 需要至少提供一个非空的 text/resourceId/description"
        }
        var nonBlankSelectors = 0
        for (key in providedSelectors) {
            val raw = args[key]
            if (raw !is JsonPrimitive || !raw.isString) return "repeat 的 $key 必须为字符串"
            if (!raw.contentOrNull.orEmpty().isBlank()) nonBlankSelectors++
        }
        if (nonBlankSelectors == 0) {
            return "repeat $action 需要至少提供一个非空的 text/resourceId/description"
        }
        return null
    }

    /** Parses already-validated (or schema-normalized) args; returns null when invalid. */
    fun parse(args: JsonObject): Params? {
        if (semanticError(args) != null) return null
        val action = stringValue(args, "action")!!.trim()
        val count = integralValue(args["count"])!!
        val value = if (action == ACTION_SET_TOGGLE && args.containsKey("value") && args["value"] !is JsonNull) {
            (args["value"] as? JsonPrimitive)?.booleanOrNull
        } else {
            null
        }
        val direction = if (action == ACTION_SCROLL) stringValue(args, "direction")?.trim() else null
        return Params(
            action = action,
            count = count,
            text = stringValue(args, "text")?.trim()?.takeIf { it.isNotEmpty() },
            resourceId = stringValue(args, "resourceId")?.trim()?.takeIf { it.isNotEmpty() },
            description = stringValue(args, "description")?.trim()?.takeIf { it.isNotEmpty() },
            value = value,
            direction = direction,
        )
    }

    /** Projects a UI snapshot element into pure matching/ordering data without touching Rect. */
    fun candidateOf(element: ScreenElement): Candidate {
        val parts = element.boundsText.split(",").mapNotNull { it.trim().toIntOrNull() }
        val bounds = parts.takeIf { it.size == 4 }
        return Candidate(
            id = element.id,
            text = element.text,
            description = element.description,
            labelHint = element.labelHint,
            viewId = element.viewId,
            className = element.className,
            boundsLeft = bounds?.get(0),
            boundsTop = bounds?.get(1),
            boundsRight = bounds?.get(2),
            boundsBottom = bounds?.get(3),
            checkable = element.checkable,
            checked = element.checked,
            enabled = element.enabled,
            source = element.source,
            packageName = element.packageName,
            hint = element.hint,
            clickable = element.clickable,
            longClickable = element.longClickable,
            scrollable = element.scrollable,
            editable = element.editable,
        )
    }

    /**
     * All provided selector fields must match the same element:
     * - `text` matches the element's text field only, with one restricted compatibility rule:
     *   checkable switches may expose their readable name via labelHint;
     * - `description` matches the contentDescription field only (never text/labelHint);
     * - `resourceId` matches exactly or as a path/name-boundary suffix (`agree` matches `:id/agree`,
     *   never `disagree` or `agree_all`).
     */
    fun matches(candidate: Candidate, params: Params): Boolean {
        if (!candidate.enabled) return false
        if (!candidate.hasBounds) return false
        val wantedText = params.text?.trim()
        if (!wantedText.isNullOrEmpty()) {
            val ownText = candidate.text.trim()
            val switchLabelCompatible = candidate.checkable && candidate.labelHint.trim() == wantedText
            if (ownText != wantedText && !switchLabelCompatible) return false
        }
        val wantedDescription = params.description?.trim()
        if (!wantedDescription.isNullOrEmpty() && candidate.description.trim() != wantedDescription) return false
        val wantedId = params.resourceId?.trim()
        if (!wantedId.isNullOrEmpty() && !viewIdMatches(candidate.viewId.trim(), wantedId)) return false
        return true
    }

    private fun viewIdMatches(ownId: String, wantedId: String): Boolean {
        if (ownId == wantedId) return true
        if (ownId.isEmpty() || !ownId.endsWith(wantedId)) return false
        val boundaryIndex = ownId.length - wantedId.length
        if (boundaryIndex <= 0) return true
        val boundary = ownId[boundaryIndex - 1]
        return boundary == '/' || boundary == ':'
    }

    /**
     * Fallback positional identity. H7: only stable control attributes and bounds (which make a
     * no-context row distinguishable and let [TargetTracker] detect a collision when a row shifts
     * or is replaced). Mutable post-action state such as text/description/labelHint/checked is
     * intentionally excluded so a button whose label flips "收藏"→"已收藏" or "开启"→"关闭" does
     * not become a new target on the next repeat round.
     */
    fun identityKey(candidate: Candidate): String = listOf(
        candidate.boundsText,
        candidate.viewId,
        candidate.className,
        candidate.checkable.toString(),
        candidate.clickable.toString(),
        candidate.editable.toString(),
        candidate.packageName,
    ).joinToString("\u0001")

    /** Stable structural part shared by contextual identities (no mutable label/state fields). */
    private fun stableStructuralKey(candidate: Candidate, params: Params): String = listOf(
        candidate.viewId,
        candidate.className,
        candidate.checkable.toString(),
        candidate.clickable.toString(),
        candidate.editable.toString(),
        candidate.packageName,
        params.action,
        params.text.orEmpty(),
        params.description.orEmpty(),
        params.resourceId.orEmpty(),
    ).joinToString("\u0001")

    /**
     * Row/item-context identity for skip-already-processed decisions (H2/H7). When a reliable row
     * context is available (e.g. the row title) identity does not depend on absolute bounds or on
     * mutable target text/checked state, so a row shifting up or a button changing label keeps its
     * identity while a different row at the same position gets a new one. Without reliable context
     * we fall back to the positional [identityKey] and [TargetTracker] stops on collisions.
     */
    fun contextualIdentityKey(candidate: Candidate, candidates: List<Candidate>, params: Params): String {
        val context = rowContextTokens(candidate, candidates, params)
        if (context.isEmpty()) return identityKey(candidate)
        return "ctx\u0001${stableStructuralKey(candidate, params)}\u0001${context.joinToString("\u0002")}"
    }

    sealed interface Selection {
        data class Found(val candidate: Candidate) : Selection
        data class None(val reason: String) : Selection
    }

    /**
     * Picks the topmost/leftmost unprocessed match. `set_toggle` only considers checkable matches;
     * when the matching nodes are all non-checkable it stops with an explicit reason.
     *
     * Stateless compatibility helper: uses the same OCR/tree merge and contextual identity rules.
     * The host loop uses [TargetTracker] so shifted-row/ambiguous context can stop safely.
     */
    fun selectTarget(
        candidates: List<Candidate>,
        params: Params,
        processed: Set<String>,
    ): Selection {
        val profiles = profilesFor(candidates, params)
        if (profiles.isEmpty()) return Selection.None(STOP_NO_TARGET)
        val unprocessed = profiles.filter { it.identity !in processed }
        if (unprocessed.isEmpty()) return Selection.None(STOP_NO_TARGET)
        val ordered = unprocessed.sortedWith(compareBy<MatchProfile>(
            { it.candidate.boundsTop ?: Int.MAX_VALUE },
            { it.candidate.boundsLeft ?: Int.MAX_VALUE },
            { it.candidate.id },
        ))
        if (params.action == ACTION_SET_TOGGLE) {
            val checkable = ordered.filter { it.candidate.checkable }
            if (checkable.isEmpty()) return Selection.None(STOP_TARGET_NOT_CHECKABLE)
            return Selection.Found(checkable.first().candidate)
        }
        return Selection.Found(ordered.first().candidate)
    }

    data class MatchProfile(
        val candidate: Candidate,
        val identity: String,
        val reliableContext: Boolean,
        val boundsKey: String,
        /** True when a stable primary text/description (row title) was found (H7 fifth review). */
        val hasStablePrimary: Boolean = false,
    )

    /**
     * Stateful processed tracker for the real host loop (H2):
     * - merges overlapping tree/OCR duplicates into one logical target;
     * - uses row/item-context identity when reliable;
     * - when context cannot reliably distinguish rows and a current match collides with a
     *   previously processed position/item, stops with [STOP_TARGET_AMBIGUOUS] so the model
     *   re-observes instead of mis-skipping (A/B/C shift) or double-clicking (description change
     *   at the same position).
     */
    class TargetTracker(private val params: Params) {
        private val processed = mutableSetOf<String>()
        private val processedBounds = mutableSetOf<String>()
        /** Identities processed while they were not reliably distinguishable (H7 A/A/B). */
        private val processedUnreliable = mutableSetOf<String>()
        /**
         * H7 (fifth review): true once a target without any stable row title/description was
         * processed. Later matches can no longer be proven to be a DIFFERENT item via bounds (the
         * row/button may be re-laid out or auto-sized after the action), so any remaining
         * candidate without reliable unique identity stops as ambiguous.
         */
        private var processedWithoutStablePrimary = false
        private var lastProfiles: List<MatchProfile> = emptyList()
        private var selected: MatchProfile? = null

        fun select(candidates: List<Candidate>): Selection {
            val profiles = profilesFor(candidates, params)
            lastProfiles = profiles
            selected = null
            if (profiles.isEmpty()) return Selection.None(STOP_NO_TARGET)
            if (processedWithoutStablePrimary && profiles.any { !it.reliableContext }) {
                return Selection.None(STOP_TARGET_AMBIGUOUS)
            }
            if (processed.isNotEmpty()) {
                val collision = profiles.any { profile ->
                    profile.identity in processedUnreliable ||
                        (!profile.reliableContext &&
                            (profile.identity in processed || profile.boundsKey in processedBounds))
                }
                if (collision) return Selection.None(STOP_TARGET_AMBIGUOUS)
            }
            val unprocessed = profiles.filter { it.identity !in processed }
            if (unprocessed.isEmpty()) return Selection.None(STOP_NO_TARGET)
            val ordered = unprocessed.sortedWith(compareBy<MatchProfile>(
                { it.candidate.boundsTop ?: Int.MAX_VALUE },
                { it.candidate.boundsLeft ?: Int.MAX_VALUE },
                { it.candidate.id },
            ))
            if (params.action == ACTION_SET_TOGGLE) {
                val checkable = ordered.filter { it.candidate.checkable }
                if (checkable.isEmpty()) return Selection.None(STOP_TARGET_NOT_CHECKABLE)
                selected = checkable.first()
                return Selection.Found(checkable.first().candidate)
            }
            selected = ordered.first()
            return Selection.Found(ordered.first().candidate)
        }

        fun markProcessed(candidate: Candidate? = null): MatchProfile? {
            val profile = selected
                ?: candidate?.let { c -> lastProfiles.firstOrNull { it.candidate.id == c.id } }
                ?: return null
            processed += profile.identity
            if (!profile.reliableContext) processedUnreliable += profile.identity
            if (!profile.hasStablePrimary) processedWithoutStablePrimary = true
            processedBounds += profile.boundsKey
            return profile
        }

        fun selectedIdentity(): String? = selected?.identity
    }

    private fun profilesFor(candidates: List<Candidate>, params: Params): List<MatchProfile> {
        val merged = mergedMatches(candidates, params)
        if (merged.isEmpty()) return emptyList()
        val tree = candidates.filter { it.source != "ocr" }
        val contextByCandidate = merged.associate { candidate ->
            candidate.id to rowContextTokens(candidate, tree, params)
        }
        val contextStrings = merged.map { candidate ->
            contextByCandidate[candidate.id].orEmpty().joinToString("\u0001")
        }
        val distinctContexts = contextStrings.filter { it.isNotEmpty() }.distinct()
        val contextsDiffer = distinctContexts.size > 1
        val identities = merged.mapIndexed { index, candidate ->
            val tokens = contextByCandidate[candidate.id].orEmpty()
            if (tokens.isEmpty()) {
                identityKey(candidate)
            } else {
                "ctx\u0001${stableStructuralKey(candidate, params)}\u0001${contextStrings[index]}"
            }
        }
        // H7: reliability is per identity in the CURRENT candidate set. Two rows with the same
        // context (A/A/B) share one identity and must not be treated as reliably distinguishable;
        // after one is processed, the tracker reports ambiguity instead of skipping the duplicate
        // or clicking a different row.
        val identityCounts = identities.groupingBy { it }.eachCount()
        return merged.mapIndexed { index, candidate ->
            val tokens = contextByCandidate[candidate.id].orEmpty()
            val hasSemanticText = tokens.any { token ->
                token.startsWith("text:") || token.startsWith("desc:")
            }
            val identity = identities[index]
            val reliable = when {
                tokens.isEmpty() -> false
                (identityCounts[identity] ?: 0) > 1 -> false
                merged.size > 1 -> contextsDiffer && contextStrings[index].isNotEmpty()
                else -> hasSemanticText
            }
            MatchProfile(
                candidate = candidate,
                identity = identity,
                reliableContext = reliable,
                boundsKey = candidate.boundsText,
                hasStablePrimary = tokens.isNotEmpty(),
            )
        }
    }

    /**
     * H7 (fourth review): row identity uses ONLY a stable primary identifier from the same row -
     * the leftmost stable semantic text/description (normally the row title). It deliberately does
     * NOT include sibling viewIds/classes/hints or dynamic count nodes, so a count node appearing,
     * disappearing or changing (e.g. hidden count 0 → visible `fav_count=1`) cannot change the
     * row's identity. If no stable primary text exists, tokens are empty and [TargetTracker]
     * treats the row as unreliable (ambiguous collision stop instead of guessing/skipping).
     */
    private fun rowContextTokens(
        candidate: Candidate,
        treeCandidates: List<Candidate>,
        params: Params,
    ): List<String> {
        if (!candidate.hasBounds) return emptyList()
        val siblings = treeCandidates
            .filter { it.id != candidate.id && it.hasBounds && it.enabled && !matches(it, params) }
            .filter { sameRow(it, candidate) }
            .sortedWith(compareBy<Candidate>(
                { it.boundsLeft ?: Int.MAX_VALUE },
                { it.boundsTop ?: Int.MAX_VALUE },
                { it.id },
            ))
        // H7 (fifth review): only stable text/description can be the row's primary identifier.
        // hint/labelHint are accessibility-derived helpers and can change independently of the
        // item, so they must never become the row identity.
        val primary = siblings.firstNotNullOfOrNull { sibling ->
            sibling.text.trim().takeIf { isStableRowContextText(it) }?.let { "text:$it" }
                ?: sibling.description.trim().takeIf { isStableRowContextText(it) }?.let { "desc:$it" }
        }
        return listOfNotNull(primary)
    }

    /** H7: stable row identifiers exclude counts, times, prices and dynamic state labels. */
    private fun isStableRowContextText(raw: String): Boolean {
        val text = raw.trim()
        if (text.isEmpty()) return false
        return DYNAMIC_ROW_TEXT_PATTERNS.none { it.matches(text) }
    }

    private val DYNAMIC_ROW_TEXT_PATTERNS: List<Regex> = listOf(
        // Pure numbers / dates / times / prices / percentages / "99+".
        Regex("^[+\\-]?[\\d\\s.,:/\\\\%¥￥$€£]+$"),
        Regex("^\\d+(?:\\.\\d+)?\\s*(?:万|w|k|次|条|个|人|件|赞|收藏|评论|浏览|销量|粉丝|分钟前|小时前|天前|秒前|周前|min|h|m|s)?\\+?$", RegexOption.IGNORE_CASE),
        // Counts prefixed or suffixed with their unit ("12次收藏", "收藏 12", "已售 100 件").
        Regex("^(?:已售\\s*)?\\d+\\s*(?:次|条|个|人|件|赞|收藏|评论|浏览|销量|粉丝).*$"),
        Regex("^(?:收藏|赞|评论|浏览|销量|粉丝|已售)\\s*\\d+.*$"),
        // Relative or absolute day labels.
        Regex("^(?:刚刚|昨天|今天|前天)$"),
        Regex("^.*\\d+\\s*(?:秒|分钟|小时|天|周|个?月)前$"),
        // Common dynamic state labels.
        Regex("^(?:已关注|已收藏|已点赞|未关注|未收藏|已读|未读|已售罄|售罄|已下架|下架|已完成|进行中|已失效|失效)$"),
    )

    private fun sameRow(a: Candidate, b: Candidate): Boolean {
        if (!a.hasBounds || !b.hasBounds) return false
        val top = maxOf(a.boundsTop!!, b.boundsTop!!)
        val bottom = minOf(a.boundsBottom!!, b.boundsBottom!!)
        return bottom > top
    }

    /**
     * Merges overlapping matches that represent the SAME visual target (tree node vs OCR text,
     * nested same-label tree nodes, duplicate OCR boxes). Tree elements are preferred over OCR.
     */
    private fun mergedMatches(candidates: List<Candidate>, params: Params): List<Candidate> {
        val matching = candidates
            .filter { matches(it, params) }
            .sortedWith(compareBy<Candidate>(
                { it.boundsTop ?: Int.MAX_VALUE },
                { it.boundsLeft ?: Int.MAX_VALUE },
                { it.id },
            ))
        if (matching.isEmpty()) return emptyList()
        val merged = mutableListOf<Candidate>()
        for (candidate in matching) {
            val duplicateIndex = merged.indexOfFirst { existing ->
                isDuplicateTarget(existing, candidate)
            }
            if (duplicateIndex < 0) {
                merged += candidate
            } else {
                merged[duplicateIndex] = preferCandidate(merged[duplicateIndex], candidate)
            }
        }
        return merged.sortedWith(compareBy<Candidate>(
            { it.boundsTop ?: Int.MAX_VALUE },
            { it.boundsLeft ?: Int.MAX_VALUE },
            { it.id },
        ))
    }

    private fun isDuplicateTarget(a: Candidate, b: Candidate): Boolean {
        if (!overlaps(a, b) || !sameTargetSemantics(a, b)) return false
        if (a.source == "ocr" || b.source == "ocr") return true
        // Tree-tree duplicates are only parent/child or identical-bounds nodes (same label); two
        // overlapping sibling controls with distinct geometry stay separate targets.
        return boundsEqual(a, b) || containsBounds(a, b) || containsBounds(b, a)
    }

    private fun boundsEqual(a: Candidate, b: Candidate): Boolean =
        a.hasBounds && b.hasBounds &&
            a.boundsLeft == b.boundsLeft && a.boundsTop == b.boundsTop &&
            a.boundsRight == b.boundsRight && a.boundsBottom == b.boundsBottom

    private fun containsBounds(outer: Candidate, inner: Candidate): Boolean {
        if (!outer.hasBounds || !inner.hasBounds) return false
        return outer.boundsLeft!! <= inner.boundsLeft!! && outer.boundsTop!! <= inner.boundsTop!! &&
            outer.boundsRight!! >= inner.boundsRight!! && outer.boundsBottom!! >= inner.boundsBottom!!
    }

    private fun overlaps(a: Candidate, b: Candidate): Boolean {
        if (!a.hasBounds || !b.hasBounds) return false
        val left = maxOf(a.boundsLeft!!, b.boundsLeft!!)
        val top = maxOf(a.boundsTop!!, b.boundsTop!!)
        val right = minOf(a.boundsRight!!, b.boundsRight!!)
        val bottom = minOf(a.boundsBottom!!, b.boundsBottom!!)
        val w = right - left
        val h = bottom - top
        if (w <= 0 || h <= 0) return false
        val intersection = w.toLong() * h.toLong()
        val minArea = minOf(a.area, b.area).coerceAtLeast(1L)
        if (intersection * 2 >= minArea) return true
        fun containsCenter(outer: Candidate, inner: Candidate): Boolean {
            val cx = (inner.boundsLeft!! + inner.boundsRight!!) / 2
            val cy = (inner.boundsTop!! + inner.boundsBottom!!) / 2
            return cx in outer.boundsLeft!!..outer.boundsRight!! && cy in outer.boundsTop!!..outer.boundsBottom!!
        }
        return containsCenter(a, b) || containsCenter(b, a)
    }

    private fun sameTargetSemantics(a: Candidate, b: Candidate): Boolean {
        val aLabels = listOf(a.text, a.description, a.labelHint, a.hint).map { it.trim() }.filter { it.isNotEmpty() }
        val bLabels = listOf(b.text, b.description, b.labelHint, b.hint).map { it.trim() }.filter { it.isNotEmpty() }
        if (aLabels.isEmpty() && bLabels.isEmpty()) return true
        if (aLabels.any { it in bLabels }) return true
        // Same visual text on both elements is a duplicate even if one carries an extra description.
        val aText = a.text.trim()
        val bText = b.text.trim()
        return aText.isNotEmpty() && aText == bText
    }

    private fun preferCandidate(a: Candidate, b: Candidate): Candidate {
        val aOcr = a.source == "ocr"
        val bOcr = b.source == "ocr"
        if (aOcr != bOcr) return if (aOcr) b else a
        return if (a.area <= b.area) a else b
    }

    /**
     * Page-context result for repeat anchors. [ambiguous] tells the controller to stop
     * conservatively (e.g. multiple scroll containers whose content/navigation roles cannot be
     * reliably distinguished) instead of guessing which scrollable content to ignore.
     */
    data class PageContext(
        val key: String,
        val ambiguous: Boolean = false,
        /**
         * H1 (fifth review): elementId of the unique CONTENT scroll container in the CURRENT
         * snapshot. The repeat controller passes it to the synthetic scroll call so execution
         * targets the actual vertical content list instead of the first scrollable node (which
         * may be a horizontal tab bar). Null when no content container exists or context is
         * ambiguous/regular non-scroll.
         */
        val scrollTargetElementId: Int? = null,
    )

    /** Backwards-compatible key-only view; controller uses [pageContext] to see ambiguity too. */
    fun pageContextKey(candidates: List<Candidate>, params: Params): String =
        pageContext(candidates, params).key

    fun pageContext(candidates: List<Candidate>, params: Params): PageContext {
        if (params.action == ACTION_SCROLL) return scrollPageContext(candidates)
        return PageContext(regularPageContextKey(candidates, params))
    }

    /**
     * Page-context key for repeat anchors: all tree (non-OCR) elements EXCEPT selector-matching
     * controls and their same-row siblings, ignoring bounds/checked so list rows shifting up after
     * a delete keep the same page context while navigating to another page (non-row controls
     * changed) differs. Returns a non-blank string so empty pages still compare equal by package.
     */
    private fun regularPageContextKey(candidates: List<Candidate>, params: Params): String {
        val tree = candidates.filter { it.source != "ocr" }
        val matching = tree.filter { matches(it, params) }
        val excludedIds = mutableSetOf<Int>()
        matching.forEach { target ->
            excludedIds += target.id
            if (target.hasBounds) {
                tree.forEach { sibling ->
                    if (sibling.id != target.id && sameRow(sibling, target)) excludedIds += sibling.id
                }
            }
        }
        val remaining = tree.filter { it.id !in excludedIds }
        val packageName = remaining.firstOrNull { it.packageName.isNotBlank() }?.packageName
            ?: candidates.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty()
        val body = remaining.joinToString("\u0002") { element ->
            listOf(
                element.text.trim(),
                element.description.trim(),
                element.hint.trim(),
                element.labelHint.trim(),
                element.viewId.trim(),
                element.className.trim(),
                element.packageName.trim(),
                element.checkable.toString(),
                element.checked.toString(),
                element.clickable.toString(),
                element.longClickable.toString(),
                element.scrollable.toString(),
                element.editable.toString(),
                element.enabled.toString(),
            ).joinToString("\u0001")
        }
        return packageName + "|" + body
    }

    /**
     * H1 (fourth review) scroll page context: distinguishes content scroll containers (vertical
     * lists whose inner content/scroll position may change normally) from independent navigation
     * containers (short horizontal tab/navigation strips with checkable/multiple selectable children)
     * whose labels AND checked state stay in the page anchor. Content containers only contribute
     * stable structural attributes (never folded text/description/hint/labelHint); navigation
     * containers' descendants are kept as chrome. If container roles cannot be reliably classified
     * (unknown shape/content, nested scrollables, multiple content containers), returns
     * [PageContext.ambiguous] so the controller stops and returns to the model.
     */
    private fun scrollPageContext(candidates: List<Candidate>): PageContext {
        val tree = candidates.filter { it.source != "ocr" }
        val packageName = candidates.firstOrNull { it.packageName.isNotBlank() }?.packageName.orEmpty()
        val scrollables = tree.filter { it.scrollable && it.hasBounds }
        if (scrollables.isEmpty()) {
            return PageContext("scroll|$packageName|" + scrollBody(tree))
        }
        val screenTop = tree.mapNotNull { it.boundsTop }.minOrNull() ?: 0
        val screenBottom = tree.mapNotNull { it.boundsBottom }.maxOrNull() ?: 1
        val screenHeight = (screenBottom - screenTop).coerceAtLeast(1)
        val roles = scrollables.associate { container ->
            container.id to classifyScrollContainer(container, tree, screenTop, screenHeight)
        }
        val ambiguousKey = "scroll_ambiguous|$packageName"
        if (roles.values.any { it == ScrollContainerRole.UNKNOWN }) {
            return PageContext(ambiguousKey, ambiguous = true)
        }
        // Nested scrollables and multiple content lists cannot be attributed reliably.
        val nested = scrollables.any { a ->
            scrollables.any { b -> a.id != b.id && containsBounds(a, b) }
        }
        val contentContainers = scrollables.filter { roles[it.id] == ScrollContainerRole.CONTENT }
        if (nested || contentContainers.size != 1) {
            return PageContext(ambiguousKey, ambiguous = true)
        }
        val chrome = tree.filter { element ->
            if (element.scrollable) return@filter true
            if (!element.hasBounds) return@filter true
            // Only descendants of actual content containers are list content to ignore.
            // Navigation-container descendants remain in the chrome and keep labels + checked.
            contentContainers.none { container ->
                container.id != element.id && containsBounds(container, element)
            }
        }
        return PageContext(
            key = "scroll|$packageName|" + scrollBody(chrome),
            ambiguous = false,
            scrollTargetElementId = contentContainers.single().id,
        )
    }

    private enum class ScrollContainerRole { CONTENT, NAVIGATION, UNKNOWN }

    private fun classifyScrollContainer(
        container: Candidate,
        tree: List<Candidate>,
        screenTop: Int,
        screenHeight: Int,
    ): ScrollContainerRole {
        val descendants = tree.filter {
            it.id != container.id && !it.scrollable && it.hasBounds && containsBounds(container, it)
        }
        if (descendants.isEmpty()) return ScrollContainerRole.UNKNOWN
        val checkable = descendants.filter { it.checkable }
        val clickable = descendants.filter { it.clickable }
        val sameRowCheckables = checkable.size >= 2 &&
            checkable.all { sameRow(checkable.first(), it) } &&
            centerSpreadX(checkable) > centerSpreadY(checkable)
        val top = container.boundsTop ?: screenTop
        val bottom = container.boundsBottom ?: screenTop
        val height = (bottom - top).coerceAtLeast(0)
        val short = height <= screenHeight * 0.25
        val nearEdge = (top - screenTop) <= screenHeight * 0.25 ||
            ((screenTop + screenHeight) - bottom) <= screenHeight * 0.25
        val horizontalSelectable = short && nearEdge &&
            rowGroupCount(descendants) == 1 &&
            clickable.size >= 2 &&
            centerSpreadX(descendants) > centerSpreadY(descendants)
        if (sameRowCheckables || horizontalSelectable) return ScrollContainerRole.NAVIGATION
        if (rowGroupCount(descendants) >= 2 || height >= screenHeight * 0.35) {
            return ScrollContainerRole.CONTENT
        }
        return ScrollContainerRole.UNKNOWN
    }

    private fun rowGroupCount(elements: List<Candidate>): Int {
        val rows = mutableListOf<Pair<Int, Int>>()
        elements.sortedBy { centerY(it) }.forEach { element ->
            val cy = centerY(element)
            val index = rows.indexOfFirst { cy in it.first..it.second }
            if (index >= 0) {
                rows[index] = minOf(rows[index].first, element.boundsTop ?: cy) to
                    maxOf(rows[index].second, element.boundsBottom ?: cy)
            } else {
                rows += (element.boundsTop ?: cy) to (element.boundsBottom ?: cy)
            }
        }
        return rows.size
    }

    private fun centerY(candidate: Candidate): Int =
        ((candidate.boundsTop ?: 0) + (candidate.boundsBottom ?: 0)) / 2

    private fun centerX(candidate: Candidate): Int =
        ((candidate.boundsLeft ?: 0) + (candidate.boundsRight ?: 0)) / 2

    private fun centerSpreadX(elements: List<Candidate>): Int =
        (elements.maxOfOrNull { centerX(it) } ?: 0) - (elements.minOfOrNull { centerX(it) } ?: 0)

    private fun centerSpreadY(elements: List<Candidate>): Int =
        (elements.maxOfOrNull { centerY(it) } ?: 0) - (elements.minOfOrNull { centerY(it) } ?: 0)

    private fun scrollBody(elements: List<Candidate>): String =
        elements.joinToString("\u0002") { element ->
            // H1: a scrollable container's own text/description/hint/labelHint can be folded from
            // its first visible child, so containers only contribute stable structure. All page
            // chrome (outside content containers, including navigation tabs) keeps labels and
            // state (checked) so same-Activity page switches are detected.
            if (element.scrollable) {
                listOf(
                    "c",
                    element.viewId.trim(),
                    element.className.trim(),
                    element.packageName.trim(),
                    element.checkable.toString(),
                    element.clickable.toString(),
                    element.longClickable.toString(),
                    element.scrollable.toString(),
                    element.editable.toString(),
                    element.enabled.toString(),
                ).joinToString("\u0001")
            } else {
                listOf(
                    "e",
                    element.text.trim(),
                    element.description.trim(),
                    element.hint.trim(),
                    element.labelHint.trim(),
                    element.viewId.trim(),
                    element.className.trim(),
                    element.packageName.trim(),
                    element.checkable.toString(),
                    element.checked.toString(),
                    element.clickable.toString(),
                    element.longClickable.toString(),
                    element.scrollable.toString(),
                    element.editable.toString(),
                    element.enabled.toString(),
                ).joinToString("\u0001")
            }
        }

    /** Human target label used in summaries: `tap「删除」`, `set_toggle[switch]`, `scroll down`. */
    fun targetLabel(params: Params): String {
        if (params.action == ACTION_SCROLL) return "scroll ${params.direction ?: "down"}"
        val text = params.text?.trim()?.takeIf { it.isNotEmpty() }
            ?: params.description?.trim()?.takeIf { it.isNotEmpty() }
        val suffix = when {
            text != null -> "「${text.take(20)}」"
            !params.resourceId.isNullOrBlank() -> {
                val tail = params.resourceId.substringAfterLast('/').ifBlank { params.resourceId }
                "[${tail.take(24)}]"
            }
            else -> ""
        }
        return "${params.action}$suffix"
    }

    fun prefix(params: Params): String = "$TOOL_NAME ${targetLabel(params)}"

    private fun summaryPrefix(params: Params): String =
        if (params.action == ACTION_SCROLL) "${prefix(params)} " else prefix(params)

    fun summaryReached(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次"

    fun summaryBudgetStop(params: Params, completed: Int, maxActions: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：达到单任务动作预算上限（$maxActions）"

    fun summaryNoMoreTarget(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：$STOP_NO_TARGET"

    fun summaryTargetNotCheckable(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：$STOP_TARGET_NOT_CHECKABLE"

    fun summaryTargetAmbiguous(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：无法可靠区分剩余目标，请重新观察"

    fun summaryReadbackFailed(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：动作已派发但无法回读界面，请重新观察"

    fun summaryPageChangedBefore(params: Params, round: Int, completed: Int): String =
        "${summaryPrefix(params)}第 $round/${params.count} 次停止：界面已切换（应用/窗口/页面变化，已完成 $completed 次）"

    fun summaryPageChangedAfter(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：界面已切换（应用/窗口/页面变化）"

    fun summaryScrollContextAmbiguous(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次后停止：$STOP_SCROLL_CONTEXT_AMBIGUOUS"

    fun summaryScrollUnchanged(params: Params, completed: Int): String =
        "${summaryPrefix(params)}完成 $completed/${params.count} 次（页面未变化，已停止）"

    fun summaryActionFailed(params: Params, round: Int, completed: Int): String =
        "${summaryPrefix(params)}第 $round/${params.count} 次停止：动作失败（已完成 $completed 次）"

    fun summarySnapshotError(params: Params, round: Int, completed: Int): String =
        "${summaryPrefix(params)}第 $round/${params.count} 次停止：无法读取界面（已完成 $completed 次）"

    fun stepSummary(params: Params, round: Int, innerActionSummary: String): String =
        "${prefix(params)} $round/${params.count}：$innerActionSummary"

    private fun stringValue(args: JsonObject, key: String): String? =
        (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun integralValue(element: kotlinx.serialization.json.JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val raw = primitive.contentOrNull ?: return null
        raw.toIntOrNull()?.let { return it }
        val double = raw.toDoubleOrNull() ?: return null
        if (!double.isFinite() || double != kotlin.math.floor(double)) return null
        if (double < Int.MIN_VALUE || double > Int.MAX_VALUE) return null
        return double.toInt()
    }
}
