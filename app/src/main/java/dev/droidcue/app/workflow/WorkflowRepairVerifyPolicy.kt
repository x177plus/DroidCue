package dev.droidcue.app.workflow

import dev.droidcue.app.accessibility.ElementTargetResolver
import dev.droidcue.app.accessibility.InputActionPolicy
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.VisibleTextMatcher
import dev.droidcue.app.agent.WorkflowRepairRequest
import dev.droidcue.app.agent.WorkflowRepairVerification
import dev.droidcue.app.agent.WorkflowRepairVerifyContext
import dev.droidcue.app.data.Feature
import dev.droidcue.app.data.Selector
import dev.droidcue.app.data.WorkflowStep
import dev.droidcue.app.safety.ScreenAccessPolicy
import dev.droidcue.app.safety.SecureScreenState
import dev.droidcue.app.safety.WorkflowRepairIntentPolicy
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Shared pure feature matcher (tree first, OCR fallback supplied by the host). */
object WorkflowFeatureMatcher {
    fun matches(snapshot: UiSnapshot, feature: Feature): Boolean = when (feature.type) {
        "checked" -> {
            val selector = feature.selector ?: feature.text?.let { Selector(text = it) }
            snapshot.find(selector)?.checked == true
        }
        "element_exists" ->
            snapshot.find(feature.selector ?: feature.text?.let { Selector(text = it) }) != null
        else -> snapshot.containsText(feature.text ?: feature.selector?.text)
    }
}

/**
 * Pure production verifier for FR-W16 repair readback (H1/H2/H3/H11):
 * - package/window context of the original step is enforced in every verification mode;
 * - set_toggle with expect verifies BOTH the switch state and the explicit feature;
 * - finish evidence must be visible on the fresh screen AND backed by a real repair dispatch /
 *   original dispatch and be new after repair or related to the target and changed page;
 * - wait_for conditions may be satisfied naturally without an action.
 */
object WorkflowRepairVerifyPolicy {
    suspend fun verify(
        step: WorkflowStep,
        failure: RepairableFailureKind,
        snapshot: UiSnapshot,
        evidence: String?,
        explicitOnly: Boolean,
        context: WorkflowRepairVerifyContext,
        ocrEnrich: (suspend (UiSnapshot) -> UiSnapshot?)? = null,
    ): WorkflowRepairVerification {
        // H-05: explicit safety blocks always win over package/stale/verification logic.
        if (snapshot.secureState == SecureScreenState.SECURE_BLOCKED || snapshot.secureBlocked) {
            return WorkflowRepairVerification(
                false,
                "当前页面禁止截屏（FLAG_SECURE），自动化 AI 修复已停止并交给你处理",
                blockedCode = "secure_blocked",
            )
        }
        if (snapshot.hasSensitiveField) {
            return WorkflowRepairVerification(
                false,
                "回读页面包含密码或验证码输入框，校验未通过",
                blockedCode = "password_field",
            )
        }
        if (snapshot.sensitiveScanIncomplete) {
            return WorkflowRepairVerification(
                false,
                "回读页面敏感字段扫描不完整，校验未通过",
                blockedCode = "sensitive_scan_incomplete",
            )
        }
        // DroidCue's own UI is allowed for readback (secret controls are filtered from snapshots).
        ScreenAccessPolicy.systemDialogPackage(snapshot.packageName, snapshot.windowPackages)?.let { pkg ->
            return WorkflowRepairVerification(
                false,
                "当前是系统权限/安装确认弹窗（$pkg），校验未通过",
                blockedCode = "needs_user",
            )
        }
        val request = context.request
        val baselinePackage = context.baselineSnapshot?.packageName.orEmpty()
        val expectedPackage = step.packageName?.trim().orEmpty()
        if (expectedPackage.isNotEmpty() && snapshot.packageName != expectedPackage) {
            // H2: a step bound to app A is never satisfied in another app, even when the other app
            // shows a same-named control after an arbitrary launch_app/open_url.
            return WorkflowRepairVerification(
                false,
                "当前前台不是期望的 $expectedPackage（实际：${snapshot.packageName.ifBlank { "未知" }}）",
            )
        }
        // H-03: distinguish recovery to the step's declared original package (e.g. wrong foreground
        // B -> launch A) from an undeclared business cross-app jump. Recovery requires a successful
        // navigation action back to the declared package and valid fresh window context.
        if (baselinePackage.isNotBlank() && snapshot.packageName.isNotBlank() &&
            snapshot.packageName != baselinePackage
        ) {
            val declared = declaredDestinationPackage(step)
            val recoveringToDeclared = expectedPackage.isNotEmpty() &&
                snapshot.packageName == expectedPackage &&
                (context.actions.any { fact ->
                    fact.succeeded && fact.tool == "launch_app" &&
                        fact.navigationPackage == expectedPackage
                } || expectedPackage in context.successfulNavigationPackages)
            if (!recoveringToDeclared) {
                if (declared == null || declared != snapshot.packageName) {
                    return WorkflowRepairVerification(
                        false,
                        "原步骤未声明跨应用目的地 ${snapshot.packageName}，不能以跨包页面作为修复证据",
                    )
                }
                val navProven = context.actions.any { fact ->
                    fact.succeeded && (
                        (fact.tool == "launch_app" && fact.navigationPackage == snapshot.packageName) ||
                            fact.tool == "open_url"
                        )
                } || context.openedUrl
                if (!navProven) {
                    return WorkflowRepairVerification(false, "跨应用页面缺少成功导航动作的证明，校验未通过")
                }
            }
        }
        if (expectedPackage.isNotEmpty() && snapshot.packageName == expectedPackage &&
            snapshot.windowPackages.isNotEmpty() && expectedPackage !in snapshot.windowPackages
        ) {
            return WorkflowRepairVerification(
                false,
                "当前窗口上下文不包含期望的 $expectedPackage，校验未通过",
            )
        }

        suspend fun featureMatches(feature: Feature): Boolean {
            if (WorkflowFeatureMatcher.matches(snapshot, feature)) return true
            if (feature.type == "checked") return false
            val enriched = safeEnrich(snapshot, ocrEnrich) ?: return false
            return WorkflowFeatureMatcher.matches(enriched, feature)
        }

        val requiresAction = WorkflowRepairIntentPolicy.requiresVerifiedDispatch(step) && !request.failureDispatched
        val relevantActions = relevantDispatchedActions(step, snapshot, context)
        val hasRelevantAction = relevantActions.isNotEmpty()

        // H1/高危4/B-02: an original type step must prove the field actually holds the ORIGINAL
        // text AND that it is the same receiver (window + form context + bounds + attributes), never
        // another window/form field or any whole-page editable containing the expected text.
        fun sameInputReceiver(
            original: dev.droidcue.app.accessibility.ElementTargetSpec,
            element: dev.droidcue.app.accessibility.ScreenElement,
        ): Boolean {
            val actual = ElementTargetResolver.specOf(element).let {
                if (it.windowIdentity.isBlank() && snapshot.windowIdentity.isNotBlank()) {
                    it.copy(windowIdentity = snapshot.windowIdentity)
                } else {
                    it
                }
            }
            val wanted = if (original.windowIdentity.isBlank() && snapshot.windowIdentity.isNotBlank()) {
                original.copy(windowIdentity = snapshot.windowIdentity)
            } else {
                original
            }
            return InputActionPolicy.inputReceiverMatches(wanted, actual)
        }

        // H-02①/B-02: read back ONLY the exact original/authorized input receiver's stable identity
        // in the SAME window, never any editable field elsewhere on the page; exact text equality
        // (leading/trailing whitespace is meaningful, no trim).
        fun inputReadbackOk(): WorkflowRepairVerification? {
            if (step.type != "type" || step.text.isNullOrEmpty()) return null
            val actionInput = context.actions.lastOrNull {
                it.succeeded && it.dispatched && !it.noOp && it.tool == "type" && it.inputTarget != null
            }?.inputTarget
            val receiverTarget = actionInput ?: context.request.sceneInputTarget
                ?: return WorkflowRepairVerification(
                    false,
                    "输入步骤缺少原输入接收者身份，无法确认回读对象",
                )
            val expectedWindow = receiverTarget.windowIdentity.trim()
                .ifBlank { if (actionInput == null) context.request.sceneWindowIdentity.trim() else "" }
            if (expectedWindow.isNotEmpty()) {
                if (snapshot.windowIdentity.isBlank() || snapshot.windowIdentity != expectedWindow) {
                    return WorkflowRepairVerification(
                        false,
                        "输入回读窗口与原输入接收者不一致，输入回读校验未通过",
                    )
                }
            } else if (actionInput != null && snapshot.windowIdentity.isNotBlank()) {
                return WorkflowRepairVerification(
                    false,
                    "原输入接收者缺少窗口身份，输入回读校验未通过",
                )
            }
            val receiver: dev.droidcue.app.accessibility.ScreenElement? = snapshot.elements
                .filter { it.source != "ocr" && it.editable }
                .filter { sameInputReceiver(receiverTarget, it) }
                .singleOrNull()
            if (receiver == null) {
                return WorkflowRepairVerification(
                    false,
                    "未找到原输入接收者或无法唯一确认，输入回读校验未通过",
                )
            }
            val expectedPkg = step.packageName?.trim().orEmpty()
                .ifBlank { context.request.scenePackage.trim() }
            if (expectedPkg.isNotEmpty() && receiver.packageName.isNotBlank() &&
                receiver.packageName != expectedPkg
            ) {
                return WorkflowRepairVerification(
                    false,
                    "原输入接收者不属于期望应用 $expectedPkg，输入回读校验未通过",
                )
            }
            // H-02/H-03: input readback uses the ORIGINAL untrimmed node text (production snapshot
            // preserves it separately from display/search normalization), with the same strict
            // equality rule as the direct service readback (no trim).
            val readbackText = receiver.inputRawText ?: receiver.text
            return if (InputActionPolicy.inputTextEquals(readbackText, step.text)) null else WorkflowRepairVerification(
                false,
                "原输入接收者回读内容与原步骤文本不一致，不能视为已修复（期望「${step.text.take(30)}」）",
            )
        }

        when (WorkflowFallbackPolicy.verificationMode(step, failure)) {
            RepairVerificationMode.EXPLICIT_FEATURE -> {
                val feature = (if (step.type == "wait_for") step.expect ?: step.precondition else step.expect)
                    ?: return WorkflowRepairVerification(false, "缺少后置校验特征")
                if (step.type == "wait_for") {
                    // H1: wait_for is an independently verifiable condition and may be satisfied
                    // naturally (zero repair actions allowed).
                    val ok = featureMatches(feature)
                    return WorkflowRepairVerification(
                        ok,
                        if (ok) "后置校验通过：${feature.display}（前台 ${snapshot.packageName}）"
                        else "后置校验未满足：${feature.display}",
                    )
                }
                if (requiresAction && !hasRelevantAction) {
                    return WorkflowRepairVerification(
                        false,
                        "失败步骤尚未执行与原目标/参数匹配的修复动作，不能仅凭界面特征视为已修复",
                    )
                }
                inputReadbackOk()?.let { return it }
                val ok = featureMatches(feature)
                if (!ok) return WorkflowRepairVerification(false, "后置校验未满足：${feature.display}")
                // H-02④/H-03: a persistent feature that already existed before repair cannot pass
                // just because unrelated content (ad/timer/loading) changed. Require either the
                // feature itself to appear after repair or a direct state change of the original
                // target. A cross-app/window baseline difference (B→A recovery) is never accepted
                // as "page changed" for a non-navigation step unless the baseline was refreshed in
                // A before the repair action.
                val baseline = context.baselineSnapshot
                if (baseline != null) {
                    val isNavigationStep = step.type == "launch_app" || step.type == "open_url"
                    if (!isNavigationStep &&
                        (baseline.packageName != snapshot.packageName ||
                            (baseline.windowIdentity.isNotBlank() && snapshot.windowIdentity.isNotBlank() &&
                                baseline.windowIdentity != snapshot.windowIdentity))
                    ) {
                        return WorkflowRepairVerification(
                            false,
                            "基线来自其他应用或窗口，无法证明原应用内目标发生了预期变化，不能视为已修复",
                        )
                    }
                    val baselineHasFeature = featureMatchesIn(baseline, feature)
                    val pageChanged = baseline.fingerprint != snapshot.fingerprint ||
                        baseline.pageText != snapshot.pageText ||
                        baseline.packageName != snapshot.packageName ||
                        baseline.windowIdentity != snapshot.windowIdentity
                    val sameContext = baseline.packageName == snapshot.packageName &&
                        baseline.windowIdentity == snapshot.windowIdentity
                    if (baselineHasFeature && sameContext && !targetStateChanged(step, baseline, snapshot)) {
                        return WorkflowRepairVerification(
                            false,
                            "后置特征在修复前已存在且原目标状态未发生预期变化，不能证明对应修复动作生效",
                        )
                    }
                    if (!pageChanged) {
                        return WorkflowRepairVerification(
                            false,
                            "页面未发生变化，不能证明对应修复动作生效",
                        )
                    }
                }
                return WorkflowRepairVerification(
                    true,
                    "后置校验通过：${feature.display}（前台 ${snapshot.packageName}）",
                )
            }
            RepairVerificationMode.TOGGLE_STATE,
            RepairVerificationMode.TOGGLE_AND_FEATURE -> {
                if (requiresAction && !hasRelevantAction) {
                    return WorkflowRepairVerification(
                        false,
                        "失败步骤尚未执行与原目标/参数匹配的修复动作，不能仅凭开关状态视为已修复",
                    )
                }
                if (relevantActions.isNotEmpty() && relevantActions.none { fact ->
                        fact.tool == "set_toggle" && (step.value == null || fact.args.vBool("value") == step.value)
                    }
                ) {
                    return WorkflowRepairVerification(
                        false,
                        "修复动作不是带原目标值的 set_toggle，不能证明开关已被设置到目标状态",
                    )
                }
                val selector = step.target
                    ?: return WorkflowRepairVerification(false, "开关步骤缺少目标选择器")
                val expected = step.value == true
                val element = snapshot.find(selector)
                    ?.takeIf { it.checkable && it.source != "ocr" }
                if (element == null) {
                    return WorkflowRepairVerification(
                        false,
                        "开关目标不存在或已不可切换（期望${if (expected) "开启" else "关闭"}）",
                    )
                }
                if (element.checked != expected) {
                    return WorkflowRepairVerification(
                        false,
                        "开关目标状态未满足（期望${if (expected) "开启" else "关闭"}，实际${if (element.checked) "开启" else "关闭"}）",
                    )
                }
                if (WorkflowFallbackPolicy.verificationMode(step, failure) == RepairVerificationMode.TOGGLE_AND_FEATURE) {
                    val feature = step.expect
                        ?: return WorkflowRepairVerification(false, "缺少后置校验特征")
                    if (!featureMatches(feature)) {
                        return WorkflowRepairVerification(false, "后置校验未满足：${feature.display}")
                    }
                    val baseline = context.baselineSnapshot
                    val sameContext = baseline != null &&
                        baseline.packageName == snapshot.packageName &&
                        baseline.windowIdentity == snapshot.windowIdentity
                    if (baseline != null && sameContext && featureMatchesIn(baseline, feature)) {
                        val targetStateChanged = targetStateChanged(step, baseline, snapshot) ||
                            baseline.find(selector)?.checked != element.checked
                        if (!targetStateChanged) {
                            return WorkflowRepairVerification(
                                false,
                                "后置特征在修复前已存在且开关状态未发生预期变化，不能证明修复生效",
                            )
                        }
                    }
                    return WorkflowRepairVerification(
                        true,
                        "开关目标状态已确认：${if (expected) "开启" else "关闭"}；后置校验通过：${feature.display}",
                    )
                }
                return WorkflowRepairVerification(
                    true,
                    "开关目标状态已确认：${if (expected) "开启" else "关闭"}",
                )
            }
            RepairVerificationMode.EVIDENCE_READBACK -> {
                if (explicitOnly) {
                    return WorkflowRepairVerification(
                        false,
                        "原步骤无可自动判定的后置特征，需在 finish 时提供当前界面可见证据",
                    )
                }
                if (requiresAction && !hasRelevantAction) {
                    return WorkflowRepairVerification(
                        false,
                        "失败步骤尚未执行与原目标/参数匹配的修复动作，不能以任意新增界面文字视为已修复",
                    )
                }
                inputReadbackOk()?.let { return it }
                val clean = evidence?.trim().orEmpty()
                if (clean.isBlank()) {
                    return WorkflowRepairVerification(false, "finish 未提供当前界面可见证据 evidence")
                }
                var matchContexts = evidenceMatchContexts(snapshot, clean)
                if (matchContexts.isEmpty()) {
                    val enriched = safeEnrich(snapshot, ocrEnrich)
                    if (enriched != null) matchContexts = evidenceMatchContexts(enriched, clean)
                }
                if (matchContexts.isEmpty()) {
                    return WorkflowRepairVerification(false, "回读界面中未找到 evidence「${clean.take(40)}」")
                }
                val baseline = context.baselineSnapshot
                val isNavigationStep = step.type == "launch_app" || step.type == "open_url"
                if (baseline != null && !isNavigationStep &&
                    (baseline.packageName != snapshot.packageName ||
                        (baseline.windowIdentity.isNotBlank() && snapshot.windowIdentity.isNotBlank() &&
                            baseline.windowIdentity != snapshot.windowIdentity))
                ) {
                    return WorkflowRepairVerification(
                        false,
                        "基线来自其他应用或窗口，无法证明原应用内目标发生了预期变化，不能视为已修复",
                    )
                }
                val baselineVisible = baseline != null && (
                    evidenceVisible(baseline, clean) ||
                        safeEnrich(baseline, ocrEnrich)?.let { evidenceVisible(it, clean) } == true
                    )
                val appearedAfterRepair = baseline != null && !baselineVisible
                val pageChanged = baseline != null && (
                    baseline.fingerprint != snapshot.fingerprint ||
                        baseline.pageText != snapshot.pageText ||
                        baseline.packageName != snapshot.packageName ||
                        baseline.windowIdentity != snapshot.windowIdentity
                    )
                if (!appearedAfterRepair || !pageChanged) {
                    return WorkflowRepairVerification(
                        false,
                        "回读证据在修复前已存在或页面未变化，不能证明修复成功",
                    )
                }
                // H-02/H-03 (round 8): success/failure semantics are checked against the COMPLETE
                // label/page context of every match, never a truncated line, so a following
                // negative result ("Send successful:\nfalse") cannot be cut off.
                if (!relatedToTarget(step, clean) || matchContexts.none { relatedToTarget(step, it) }) {
                    return WorkflowRepairVerification(
                        false,
                        "回读证据与失败步骤目标无关或缺少成功结果语义，不能证明修复成功",
                    )
                }
                if (evidenceLooksLikeFailure(clean) || matchContexts.any { evidenceLooksLikeFailure(it) }) {
                    return WorkflowRepairVerification(
                        false,
                        "回读证据包含失败/否定语义，不能证明修复成功",
                    )
                }
                if (!hasRelevantAction && !request.failureDispatched) {
                    return WorkflowRepairVerification(
                        false,
                        "回读证据缺少与原目标/参数匹配的修复动作，不能证明修复成功",
                    )
                }
                return WorkflowRepairVerification(true, "回读证据已确认：${clean.take(60)}")
            }
        }
    }

    /** H1/高危4: actions that can actually prove the failed step was repaired. */
    private fun relevantDispatchedActions(
        step: WorkflowStep,
        snapshot: UiSnapshot,
        context: WorkflowRepairVerifyContext,
    ): List<dev.droidcue.app.agent.WorkflowRepairActionFact> {
        val expectedPackage = step.packageName?.trim().orEmpty()
        return context.actions.filter { fact ->
            if (!fact.succeeded || !fact.dispatched || fact.noOp || !fact.targetAuthorized) return@filter false
            if (!WorkflowRepairIntentPolicy.toolMatchesOriginal(step, fact.tool)) return@filter false
            if (fact.tool !in setOf("launch_app", "open_url") &&
                expectedPackage.isNotEmpty() && fact.packageName.isNotBlank() &&
                fact.packageName != expectedPackage
            ) {
                return@filter false
            }
            argsMatchOriginal(step, fact.args)
        }
    }

    private fun argsMatchOriginal(step: WorkflowStep, args: JsonObject): Boolean {
        fun str(name: String): String? = args.vStr(name)?.trim()
        fun bool(name: String): Boolean? = args.vBool(name)
        fun num(name: String): Double? = args.vNum(name)
        return when (step.type) {
            "type" -> step.text.isNullOrEmpty() || args.vStr("text") == step.text
            "set_toggle" -> step.value == null || bool("value") == step.value
            "press_key" -> step.key == null || str("key")?.equals(step.key, ignoreCase = true) == true
            "scroll" -> step.direction == null || str("direction")?.equals(step.direction, ignoreCase = true) == true
            "swipe" -> {
                if (step.direction == null) true
                else {
                    val x1 = num("x1") ?: return false
                    val y1 = num("y1") ?: return false
                    val x2 = num("x2") ?: return false
                    val y2 = num("y2") ?: return false
                    dev.droidcue.app.record.RecordedStepBuilder.swipeDirection(x1, y1, x2, y2)
                        ?.equals(step.direction, ignoreCase = true) == true
                }
            }
            "launch_app" -> step.packageName.isNullOrBlank() || str("package") == step.packageName
            "open_url" -> step.url.isNullOrBlank() || str("url") == step.url
            else -> true
        }
    }

    private fun declaredDestinationPackage(step: WorkflowStep): String? {
        step.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { if (step.type == "launch_app") return it }
        if (step.type == "open_url") {
            val url = step.url.orEmpty()
            val packageQuery = Regex("[?&](?:package|id)=([A-Za-z0-9_.]+)").find(url)?.groupValues?.getOrNull(1)
            if (!packageQuery.isNullOrBlank()) return packageQuery
            step.packageName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return null
    }

    private fun featureMatchesIn(snapshot: UiSnapshot, feature: Feature): Boolean {
        if (feature.type == "checked") return WorkflowFeatureMatcher.matches(snapshot, feature)
        return WorkflowFeatureMatcher.matches(snapshot, feature)
    }

    private fun JsonObject.vStr(name: String): String? =
        (this[name] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.vBool(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.let { it.contentOrNull?.toBooleanStrictOrNull() }

    private fun JsonObject.vNum(name: String): Double? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

    private suspend fun safeEnrich(snapshot: UiSnapshot, ocrEnrich: (suspend (UiSnapshot) -> UiSnapshot?)?): UiSnapshot? {
        if (ocrEnrich == null || snapshot.screenshotBase64.isNullOrBlank()) return null
        return try {
            ocrEnrich(snapshot)
        } catch (_: Exception) {
            null
        }
    }

    private fun normalize(text: String?): String =
        text.orEmpty().replace(Regex("\\s+"), " ").trim()

    private val resultSeparatorSuffix = Regex("[:：=＝\\-—,，、;；/|]$")

    private fun endsWithResultSeparator(text: String): Boolean =
        resultSeparatorSuffix.containsMatchIn(text.trim())

    /**
     * H-02/H-03 (round 9): the immediate non-empty result value following a separator-ending
     * result label. A different visible label of the same element wins when it carries the value
     * (e.g. description matched while text is the value); otherwise the next adjacent non-empty
     * control in production order (pageText lines follow snapshot.elements order).
     */
    private fun adjacentResultValue(
        snapshot: UiSnapshot,
        element: ScreenElement,
        elementIndex: Int,
        matchedField: String,
    ): String? {
        val label = element.label.trim()
        if (label.isNotEmpty() && element.text != matchedField && normalize(label) != normalize(matchedField)) {
            return label
        }
        for (i in elementIndex + 1 until snapshot.elements.size) {
            val next = snapshot.elements[i].label.trim()
            if (next.isNotEmpty()) return next
        }
        return null
    }

    /**
     * H-02/H-03 (rounds 8/9): every complete original label/page context in which [evidence] is
     * visible. Element fields are kept whole so matching one line of a multi-line label never
     * truncates a result negation on a following line of the SAME label
     * ("Send successful:\nfalse"). A result label ending with a separator (":", "：", "=", ...)
     * also keeps its immediately adjacent non-empty result value from the next control, so
     * adjacent controls forming an explicit negative result ("Send successful:" + "false") are
     * checked as one result context without pulling in unrelated page regions. Complete-result
     * evidence assembled from adjacent controls ("Send successful: true") matches as well.
     * Page-text-only snapshots fall back conservatively to the complete page text block.
     */
    fun evidenceMatchContexts(snapshot: UiSnapshot, evidence: String): List<String> {
        val clean = normalize(evidence)
        if (clean.isEmpty()) return emptyList()
        val contexts = mutableListOf<String>()
        for ((index, element) in snapshot.elements.withIndex()) {
            val fields = listOf(element.text, element.description, element.hint, element.labelHint, element.label)
                .filter { it.isNotEmpty() }
                .distinct()
            // N-03: every text field on the SAME element participates in the result context
            // (text/description/hint/labelHint), not just the label-preferred pageText field.
            val sameElementFields = listOf(element.text, element.description, element.hint, element.labelHint)
                .filter { it.isNotBlank() }
                .distinct()
            var matchedInElement = false
            for (raw in fields) {
                if (matchedInElement) break
                val lines = raw.lines()
                val nonBlank = lines.withIndex().filter { it.value.isNotBlank() }
                val wholeMatch = normalize(raw) == clean
                val lineMatch = nonBlank.lastOrNull { normalize(it.value) == clean }
                val others = (listOf(raw) + sameElementFields.filter { it != raw }).distinct()
                val combinedSameElement = others.joinToString("\n")
                val combinedMatch = others.size > 1 && normalize(combinedSameElement) == clean
                if (wholeMatch || lineMatch != null || combinedMatch) {
                    val matchedLineIsLast = lineMatch != null && nonBlank.lastOrNull()?.index == lineMatch.index
                    val adjacentStatus = VisibleTextMatcher.adjacentResultStatusValue(snapshot.elements, element, index)
                    val adjacent = when {
                        endsWithResultSeparator(clean) && (wholeMatch || matchedLineIsLast) ->
                            adjacentResultValue(snapshot, element, index, raw)
                        // H19-08: a success title without a trailing separator must also include
                        // its directly adjacent boolean/Chinese-or-English negation value.
                        wholeMatch || matchedLineIsLast || combinedMatch ->
                            adjacentStatus
                        else -> null
                    }
                    // H-02/H-03 (round 10): when a separator-ending title already has its adjacent
                    // result value, only the complete result is a match context; the bare title must
                    // not remain as a separate affirmative context that bypasses a negative value.
                    if (adjacent != null) contexts += "$raw\n$adjacent" else contexts += raw
                    // M-1 residual: when the matched title is a line inside a multi-line/field
                    // element (or normalized wholeMatch still contains line breaks), pair the
                    // matched line itself with the directly adjacent standalone result value so a
                    // secondary description line cannot hide an adjacent negative value.
                    if (adjacentStatus != null) {
                        val anchors = when {
                            lineMatch != null -> listOf(lineMatch.value.trim())
                            raw.contains('\n') ->
                                nonBlank.map { it.value.trim() }.filter { it.isNotEmpty() }.distinct()
                            else -> emptyList()
                        }
                        anchors.forEach { anchor -> contexts += "$anchor\n$adjacentStatus" }
                    }
                    // N-03: pair the matched field with every other field of the same element and
                    // with the full element context, so secondary description/hint negation is
                    // always checked by the caller's failure-semantics pass.
                    sameElementFields.filter { it != raw }.forEach { other ->
                        contexts += "$raw\n$other"
                    }
                    if (sameElementFields.size > 1) {
                        contexts += (listOf(raw) + sameElementFields.filter { it != raw }).distinct()
                            .joinToString("\n")
                    }
                    matchedInElement = true
                    continue
                }
                // Complete-result evidence assembled from two fields/controls:
                // "Send successful:" + "true" matches the normalized full result.
                val lastLine = nonBlank.lastOrNull()?.value ?: continue
                if (endsWithResultSeparator(normalize(lastLine))) {
                    adjacentResultValue(snapshot, element, index, raw)?.let { value ->
                        val combined = "$raw\n$value"
                        if (normalize(combined) == clean) contexts += combined
                    }
                    sameElementFields.filter { it != raw }.forEach { other ->
                        val combined = "$raw\n$other"
                        if (normalize(combined) == clean) contexts += combined
                    }
                }
            }
        }
        if (contexts.isNotEmpty()) return contexts.distinct()
        val page = snapshot.pageText
        if (page.isNotEmpty()) {
            val lines = page.lines()
            val wholeMatch = normalize(page) == clean
            val matchedLineIndexes = lines.withIndex()
                .filter { it.value.isNotBlank() && normalize(it.value) == clean }
                .map { it.index }
            if (wholeMatch || matchedLineIndexes.isNotEmpty()) {
                if (wholeMatch) contexts += page
                matchedLineIndexes.forEach { index ->
                    val hit = lines[index].trim()
                    val nextNonBlank = lines.drop(index + 1)
                        .firstOrNull { it.isNotBlank() }
                        ?.trim()
                    // M-1 residual (v0.15.25): no-element pageText fallback pairs the matched line
                    // with its adjacent non-empty line (and the next standalone result value line)
                    // so intermediate description lines cannot hide a negative result value.
                    if (nextNonBlank != null) contexts += "$hit\n$nextNonBlank" else contexts += hit
                    for (j in index + 1 until lines.size) {
                        val candidate = lines[j].trim()
                        if (candidate.isEmpty() || !VisibleTextMatcher.isPureResultStatusValue(candidate)) {
                            continue
                        }
                        if (candidate != nextNonBlank) contexts += "$hit\n$candidate"
                        break
                    }
                }
                contexts += page
            }
        }
        return contexts.distinct()
    }

    /**
     * H-01/H-02: evidence must exactly match a visible control label / page line (normalized
     * whitespace), never an arbitrary substring of a longer label or page text.
     */
    fun evidenceVisible(snapshot: UiSnapshot, evidence: String): Boolean =
        evidenceMatchContexts(snapshot, evidence).isNotEmpty()

    fun evidenceLooksLikeFailure(evidence: String): Boolean =
        VisibleTextMatcher.looksLikeFailure(evidence)

    private fun relatedToTarget(step: WorkflowStep, evidence: String): Boolean {
        val clean = normalize(evidence)
        if (clean.isEmpty()) return false
        if (VisibleTextMatcher.looksLikeFailure(clean)) return false
        val targets = listOfNotNull(
            step.target?.text,
            step.target?.contentDescription,
            step.expect?.text,
            step.precondition?.text,
            step.label.takeIf { it.isNotBlank() },
        ).map(::normalize).filter { it.length >= 2 }
        return targets.any { target ->
            val t = target.lowercase()
            clean.lowercase().contains(t) && VisibleTextMatcher.hasSuccessSemantics(clean)
        }
    }

    private fun targetStateChanged(step: WorkflowStep, baseline: UiSnapshot, snapshot: UiSnapshot): Boolean {
        val selector = step.target ?: return false
        val before = baseline.find(selector)
        val after = snapshot.find(selector)
        if (before == null && after == null) return false
        if (before == null || after == null) return true
        return before.checked != after.checked ||
            before.text.trim() != after.text.trim() ||
            before.description.trim() != after.description.trim() ||
            before.enabled != after.enabled ||
            before.clickable != after.clickable
    }
}
