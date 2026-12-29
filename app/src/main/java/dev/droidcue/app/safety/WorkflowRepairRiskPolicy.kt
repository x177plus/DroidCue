package dev.droidcue.app.safety

import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.data.WorkflowPolicy
import dev.droidcue.app.data.WorkflowStep

/**
 * Structured known risk of the ORIGINAL failed workflow step (B2). Computed from the original
 * step label/target/type BEFORE any target resolution, so a repair action targeting a harmless
 * replacement control ("确定") can never downgrade a delete/pay/send confirmation.
 */
data class WorkflowRepairOriginalRisk(
    val riskText: String = "",
    val assessment: RiskAssessment = RiskAssessment(RiskLevel.NONE, "只读或低风险操作", mustConfirm = false),
    /** True when the original changing step has no usable label/target text to judge its intent. */
    val uncertain: Boolean = false,
) {
    val hasRisk: Boolean
        get() = uncertain || assessment.mustConfirm || assessment.level != RiskLevel.NONE ||
            assessment.matchedRisks.isNotEmpty() || assessment.hardProtected

    /** B-01: persists this risk floor onto a replacement workflow step for exact replay. */
    fun attachTo(step: WorkflowStep): WorkflowStep = step.copy(
        riskFloorText = riskText.take(200),
        riskFloorLevel = assessment.level.name,
        riskFloorRisks = assessment.allRisks.map { it.name }.sorted(),
        riskFloorMustConfirm = assessment.mustConfirm,
        riskFloorUncertain = uncertain,
        riskFloorHardProtected = assessment.hardProtected,
    )

    companion object {
        /** B-01/H-01: live-scene risk observed during one repair attempt (never self-proving). */
        fun fromLive(riskText: String, assessment: RiskAssessment, uncertain: Boolean = false): WorkflowRepairOriginalRisk =
            WorkflowRepairOriginalRisk(riskText.trim().take(200), assessment, uncertain)

            /** B-01: reads the persisted risk floor from a draft step, or null when absent. */
        fun floorOf(step: WorkflowStep): WorkflowRepairOriginalRisk? {
            val persisted = step.riskFloorText != null || step.riskFloorLevel != null ||
                step.riskFloorRisks.isNotEmpty() || step.riskFloorMustConfirm ||
                step.riskFloorUncertain || step.riskFloorHardProtected
            val decoded = WorkflowRepairRiskPolicy.decodeFloor(
                riskText = step.riskFloorText,
                level = step.riskFloorLevel,
                risks = step.riskFloorRisks.joinToString(","),
                mustConfirm = step.riskFloorMustConfirm.toString(),
                uncertain = step.riskFloorUncertain.toString(),
                hardProtected = step.riskFloorHardProtected.toString(),
            )
            if (decoded != null) return decoded
            // B-01 fail-closed: persisted risk metadata that cannot be parsed must never silently
            // drop back to an unconfirmed harmless action.
            return if (persisted) {
                WorkflowRepairOriginalRisk(
                    riskText = step.riskFloorText.orEmpty(),
                    assessment = RiskAssessment(
                        RiskLevel.CAUTION,
                        "原步骤风险下限无法解析，需由你确认该修复操作",
                        mustConfirm = true,
                        matchedRisks = setOf(RiskLevel.CAUTION),
                    ),
                    uncertain = true,
                )
            } else {
                null
            }
        }
    }
}

/**
 * B2: union of the repair action's own SafetyGate assessment with the original step's known risk.
 * Confirmation requirements are never downgraded (any matched category that needs confirmation
 * under the workflow policy, or an unjudgeable original step, keeps mustConfirm=true). The approval
 * signature is derived from the merged assessment, so it binds every original risk category too.
 */
object WorkflowRepairRiskPolicy {
    /**
     * B2/阻断3: accumulates on-screen risk observed during deterministic attempts (resolved tree
     * target, OCR landing point, weak-bounds point) with the original step intent risk. Risks are
     * only ever added, never downgraded; an unresolved/unidentified target marks uncertainty so a
     * later harmless-looking replacement control still needs explicit confirmation.
     */
    fun accumulate(
        base: WorkflowRepairOriginalRisk,
        liveRiskText: String,
        liveAssessment: RiskAssessment,
        uncertain: Boolean = false,
    ): WorkflowRepairOriginalRisk {
        val baseAssessment = base.assessment
        val matched = LinkedHashSet<RiskLevel>()
        matched += baseAssessment.allRisks
        matched += liveAssessment.allRisks
        val level = priorityLevel(matched.ifEmpty { setOf(baseAssessment.level, liveAssessment.level) })
        val mustConfirm = baseAssessment.mustConfirm || liveAssessment.mustConfirm
        val hardProtected = baseAssessment.hardProtected || liveAssessment.hardProtected
        val reason = when {
            baseAssessment.hardProtected -> baseAssessment.reason
            liveAssessment.hardProtected -> liveAssessment.reason
            baseAssessment.mustConfirm -> baseAssessment.reason
            liveAssessment.mustConfirm -> liveAssessment.reason
            else -> liveAssessment.reason.ifBlank { baseAssessment.reason }
        }
        return WorkflowRepairOriginalRisk(
            riskText = RiskTextPolicy.join(base.riskText, liveRiskText),
            assessment = baseAssessment.copy(
                level = if (level == RiskLevel.NONE) baseAssessment.level else level,
                reason = reason,
                mustConfirm = mustConfirm,
                hardProtected = hardProtected,
                matchedRisks = matched,
            ),
            uncertain = base.uncertain || uncertain,
        )
    }

    /** Serializes the risk floor into compact metadata persisted in repair action records. */
    fun encodeFloor(risk: WorkflowRepairOriginalRisk): Map<String, String> = buildMap {
        put("riskText", risk.riskText.take(200))
        put("level", risk.assessment.level.name)
        put("risks", risk.assessment.allRisks.joinToString(",") { it.name })
        put("mustConfirm", risk.assessment.mustConfirm.toString())
        put("uncertain", risk.uncertain.toString())
        put("hardProtected", risk.assessment.hardProtected.toString())
    }

    fun decodeFloor(
        riskText: String?,
        level: String?,
        risks: String?,
        mustConfirm: String?,
        uncertain: String?,
        hardProtected: String? = null,
    ): WorkflowRepairOriginalRisk? {
        if (listOfNotNull(riskText, level, risks, mustConfirm, uncertain, hardProtected).all { it.isNullOrBlank() }) return null
        val rawRiskTokens = risks.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val matched = rawRiskTokens.mapNotNull { raw ->
            RiskLevel.entries.firstOrNull { it.name == raw }
        }.toSet()
        val malformed = rawRiskTokens.any { raw -> RiskLevel.entries.none { it.name == raw } }
        val parsedLevel = RiskLevel.entries.firstOrNull { it.name == level?.trim() } ?: matched.maxByOrNull { it.ordinal }
        val malformedLevel = !level.isNullOrBlank() && RiskLevel.entries.none { it.name == level.trim() }
            && matched.isEmpty()
        val confirm = mustConfirm?.toBooleanStrictOrNull() ?: false
        val uncertainRaw = uncertain?.toBooleanStrictOrNull() ?: false
        val risk = WorkflowRepairOriginalRisk(
            riskText = riskText.orEmpty(),
            assessment = RiskAssessment(
                level = parsedLevel ?: if (malformed || malformedLevel) RiskLevel.CAUTION else RiskLevel.NONE,
                reason = if (parsedLevel == RiskLevel.DELETE) "涉及删除或清空，必须由你在手机上手动确认" else "原步骤已知风险",
                mustConfirm = confirm || malformed || malformedLevel,
                hardProtected = hardProtected?.toBooleanStrictOrNull() ?: false,
                matchedRisks = matched + if (malformed || malformedLevel) setOf(RiskLevel.CAUTION) else emptySet(),
            ),
            uncertain = uncertainRaw || malformed || malformedLevel,
        )
        return risk.takeIf { it.hasRisk || it.riskText.isNotBlank() }
    }

    /**
     * B-01: re-evaluates a persisted risk floor under the CURRENT workflow policy and settings.
     * Stored `mustConfirm=true` is a hard floor; every stored category is recomputed (SEND /
     * SECURITY / CHANGE can regain confirmation when a draft resets policy grants); hard
     * protection and unknown/malformed floors always require confirmation (fail-closed).
     */
    fun reevaluate(
        original: WorkflowRepairOriginalRisk,
        policy: WorkflowPolicy?,
        settings: AppSettings,
        safetyGate: SafetyGate = SafetyGate(),
    ): WorkflowRepairOriginalRisk {
        val assessment = original.assessment
        var mustConfirm = assessment.mustConfirm || original.uncertain || assessment.hardProtected ||
            assessment.level == RiskLevel.CAUTION
        var matched = LinkedHashSet(assessment.allRisks)
        if (!mustConfirm) {
            if (matched.isEmpty() && original.riskText.isNotBlank()) {
                val fromText = safetyGate.assess(
                    actionSummary = original.riskText,
                    targetText = original.riskText,
                    targetPackage = null,
                    settings = settings,
                    policy = policy,
                    readOnly = false,
                )
                matched += fromText.allRisks
                if (fromText.mustConfirm || fromText.level == RiskLevel.CAUTION) mustConfirm = true
            }
            if (matched.any { safetyGate.categoryRequiresConfirmation(it, policy, settings) }) {
                mustConfirm = true
            }
            if (matched.isEmpty() && !mustConfirm && original.riskText.isBlank()) {
                // Empty/unknown floor cannot prove safety -> fail closed.
                mustConfirm = true
                matched += RiskLevel.CAUTION
            }
        }
        return original.copy(
            assessment = assessment.copy(
                level = if (priorityLevel(matched) == RiskLevel.NONE) assessment.level else priorityLevel(matched),
                mustConfirm = mustConfirm,
                matchedRisks = matched,
            ),
        )
    }

    fun withOriginal(
        action: RiskAssessment,
        original: WorkflowRepairOriginalRisk?,
        policy: WorkflowPolicy? = null,
        settings: AppSettings = AppSettings(),
        safetyGate: SafetyGate = SafetyGate(),
    ): RiskAssessment {
        if (original == null) return action
        val evaluated = reevaluate(original, policy, settings, safetyGate)
        val matched = LinkedHashSet<RiskLevel>()
        matched += action.allRisks
        matched += evaluated.assessment.allRisks
        if (evaluated.uncertain) matched += RiskLevel.CAUTION
        val level = priorityLevel(matched)
        val mustConfirm = action.mustConfirm || evaluated.assessment.mustConfirm || evaluated.uncertain
        val hardProtected = action.hardProtected || evaluated.assessment.hardProtected
        val reason = when {
            original.assessment.hardProtected -> original.assessment.reason
            original.assessment.mustConfirm -> original.assessment.reason
            original.uncertain -> "无法判定原失败步骤的已知风险，需由你确认该修复操作"
            action.hardProtected -> action.reason
            else -> action.reason
        }
        return action.copy(
            level = if (level == RiskLevel.NONE) action.level else level,
            reason = reason,
            mustConfirm = mustConfirm,
            hardProtected = hardProtected,
            matchedRisks = matched,
        )
    }

    private fun priorityLevel(matched: Set<RiskLevel>): RiskLevel = when {
        RiskLevel.MONEY in matched -> RiskLevel.MONEY
        RiskLevel.DELETE in matched -> RiskLevel.DELETE
        RiskLevel.SECURITY in matched -> RiskLevel.SECURITY
        RiskLevel.SEND in matched -> RiskLevel.SEND
        RiskLevel.CHANGE in matched -> RiskLevel.CHANGE
        RiskLevel.CAUTION in matched -> RiskLevel.CAUTION
        else -> RiskLevel.NONE
    }
}

/** Pure helper: whether a failed workflow step is an independently verifiable condition (H1). */
object WorkflowRepairIntentPolicy {
    fun isIndependentCondition(step: WorkflowStep): Boolean = step.type == "wait_for"

    /** Changing actions need a verifiable dispatch/result before a finish can mark the step repaired. */
    fun requiresVerifiedDispatch(step: WorkflowStep): Boolean = !isIndependentCondition(step)

    /**
     * H4/阻断1: a repair action may not change the original tool semantics (set_toggle -> tap,
     * scroll -> reverse swipe, type -> other tool, ...). wait_for only cares that its condition is
     * eventually satisfied, so any non-changing observation action is harmless.
     */
    fun toolMatchesOriginal(step: WorkflowStep, tool: String): Boolean {
        if (isIndependentCondition(step)) return true
        val expected = when (step.type) {
            "tap", "long_press", "set_toggle", "type", "clear_text", "scroll", "swipe",
            "press_key", "launch_app", "open_url" -> step.type
            else -> return true
        }
        return tool == expected
    }
}
