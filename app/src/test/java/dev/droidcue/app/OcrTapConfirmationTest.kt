package dev.droidcue.app

import dev.droidcue.app.data.AppSettings
import dev.droidcue.app.safety.ActionRiskPolicy
import dev.droidcue.app.safety.RiskTarget
import dev.droidcue.app.safety.SafetyGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrTapConfirmationTest {
    private val screenW = 1080
    private val screenH = 2400

    private fun target(label: String, source: String, left: Int, top: Int, right: Int, bottom: Int) =
        RiskTarget(1, label, left, top, right, bottom, source = source)

    @Test
    fun ocrTextOnCanvasIsNotForcedToConfirm() {
        // Canvas/game page: only unlabeled tree nodes plus OCR text "立即更新".
        val targets = listOf(
            target("", "tree", 0, 0, screenW, screenH),
            target("立即更新", "ocr", 800, 900, 1000, 1000),
        )
        val xNorm = 900.0 / screenW * 1000.0
        val yNorm = 950.0 / screenH * 1000.0
        val intent = ActionRiskPolicy.classifyTap(targets, xNorm, yNorm, screenW, screenH)
        assertFalse(intent.forceConfirm)
        assertEquals("立即更新", intent.riskText)
        val assessment = SafetyGate().assess(
            actionSummary = "点击「立即更新」",
            targetText = intent.riskText,
            targetPackage = "com.example.game",
            settings = AppSettings(),
        )
        assertFalse(assessment.mustConfirm)
    }

    @Test
    fun overlappingDangerousTreeLabelRemainsInRiskText() {
        val targets = listOf(
            target("取消", "tree", 0, 0, 100, 100),
            target("删除", "tree", 0, 0, 100, 100),
        )
        val intent = ActionRiskPolicy.classifyTap(targets, 500.0, 500.0, 100, 100)
        assertTrue(intent.forceConfirm)
        assertTrue(intent.riskText.contains("删除"))
        val assessment = SafetyGate().assess(
            actionSummary = "点击坐标 (50,50)",
            targetText = intent.riskText,
            targetPackage = "com.example.game",
            settings = AppSettings(),
        )
        assertTrue(assessment.mustConfirm)
    }

    @Test
    fun dangerousOcrTextStillRequiresConfirmationThroughSafetyGate() {
        val targets = listOf(
            target("", "tree", 0, 0, screenW, screenH),
            target("删除账号", "ocr", 800, 900, 1000, 1000),
        )
        val intent = ActionRiskPolicy.classifyTap(
            targets,
            900.0 / screenW * 1000.0,
            950.0 / screenH * 1000.0,
            screenW,
            screenH,
        )
        assertFalse(intent.forceConfirm)
        val assessment = SafetyGate().assess(
            actionSummary = "点击「删除账号」",
            targetText = intent.riskText,
            targetPackage = "com.example.game",
            settings = AppSettings(),
        )
        assertTrue(assessment.mustConfirm)
    }
}
