package dev.droidcue.app

import dev.droidcue.app.agent.OpenAppTaskCompletionPolicy
import dev.droidcue.app.agent.OpenAppTaskCompletionPolicy.Completion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAppTaskCompletionPolicyTest {
    private val home = "com.huawei.android.launcher"
    private val fish = "com.example.fish"

    private fun verify(
        instruction: String,
        tappedLabel: String?,
        afterPackage: String = fish,
        afterLabel: String?,
        beforePackage: String = home,
        homePackage: String = home,
        afterIsLaunchableApp: Boolean = true,
        resolvedTargetPackage: String? = null,
    ): Completion = OpenAppTaskCompletionPolicy.classifyLauncherTap(
        instruction = instruction,
        tappedLabel = tappedLabel,
        beforePackage = beforePackage,
        afterPackage = afterPackage,
        homePackage = homePackage,
        afterIsLaunchableApp = afterIsLaunchableApp,
        afterLabel = afterLabel,
        resolvedTargetPackage = resolvedTargetPackage,
    )

    @Test
    fun pureOpenInstructionStripsVerbOrdinalAndCommonSuffixes() {
        assertEquals("示例游戏", OpenAppTaskCompletionPolicy.targetLabel("打开第二个示例游戏"))
        assertEquals("示例游戏", OpenAppTaskCompletionPolicy.targetLabel("打开第2个示例游戏"))
        assertEquals("示例游戏", OpenAppTaskCompletionPolicy.targetLabel("请帮我启动一下示例游戏。"))
        assertEquals("天气", OpenAppTaskCompletionPolicy.targetLabel("打开天气应用"))
        assertEquals("三国杀", OpenAppTaskCompletionPolicy.targetLabel("打开三国杀"))
        // Follow-up actions are not pure open-app instructions (containment matching would
        // otherwise let "淘宝搜索耳机" match the 淘宝 icon and mask the missing follow-up work).
        assertNull(OpenAppTaskCompletionPolicy.targetLabel("打开淘宝搜索耳机"))
        assertNull(OpenAppTaskCompletionPolicy.targetLabel("打开设置并关闭蓝牙"))
        assertNull(OpenAppTaskCompletionPolicy.targetLabel("打开淘宝并搜索耳机"))
        assertNull(OpenAppTaskCompletionPolicy.targetLabel("返回桌面"))
        // Common app names containing action-like substrings stay pure open instructions.
        assertEquals("设置", OpenAppTaskCompletionPolicy.targetLabel("打开设置"))
        assertEquals("支付宝", OpenAppTaskCompletionPolicy.targetLabel("打开支付宝"))
        assertEquals("百度输入法", OpenAppTaskCompletionPolicy.targetLabel("打开百度输入法"))
    }

    @Test
    fun parsesExplicitPackageAndGenericOrdinalInstructions() {
        val pkgOnly = OpenAppTaskCompletionPolicy.parseOpenTarget("打开 com.example.app")
        assertEquals("com.example.app", pkgOnly?.explicitPackage)
        assertNull(pkgOnly?.label)
        assertFalse(pkgOnly?.generic == true)

        val pkgAndLabel = OpenAppTaskCompletionPolicy.parseOpenTarget("打开示例游戏（com.example.fish）")
        assertEquals("示例游戏", pkgAndLabel?.label)
        assertEquals("com.example.fish", pkgAndLabel?.explicitPackage)

        listOf("打开第二个软件", "打开第2个图标", "打开第二个应用", "打开第二个App").forEach { text ->
            val target = OpenAppTaskCompletionPolicy.parseOpenTarget(text)
            assertEquals("expected generic: $text", true, target?.generic)
            assertNull(target?.label)
        }
        assertEquals(false, OpenAppTaskCompletionPolicy.parseOpenTarget("打开第二个示例游戏")?.generic)
    }

    @Test
    fun labelsMatchNormalizedContainment() {
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch("浏览器", "华为浏览器"))
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch("华为浏览器", "浏览器"))
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch(" 示 例 游 戏 ", "「示例游戏」"))
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch("穿越火线", "穿越火线：枪战王者"))
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch("OrbDrop", "orbdrop 遨桌"))
        assertTrue(OpenAppTaskCompletionPolicy.labelsMatch("天气", "天气应用"))
        assertFalse(OpenAppTaskCompletionPolicy.labelsMatch("示例游戏", "微信"))
        assertFalse(OpenAppTaskCompletionPolicy.labelsMatch("A", "B"))
        assertFalse(OpenAppTaskCompletionPolicy.labelsMatch("示例游戏", ""))
    }

    @Test
    fun launcherTapWithMatchingLabelIsVerifiedSuccess() {
        val exact = verify("打开第二个示例游戏", tappedLabel = "示例游戏", afterLabel = "示例游戏")
        assertTrue(exact is Completion.Verified)
        assertEquals("已打开「示例游戏」", (exact as Completion.Verified).summary)

        val contained = verify(
            instruction = "打开浏览器",
            tappedLabel = "华为浏览器",
            afterPackage = "com.huawei.browser",
            afterLabel = "华为浏览器",
        )
        assertTrue(contained is Completion.Verified)
        assertEquals("已打开「华为浏览器」", (contained as Completion.Verified).summary)

        val suffixStripped = verify(
            instruction = "打开天气应用",
            tappedLabel = "天气",
            afterPackage = "com.huawei.weather",
            afterLabel = "天气",
        )
        assertTrue(suffixStripped is Completion.Verified)
    }

    @Test
    fun explicitOrResolvedPackageExactMatchIsVerified() {
        val explicit = verify(
            instruction = "打开 com.example.fish",
            tappedLabel = null,
            afterLabel = null,
            resolvedTargetPackage = null,
        )
        assertTrue(explicit is Completion.Verified)
        assertEquals("已打开「com.example.fish」", (explicit as Completion.Verified).summary)

        val resolved = verify(
            instruction = "打开第二个示例游戏",
            tappedLabel = "示例游戏",
            afterPackage = fish,
            afterLabel = null,
            resolvedTargetPackage = fish,
        )
        assertTrue(resolved is Completion.Verified)

        // Explicit package must win over a same-name label from another package.
        val explicitMismatch = verify(
            instruction = "打开示例游戏 com.example.other",
            tappedLabel = "示例游戏",
            afterPackage = fish,
            afterLabel = "示例游戏",
        )
        assertTrue(explicitMismatch is Completion.Unverified)
    }

    @Test
    fun sameNameMultiplePackagesVerifyByLabel() {
        val result = verify(
            instruction = "打开第二个示例游戏",
            tappedLabel = "示例游戏",
            afterPackage = "com.other.fish3",
            afterLabel = "示例游戏",
            resolvedTargetPackage = null,
        )
        assertTrue(result is Completion.Verified)
        assertEquals("已打开「示例游戏」", (result as Completion.Verified).summary)
    }

    @Test
    fun wrongAppLabelEndsUnverifiedWithNaturalConfirmation() {
        val result = verify(
            instruction = "打开第二个示例游戏",
            tappedLabel = "示例游戏",
            afterPackage = "com.example.other",
            afterLabel = "其他应用",
        )
        assertTrue(result is Completion.Unverified)
        val summary = (result as Completion.Unverified).summary
        assertTrue("summary=$summary", summary.contains("已尝试打开「示例游戏」"))
        assertTrue("summary=$summary", summary.contains("当前为「其他应用」"))
        assertTrue("summary=$summary", summary.contains("请确认"))
        assertFalse("never say 未验证: $summary", summary.contains("未验证"))
        assertFalse(
            OpenAppTaskCompletionPolicy.isTapOpeningTarget(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                beforePackage = home,
                afterPackage = "com.example.other",
                homePackage = home,
                afterLabel = "其他应用",
            ),
        )
    }

    @Test
    fun systemTransientForegroundIsNeverVerifiedAndEndsUnverified() {
        listOf(
            "com.android.permissioncontroller" to "权限控制器",
            "com.android.systemui" to "系统界面",
            "com.android.packageinstaller" to "软件包安装程序",
        ).forEach { (pkg, label) ->
            val result = verify(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                afterPackage = pkg,
                afterLabel = label,
            )
            assertTrue("$pkg must not be verified: $result", result is Completion.Unverified)
            val summary = (result as Completion.Unverified).summary
            assertTrue("summary=$summary", summary.contains("请确认"))
            assertFalse("summary=$summary", summary.contains("未验证"))
        }
        // Even an explicit system package cannot be reported as a verified opened app.
        val explicit = verify(
            instruction = "打开 com.android.systemui",
            tappedLabel = null,
            afterPackage = "com.android.systemui",
            afterLabel = "系统界面",
        )
        assertTrue(explicit is Completion.Unverified)
    }

    @Test
    fun unqueryableLabelFallsBackToUnverifiedConfirmation() {
        val named = verify(
            instruction = "打开第二个示例游戏",
            tappedLabel = "示例游戏",
            afterPackage = fish,
            afterLabel = null,
        )
        assertTrue(named is Completion.Unverified)
        assertEquals("已尝试打开「示例游戏」，请确认", (named as Completion.Unverified).summary)
        assertFalse(
            OpenAppTaskCompletionPolicy.isTapOpeningTarget(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                beforePackage = home,
                afterPackage = fish,
                homePackage = home,
                afterLabel = null,
            ),
        )
    }

    @Test
    fun genericOrdinalInstructionEndsUnverifiedUsingActualAppLabel() {
        val withLabel = verify(
            instruction = "打开第二个软件",
            tappedLabel = "示例游戏",
            afterPackage = fish,
            afterLabel = "示例游戏",
        )
        assertTrue(withLabel is Completion.Unverified)
        assertEquals("已尝试打开「示例游戏」，请确认", (withLabel as Completion.Unverified).summary)

        val noLabel = verify(
            instruction = "打开第2个图标",
            tappedLabel = null,
            afterPackage = fish,
            afterLabel = null,
        )
        assertTrue(noLabel is Completion.Unverified)
        assertEquals("已打开应用，请确认", (noLabel as Completion.Unverified).summary)

        // A generic ordinal instruction never becomes verified, even if a package happened to resolve.
        val resolved = verify(
            instruction = "打开第二个软件",
            tappedLabel = "示例游戏",
            afterPackage = fish,
            afterLabel = "示例游戏",
            resolvedTargetPackage = fish,
        )
        assertTrue(resolved is Completion.Unverified)
    }

    @Test
    fun completionRequiresPureInstructionHomeOriginAndDifferentLaunchableTarget() {
        assertTrue(
            verify(
                instruction = "打开淘宝搜索耳机",
                tappedLabel = "淘宝",
                afterPackage = "com.taobao.taobao",
                afterLabel = "淘宝",
            ) is Completion.NotApplicable,
        )
        assertTrue(
            verify(
                instruction = "打开第二个示例游戏并关闭弹窗",
                tappedLabel = "示例游戏",
                afterPackage = fish,
                afterLabel = "示例游戏",
            ) is Completion.NotApplicable,
        )
        // Restarting from a non-launcher screen (e.g. tapping an in-app shortcut) is not this shortcut.
        assertTrue(
            verify(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                beforePackage = "com.example.other",
                afterPackage = fish,
                afterLabel = "示例游戏",
            ) is Completion.NotApplicable,
        )
        assertTrue(
            verify(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                afterPackage = home,
                afterLabel = "桌面",
            ) is Completion.NotApplicable,
        )
        assertTrue(
            verify(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                afterPackage = "com.example.other",
                afterLabel = "其他应用",
                afterIsLaunchableApp = false,
            ) is Completion.NotApplicable,
        )
        assertTrue(
            verify(
                instruction = "打开第二个示例游戏",
                tappedLabel = "示例游戏",
                afterPackage = fish,
                afterLabel = "示例游戏",
                homePackage = "",
            ) is Completion.NotApplicable,
        )
        assertTrue(
            verify(
                instruction = "返回桌面",
                tappedLabel = "示例游戏",
                afterPackage = fish,
                afterLabel = "示例游戏",
            ) is Completion.NotApplicable,
        )
    }
}
