package dev.droidcue.app.context

import dev.droidcue.app.accessibility.ScreenshotWindowPolicy
import dev.droidcue.app.agent.FastCommand
import dev.droidcue.app.agent.FastCommandKind
import dev.droidcue.app.agent.FastCommands
import dev.droidcue.app.safety.ProtectedApps
import kotlinx.serialization.Serializable

/** Snapshot of the current foreground/screen identity used for freshness + app-stack anchors. */
@Serializable
data class ContextScreenSnapshot(
    val packageName: String = "",
    val pageKey: String = "",
    val appStack: List<String> = emptyList(),
    val screenVersion: String = "",
)

/** Shared lexical markers used by active live heuristics and idle context routing. */
object ContextLexicon {
    val NEW_TASK_PREFIXES = listOf(
        "返回桌面", "回到桌面", "回桌面", "返回主屏", "回到主屏", "回主屏", "返回主页", "回到主页", "回主页",
        "打开", "启动", "运行", "返回上一页", "返回", "打开通知栏", "下拉通知栏", "收起通知栏",
        "截屏", "截图", "录屏", "右滑", "左滑", "上滑", "下滑", "往右", "往左", "向上", "向下",
        "翻页", "翻到", "换一页",
    )

    val APPEND_MARKERS = listOf(
        "不是", "不对", "错了", "说错", "搞错", "改成", "改为", "换成", "换为", "应该是",
        "我是说", "我是指", "指的是", "继续", "接着", "然后", "还有", "另外", "顺便", "补充",
        "加上", "记得", "注意", "再试", "重新", "重试", "重做", "重来", "再来", "等等", "刚才",
        "这个任务", "当前任务", "上面那个", "先别", "别急", "内容写", "内容是", "内容改",
        "正文", "说的是", "发的是", "发成",
    )

    val MODIFY_MARKERS = listOf(
        "不是", "不对", "错了", "说错", "搞错", "改成", "改为", "换成", "换为", "应该是",
        "我是说", "我是指", "内容写", "内容是", "内容改", "正文", "说的是", "发的是", "发成",
    )

    fun normalizeCommand(raw: String): String {
        var text = raw.trim().lowercase()
            .replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’：:]"), "")
        // Polite lead-ins and trailing particles do not change command identity.
        text = text.replace(Regex("^(?:(?:请帮我|帮我|麻烦你|麻烦|帮忙|请|先))+"), "")
        text = text.replace(Regex("[吧呀啊]+$"), "")
        return text
    }
}

/** T0: exact standalone command (never reads/injects context, never calls a model). */
object StandaloneCommandPolicy {
    private val BUILTIN_STANDALONE = setOf(
        "截屏", "截图", "截个屏", "截张图", "截一张图", "开始截屏", "停止截屏",
        "录屏", "录个屏", "屏幕截图", "屏幕录制", "开始录屏", "停止录屏", "结束录屏",
        "返回", "返回上一页", "返回上页", "后退",
    )
    private val RELATIVE_TAP_TARGETS = setOf("一次", "一下", "一遍", "一点", "下", "次", "再", "再来")

    fun isStandalone(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        val norm = ContextLexicon.normalizeCommand(trimmed)
        if (norm in BUILTIN_STANDALONE) return true
        if (RelativeInstructionPolicy.looksRelativeAdjustment(trimmed)) return false
        val normalizedRaw = trimmed.lowercase()
            .replace(Regex("[\\s，。！？、,.!?~～\"'“”‘’：:]"), "")
        if (ContextLexicon.APPEND_MARKERS.any { normalizedRaw.contains(it) }) return false
        val plan = FastCommands.matchPlan(trimmed) ?: return false
        if (plan.isEmpty()) return false
        if (plan.any { it.kind == FastCommandKind.OPEN_PREVIOUS_APP }) return false
        return plan.all { command ->
            when (command.kind) {
                FastCommandKind.TAP_TEXT ->
                    ContextLexicon.normalizeCommand(command.targetText) !in RELATIVE_TAP_TARGETS &&
                        !RelativeInstructionPolicy.looksRelativeAdjustment(command.targetText)
                FastCommandKind.OPEN_APP_LABEL ->
                    !RelativeInstructionPolicy.isContextualAppLabel(command.appLabel)
                else -> true
            }
        }
    }

    /**
     * Active-task T0 preemption whitelist: only genuinely independent commands may replace the
     * running task. Literal tap commands (including standalone "取消") and relative targets stay
     * with the active append classifier so a multi-step task is never dropped by "点击登录".
     */
    fun isActivePreemptable(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return false
        if (!isStandalone(trimmed)) return false
        val norm = ContextLexicon.normalizeCommand(trimmed)
        if (norm in BUILTIN_STANDALONE) return true
        val plan = FastCommands.matchPlan(trimmed) ?: return false
        if (plan.isEmpty() || plan.any { it.kind == FastCommandKind.OPEN_PREVIOUS_APP }) return false
        return plan.all { it.kind != FastCommandKind.TAP_TEXT }
    }

    fun matchPlan(raw: String): List<FastCommand>? =
        if (isStandalone(raw)) FastCommands.matchPlan(raw.trim()) else null
}

/** T1: "返回上一个软件" family. Resolved from ContextState.screen.appStack with zero model calls. */
object PreviousAppPolicy {
    private val PATTERN = Regex(
        "^(?:返回|回到|切回|切换回|退回|回去)(?:到)?" +
            "(?:刚才|刚刚|上一个|前一个|之前|上次)?" +
            "(?:那个|的)?(?:软件|应用|app|程序)$",
    )

    fun normalize(raw: String): String = ContextLexicon.normalizeCommand(raw)

    fun matches(raw: String): Boolean {
        val normalized = normalize(raw)
        return normalized.isNotEmpty() && PATTERN.matches(normalized)
    }
}

object RelativeInstructionPolicy {
    private val RELATIVE_AGAIN_RE = Regex("(?:再|重新|接着).{0,6}(?:一次|一下|一遍)")
    private val DIRECTION_MOVE_RE = Regex(
        "(?:往|向)[上下左右](?:滑|划)(?:一点|一些|一下|点)" +
            "|(?:往|向)?[上下左右](?:移|挪|偏|动|调)(?:一点|一些|一下|点)?" +
            "|(?:往|向)[上下左右](?:一点|一些|一下|点|下)",
    )
    private val MOVE_WORDS = listOf(
        "移一点", "挪一点", "偏一点", "移一些", "挪一些", "偏一些", "移一下", "挪一下", "移一移", "挪一挪",
        "往下移", "往上移", "往左移", "往右移", "向下移", "向上移", "向左移", "向右移",
        "移一点再", "挪一点再",
    )
    private val AGAIN_ACTION_RE = Regex("^(?:再)?(?:点击|点|按|长按|长按一下|滑|滑动|划|滚动|滚|双击)(?:一下|一次|一遍|一点|下)$")
    private val AGAIN_ACTION_PREFIX_RE = Regex("再(?:点|点击|按|滑|划|滚)")
    private val AMOUNT_RE = Regex("(?:一点|一些)")
    private val RELATIVE_CONTEXT_RE = Regex("(?:再|往|向|[上下左右]|移|挪|偏|滑|划|点击|点一下|按)")
    private val CONTEXTUAL_APP_LABEL_HINTS = listOf("刚才", "刚刚", "上一个", "前一个", "那个", "这个", "之前", "上次", "它")

    fun isRelativeTapTarget(target: String): Boolean {
        val t = ContextLexicon.normalizeCommand(target)
        return t.isNotEmpty() && (t in setOf("一次", "一下", "一遍", "一点", "下", "次") || AGAIN_ACTION_RE.matches(t))
    }

    fun isContextualAppLabel(label: String): Boolean {
        val t = ContextLexicon.normalizeCommand(label)
        return t.isNotEmpty() && CONTEXTUAL_APP_LABEL_HINTS.any { t.contains(it) }
    }

    fun looksRelativeAdjustment(raw: String): Boolean {
        val t = ContextLexicon.normalizeCommand(raw)
        if (t.isEmpty()) return false
        if (RELATIVE_AGAIN_RE.containsMatchIn(t)) return true
        if (AGAIN_ACTION_RE.matches(t)) return true
        if (AGAIN_ACTION_PREFIX_RE.containsMatchIn(t)) return true
        if (MOVE_WORDS.any { t.contains(it) }) return true
        if (DIRECTION_MOVE_RE.containsMatchIn(t)) return true
        if (t.contains("稍微") || t.contains("稍稍")) return true
        if (AMOUNT_RE.containsMatchIn(t) && RELATIVE_CONTEXT_RE.containsMatchIn(t) && !t.contains("返回")) return true
        return false
    }
}

object ContextKeyPolicy {
    fun isFresh(state: ContextState?, now: Long, epoch: Long?): Boolean {
        if (state == null) return false
        if (state.version != ContextLimits.VERSION) return false
        if (!state.isFresh(now)) return false
        if (epoch != null && state.dataEpoch != epoch) return false
        return true
    }
}

object ContextContinuationPolicy {
    val PROTECTED_FAILURE_CODES: Set<String> = setOf(
        "protected_app", "sensitive_app", "password", "password_field", "data_cleared",
        "self_app", "secure_blocked", "system_dialog", "device_locked",
        "sensitive_scan_incomplete", "screen_scan_incomplete",
    )

    fun isProtectedFailure(errorCode: String?, error: String? = null): Boolean {
        val code = errorCode?.trim()?.lowercase().orEmpty()
        if (code.isNotEmpty() && code in PROTECTED_FAILURE_CODES) return true
        val text = error.orEmpty()
        return text.contains("密码或验证码输入框") ||
            text.contains("硬保护名单") ||
            text.contains("敏感 App") ||
            text.contains("系统权限/安装确认弹窗") ||
            text.contains("设备已锁屏") ||
            text.contains("数据已清除")
    }

    fun isValidForContinuation(state: ContextState?, now: Long, epoch: Long?): Boolean {
        if (!ContextKeyPolicy.isFresh(state, now, epoch)) return false
        return state!!.isContinuable()
    }
}

object ContextScreenPolicy {
    private val IME_HINTS = listOf("inputmethod", "keyboard", ".ime", ".input")

    /** Filter own package, IME, system dialogs and system UI when recording app history. */
    fun isTrackableForegroundPackage(packageName: String?, ownPackage: String?): Boolean {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return false
        if (!ownPackage.isNullOrBlank() && pkg.equals(ownPackage.trim(), ignoreCase = true)) return false
        if (ProtectedApps.isSystemDialog(pkg)) return false
        if (ScreenshotWindowPolicy.isSystemUiPackage(pkg)) return false
        val lower = pkg.lowercase()
        if (lower == "android" || lower.contains("systemui")) return false
        if (IME_HINTS.any { lower.contains(it) }) return false
        return true
    }

    /**
     * Newest-first app history; returns the most recent package that differs from the current one.
     * When current is unknown, assumes history[0] is current and returns the entry before it.
     */
    fun previousAppPackage(recentNewestFirst: List<String>, currentPackage: String?): String? {
        val list = recentNewestFirst.map { it.trim() }.filter { it.isNotEmpty() }
        if (list.isEmpty()) return null
        val current = currentPackage?.trim().orEmpty()
        return if (current.isNotEmpty()) {
            list.firstOrNull { it != current }
        } else {
            list.drop(1).firstOrNull() ?: list.firstOrNull()
        }
    }

    fun previousAppPackage(state: ContextState?, screen: ContextScreenSnapshot?): String? {
        val current = screen?.packageName?.takeIf { it.isNotBlank() }
            ?: state?.screen?.packageName?.takeIf { it.isNotBlank() }
        val stack = buildList {
            addAll(screen?.appStack.orEmpty())
            addAll(state?.screen?.appStack.orEmpty())
        }.distinct()
        return previousAppPackage(stack, current)
    }
}

/** Small bounded ring of tracked foreground packages (oldest -> newest internally). */
class ContextForegroundHistory(private val maxSize: Int = 4) {
    private val lock = Any()
    private val ordered = ArrayDeque<String>()

    fun record(packageName: String?, ownPackage: String?) {
        val pkg = packageName?.trim().orEmpty()
        if (!ContextScreenPolicy.isTrackableForegroundPackage(pkg, ownPackage)) return
        synchronized(lock) {
            ordered.remove(pkg)
            ordered.addLast(pkg)
            while (ordered.size > maxSize) ordered.removeFirst()
        }
    }

    fun recentNewestFirst(): List<String> = synchronized(lock) { ordered.toList().asReversed() }

    fun clear() {
        synchronized(lock) { ordered.clear() }
    }
}

object ContextIntentHeuristics {
    private val RETRY_EXACT = setOf(
        "重试", "重做", "重来", "重新来", "重新做", "重新执行", "重新试", "重新运行",
        "再来一遍", "再来一次", "再来一下", "再试一次", "再试一遍", "再试一下", "再试下",
        "再执行一次", "再执行一遍", "再执行一下", "再操作一次", "再操作一遍",
        "再做一次", "再做一遍", "再跑一次", "再跑一遍", "再运行一次",
        "重新执行一次", "重新执行一遍", "重新试一次", "重新操作一次",
    )
    private val RETRY_RE = Regex("^(?:再|重新)(?:执行|做|试|来|操作|运行|跑)(?:一次|一遍|一下|一回)?$")
    private val CONTINUE_RE = Regex("^(?:继续|接着)(?:来|吧|做|执行|干|弄|操作|刚才的?|上一个|当前任务|任务|上次的?)?$")
    /** "好了/恢复" resume words share the idle CONTINUE semantics when no task is paused. */
    private val RESUME_EXACT = setOf(
        "好了", "好啦", "恢复", "恢复吧", "恢复一下", "恢复任务", "恢复执行", "恢复刚才", "恢复刚才的",
    )
    private val RETRY_PREFIXES = listOf(
        "重试", "重做", "重来", "重新试", "重新做", "重新来", "重新执行", "重新操作", "重新运行",
    )

    fun signal(raw: String): ContextUtteranceSignal? {
        val norm = ContextLexicon.normalizeCommand(raw)
        if (norm.isEmpty()) return null
        // RETRY outranks correction markers: "重试，不是这个" retries the task instead of
        // being misread as a MODIFY instruction just because it contains "不是".
        if (isRetry(norm)) return ContextUtteranceSignal.Retry
        if (isModify(norm)) return ContextUtteranceSignal.Modify
        if (isContinueOrResume(norm)) return ContextUtteranceSignal.ResumeOrContinue
        if (RelativeInstructionPolicy.looksRelativeAdjustment(raw)) return ContextUtteranceSignal.Adjust
        return null
    }

    fun decide(raw: String): ContextIntent? = when (signal(raw)) {
        ContextUtteranceSignal.Modify -> ContextIntent.MODIFY_INSTRUCTION
        ContextUtteranceSignal.Retry -> ContextIntent.RETRY_TASK
        // A paused active task intercepts ResumeOrContinue earlier and maps it to RESUME the same
        // task; here (idle/ended) it keeps the CONTEXT CONTINUE semantics for the last task.
        ContextUtteranceSignal.ResumeOrContinue -> ContextIntent.CONTINUE_TASK
        ContextUtteranceSignal.Adjust -> ContextIntent.ADJUST_ACTION
        null -> null
    }

    fun isRetry(norm: String): Boolean =
        norm in RETRY_EXACT || RETRY_RE.matches(norm) || RETRY_PREFIXES.any { norm.startsWith(it) }

    fun isContinueOrResume(norm: String): Boolean = CONTINUE_RE.matches(norm) || norm in RESUME_EXACT

    /**
     * Only start-anchored correction markers are a strong MODIFY signal. A bare substring match
     * ("打开设置，把亮度改成最高" / "把微信签名改成明天见" / "打开笔记，正文写…") is a complete new
     * command and must fall through to T3 instead of injecting/patching the previous task.
     */
    private fun isModify(norm: String): Boolean =
        ContextLexicon.MODIFY_MARKERS.any { norm.startsWith(it) }

    fun hasModifyMarker(norm: String): Boolean = isModify(norm)
}

/**
 * Test-only helper retained for policy assertions; production contextual tasks always run the
 * full visual loop via AgentEngine's trusted-context check.
 */
object ContextBlockPolicy {
    fun requiresVisualLoop(instruction: String): Boolean =
        ContextIntentHeuristics.decide(instruction) != null ||
            RelativeInstructionPolicy.looksRelativeAdjustment(instruction)
}
