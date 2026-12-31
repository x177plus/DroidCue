package dev.droidcue.app.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import dev.droidcue.app.accessibility.DroidCueAccessibilityService
import dev.droidcue.app.agent.OverlayEdgeControl
import dev.droidcue.app.i18n.UiText
import dev.droidcue.app.task.ConfirmationChannel
import dev.droidcue.app.task.ConfirmationManager
import dev.droidcue.app.task.ConfirmationRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Compact system overlay with a fixed window size:
 * - status bar: a single row with a short label ("实时" / "操作中") and one action button on the right;
 * - confirmation: the same compact size, replaced by two side-by-side buttons ("拒绝", "允许").
 *   The window is marked FLAG_SECURE while a confirmation bar is showing.
 * When the accessibility service is connected the window is added as TYPE_ACCESSIBILITY_OVERLAY, so it
 * stays visible over Settings and system dialogs that hide ordinary app overlays. Otherwise it falls
 * back to TYPE_APPLICATION_OVERLAY. The window never changes size between modes and never takes input
 * focus, so the target app stays focused and the approved snapshot remains valid. All WindowManager
 * calls run on the main thread.
 */
class TaskOverlayController(
    context: Context,
    private val confirmationManager: ConfirmationManager,
) : OverlayEdgeControl {
    data class OverlayAction(val label: String, val danger: Boolean = false, val onClick: () -> Unit)

    private val appContext = context.applicationContext
    private var windowContext: Context = appContext
    private var windowManager: WindowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var useAccessibilityOverlay = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private fun dp(v: Int): Int = (v * appContext.resources.displayMetrics.density + 0.5f).toInt()

    private var root: FrameLayout? = null
    private var barContainer: FrameLayout? = null
    private var statusView: TextView? = null
    private var transcriptView: TextView? = null
    private var transcriptScroll: HorizontalScrollView? = null
    private var actionButton: TextView? = null
    private var progressView: OverlayProgressView? = null
    private var edgeView: OverlayEdgeProgressView? = null
    private var barProgress: OverlayProgress = OverlayProgress.None
    private var barTone: OverlayTone = OverlayTone.Idle
    private var barLabel: String = ""
    private var barTranscript: String = ""
    private var barAction: OverlayAction? = null
    private var barDesiredVisible = false
    private var collapsed = false
    private var flashTone: OverlayTone? = null
    private var flashMessage: String = ""
    private var flashRunnable: Runnable? = null
    private var modeAnimator: ValueAnimator? = null
    private var transitionTargetCollapsed: Boolean? = null

    private var confirmBar: LinearLayout? = null
    private var currentRequest: ConfirmationRequest? = null
    private var confirmRejectButton: TextView? = null
    private var confirmAllowButton: TextView? = null
    private var boundConfirmInstanceId: String? = null
    /** Invoked when the user taps the center text area of the status bar to type a command. */
    @Volatile
    var onCommandTap: (() -> Unit)? = null
    /** Typing lifecycle callbacks: start pauses the task/voice, cancel/submit resume them. */
    @Volatile
    var onCommandInputStart: (() -> Unit)? = null
    @Volatile
    var onCommandInputCancel: (() -> Unit)? = null
    @Volatile
    var onCommandSubmit: ((String) -> Unit)? = null
    private var inputMode = false
    private var barRow: LinearLayout? = null
    private var inputRow: LinearLayout? = null
    private var inputEdit: EditText? = null
    private var inputSendButton: TextView? = null
    private var inputOriginalFlags: Int? = null
    private var inputOriginalSoftInput: Int? = null
    private val suppressGate = ReentrantSuppressGate()
    private var suppressedOriginalFlags: Int? = null

    private val _confirmationVisible = MutableStateFlow(false)
    val confirmationVisible: StateFlow<Boolean> = _confirmationVisible.asStateFlow()

    fun canShow(): Boolean {
        if (DroidCueAccessibilityService.instance?.isConnected() == true) return true
        return runCatching { Settings.canDrawOverlays(appContext) }.getOrDefault(false)
    }

    /**
     * Shows or updates the compact status bar. Hidden while a confirmation bar is showing.
     * [transcript] is the current live speech-to-text partial/final line, kept on one line.
     */
    fun show(
        text: String,
        action: OverlayAction,
        transcript: String = "",
        progress: OverlayProgress = OverlayProgress.None,
        tone: OverlayTone = OverlayTone.Executing,
    ) = onMain {
        cancelFlashLocked()
        barDesiredVisible = true
        barProgress = progress
        barTone = tone
        barLabel = text
        barTranscript = transcript
        barAction = action
        if (!ensureOverlay()) {
            barDesiredVisible = false
            return@onMain
        }
        applyModeLocked()
    }

    fun update(text: String) = onMain {
        cancelFlashLocked()
        barProgress = OverlayProgress.None
        barLabel = text
        barTranscript = ""
        renderContentLocked()
        renderProgressLocked()
    }

    /** Shows a short green/red end-of-task flash, then returns to the live bar or hides. */
    fun flash(tone: OverlayTone, message: String = "") = onMain {
        if (tone != OverlayTone.Success && tone != OverlayTone.Failed) return@onMain
        if (!ensureOverlay()) return@onMain
        cancelFlashLocked()
        flashTone = tone
        flashMessage = if (tone == OverlayTone.Failed) message.trim().take(24) else ""
        applyModeLocked()
        var runnable: Runnable? = null
        runnable = Runnable {
            onMain {
                if (flashRunnable === runnable) {
                    flashRunnable = null
                    flashTone = null
                    flashMessage = ""
                    applyModeLocked()
                }
            }
        }
        flashRunnable = runnable
        mainHandler.postDelayed(runnable, if (tone == OverlayTone.Failed && flashMessage.isNotBlank()) 3200L else FLASH_MS)
    }

    /** Hides the status bar (and removes the overlay when no confirmation is showing). */
    fun hide() = onMain {
        if (inputMode) exitCommandInputLocked(cancelled = true)
        cancelFlashLocked()
        barDesiredVisible = false
        if (currentRequest == null) removeViewLocked() else applyModeLocked()
    }

    fun showConfirmation(request: ConfirmationRequest) = onMain {
        if (inputMode) exitCommandInputLocked(cancelled = true)
        cancelFlashLocked()
        cancelModeTransitionLocked()
        currentRequest = request
        if (!ensureOverlay()) {
            currentRequest = null
            clearConfirmButtonListenersLocked()
            _confirmationVisible.value = false
            return@onMain
        }
        bindConfirmButtonsLocked(request)
        applyModeLocked()
        _confirmationVisible.value = true
    }

    fun hideConfirmation() = onMain {
        if (currentRequest == null && !_confirmationVisible.value) return@onMain
        currentRequest = null
        clearConfirmButtonListenersLocked()
        _confirmationVisible.value = false
        applyModeLocked()
    }

    /**
     * Binds the confirm buttons to [request]. When the request instance changes the whole confirm
     * row is rebuilt so an in-flight touch-down on the old request can never reach the new
     * request's listener (and no pressed state survives the switch).
     */
    private fun bindConfirmButtonsLocked(request: ConfirmationRequest) {
        if (boundConfirmInstanceId != request.instanceId ||
            confirmRejectButton == null ||
            confirmAllowButton == null
        ) {
            rebuildConfirmViewsLocked()
            boundConfirmInstanceId = request.instanceId
        }
        // Bind listeners to this exact request instance. A queued click aimed at a cancelled or
        // replaced request carries its old instanceId and is rejected by the manager.
        confirmRejectButton?.setOnClickListener {
            confirmationManager.deny(
                ConfirmationChannel.OVERLAY_BUTTON,
                request.instanceId,
                request.requestId,
                request.sessionId,
            )
        }
        confirmAllowButton?.setOnClickListener {
            confirmationManager.approve(
                ConfirmationChannel.OVERLAY_BUTTON,
                request.instanceId,
                request.requestId,
                request.sessionId,
            )
        }
    }

    private fun rebuildConfirmViewsLocked() {
        val container = root ?: return
        clearConfirmButtonListenersLocked()
        confirmBar?.let { container.removeView(it) }
        confirmBar = null
        buildConfirmViews(container)
    }

    private fun clearConfirmButtonListenersLocked() {
        confirmRejectButton?.let {
            it.setOnClickListener(null)
            it.isPressed = false
        }
        confirmAllowButton?.let {
            it.setOnClickListener(null)
            it.isPressed = false
        }
        boundConfirmInstanceId = null
    }

    /**
     * Runs [block] (an automation gesture dispatch) while the overlay window is temporarily
     * non-touchable, restoring its flags afterwards even on exception or cancellation. Re-entrant:
     * nested calls only suppress once and restore when the outermost block finishes. The visual
     * state (live bar, confirmation, collapse, progress) is preserved.
     */
    suspend fun <T> suppressForAutomation(
        block: suspend () -> T,
        /** H-06: settle delay already clipped to the absolute remaining automation budget. */
        settleDelayMs: Long = SUPPRESS_SETTLE_MS,
    ): T = withContext(Dispatchers.Main.immediate) {
        withReentrantSuppression(
            gate = suppressGate,
            shouldApply = { root != null },
            apply = { applyNotTouchableLocked() },
            restore = { restoreTouchableLocked() },
            settle = { if (settleDelayMs > 0L) delay(settleDelayMs) },
            block = block,
        )
    }

    /** Current overlay window bounds in screen pixels, or null when not shown. Call on the main thread. */
    override fun overlayBoundsOnScreen(): OverlayRect? {
        val view = root ?: return null
        if (view.width <= 0 || view.height <= 0) return null
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return OverlayRect(location[0], location[1], location[0] + view.width, location[1] + view.height)
    }

    fun coversScreenPoint(x: Float, y: Float): Boolean = overlayBoundsOnScreen()?.contains(x, y) == true

    fun isCommandInputShowing(): Boolean = inputMode

    /** Switches the floating bar itself into an inline text field and shows the IME. */
    fun beginCommandInput() = onMain {
        if (inputMode || currentRequest != null) return@onMain
        if (!ensureOverlay()) return@onMain
        collapsed = false
        cancelModeTransitionLocked()
        inputMode = true
        inputEdit?.setText("")
        updateInputSendState()
        applyInputWindowModeLocked(true)
        applyModeLocked()
        onCommandInputStart?.invoke()
        val edit = inputEdit
        edit?.postDelayed({
            if (inputMode && inputEdit === edit) {
                edit.requestFocus()
                val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 80)
    }

    private fun cancelCommandInput() = onMain {
        if (inputMode) exitCommandInputLocked(cancelled = true)
    }

    private fun submitCommandInput() {
        if (!inputMode) return
        val text = inputEdit?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        exitCommandInputLocked(cancelled = false) {
            onCommandSubmit?.invoke(text)
        }
    }

    private fun updateInputSendState() {
        val send = inputSendButton ?: return
        val enabled = !inputEdit?.text.isNullOrBlank()
        send.isEnabled = enabled
        send.alpha = if (enabled) 1f else 0.55f
    }

    private fun exitCommandInputLocked(cancelled: Boolean, afterRestore: (() -> Unit)? = null) {
        if (!inputMode) {
            afterRestore?.invoke()
            return
        }
        inputMode = false
        val edit = inputEdit
        edit?.let { view ->
            val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
            view.clearFocus()
            view.setText("")
        }
        applyInputWindowModeLocked(false)
        applyModeLocked()
        if (cancelled) onCommandInputCancel?.invoke()
        afterRestore?.invoke()
    }

    private fun applyInputWindowModeLocked(active: Boolean) {
        val current = root ?: return
        val lp = current.layoutParams as? WindowManager.LayoutParams ?: return
        if (active) {
            if (inputOriginalFlags == null) {
                inputOriginalFlags = lp.flags
                inputOriginalSoftInput = lp.softInputMode
            }
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            lp.width = dp(COMPACT_WIDTH_DP)
            lp.height = dp(COMPACT_HEIGHT_DP)
            lp.y = topSafeInsetPx() + dp(COMPACT_MARGIN_DP)
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            lp.flags = inputOriginalFlags ?: (lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            lp.softInputMode = inputOriginalSoftInput ?: 0
            inputOriginalFlags = null
            inputOriginalSoftInput = null
            lp.width = dp(COMPACT_WIDTH_DP)
            lp.height = dp(COMPACT_HEIGHT_DP)
            lp.y = topSafeInsetPx() + dp(COMPACT_MARGIN_DP)
        }
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        runCatching { windowManager.updateViewLayout(current, lp) }
    }

    private fun applyNotTouchableLocked() {
        // The confirmation manager may already have completed while the binder coroutine has not
        // hidden the confirm bar yet; never dispatch a gesture over a stale confirm bar.
        if (currentRequest != null && !confirmationManager.hasPending()) {
            currentRequest = null
            clearConfirmButtonListenersLocked()
            _confirmationVisible.value = false
            applyModeLocked()
        }
        val view = root ?: return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        if (suppressedOriginalFlags == null) suppressedOriginalFlags = lp.flags
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        runCatching { windowManager.updateViewLayout(view, lp) }
    }

    private fun restoreTouchableLocked() {
        val saved = suppressedOriginalFlags
        suppressedOriginalFlags = null
        val view = root ?: return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        lp.flags = saved ?: (lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv())
        lp.flags = if (currentRequest != null) {
            lp.flags or WindowManager.LayoutParams.FLAG_SECURE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
        }
        runCatching { windowManager.updateViewLayout(view, lp) }
    }

    fun release() = onMain {
        cancelFlashLocked()
        currentRequest = null
        clearConfirmButtonListenersLocked()
        _confirmationVisible.value = false
        barDesiredVisible = false
        collapsed = false
        if (inputMode) exitCommandInputLocked(cancelled = true)
        removeViewLocked()
    }

    private fun refreshWindowBackendLocked() {
        val service = DroidCueAccessibilityService.instance?.takeIf { it.isConnected() }
        val nextContext: Context = service ?: appContext
        val nextAccessibility = service != null
        if (nextContext === windowContext && nextAccessibility == useAccessibilityOverlay) return
        if (inputMode) exitCommandInputLocked(cancelled = true)
        if (root != null) removeViewLocked()
        windowContext = nextContext
        windowManager = nextContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        useAccessibilityOverlay = nextAccessibility
    }

    private fun ensureOverlay(): Boolean {
        refreshWindowBackendLocked()
        if (root != null) return true
        if (!canShow()) {
            removeViewLocked()
            return false
        }
        val ctx = windowContext
        val container = OverlayRootLayout(ctx)
        buildBarViews(container)
        buildConfirmViews(container)
        val edge = OverlayEdgeProgressView(ctx).apply {
            visibility = View.GONE
            setOnClickListener { expandFromEdge() }
        }
        container.addView(edge, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        edgeView = edge
        val type = if (useAccessibilityOverlay) {
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        } else {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        }
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        val flags = if (suppressGate.isActive) baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else baseFlags
        val p = WindowManager.LayoutParams(
            dp(COMPACT_WIDTH_DP),
            dp(COMPACT_HEIGHT_DP),
            type,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = topSafeInsetPx() + dp(COMPACT_MARGIN_DP)
            // Keep window coordinates relative to the physical screen top. Without this the
            // system fits the window below the status bar automatically, doubling our own inset
            // and leaving the collapsed edge strip floating below the screen edge.
            setFitInsetsTypes(0)
        }
        val added = runCatching { windowManager.addView(container, p) }.isSuccess
        if (!added) {
            root = null
            return false
        }
        root = container
        return true
    }

    private fun buildBarViews(parent: FrameLayout) {
        val ctx = parent.context
        val bar = CollapsibleBarLayout(ctx, dp(COLLAPSE_SWIPE_DP)) { collapseFromFloating() }.apply {
            background = rounded(24, DARK_BAR)
            visibility = View.GONE
        }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(5), dp(5), dp(5))
        }
        val scroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            isFocusable = false
            isClickable = false
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        val status = TextView(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            isFocusable = false
        }
        val transcript = TextView(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            isSingleLine = true
            ellipsize = null
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            isFocusable = false
        }
        scroll.isClickable = true
        scroll.contentDescription = UiText.translate("手动输入指令")
        scroll.setOnClickListener {
            root?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onCommandTap?.invoke()
        }
        // HorizontalScrollView consumes drag/tap gestures without reliably invoking click listeners,
        // so recognize a single tap explicitly while still allowing horizontal scrolling.
        val tapDetector = GestureDetector(
            ctx,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent): Boolean = true
                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    root?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onCommandTap?.invoke()
                    return true
                }
            },
        )
        scroll.setOnTouchListener { _, event ->
            tapDetector.onTouchEvent(event)
            false
        }
        val button = TextView(ctx).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(0xFFFFFFFF.toInt())
            gravity = Gravity.CENTER
            minWidth = dp(48)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true
            isEnabled = true
        }
        val inputRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(5), dp(5))
            visibility = View.GONE
        }
        val cancelInput = TextView(ctx).apply {
            text = UiText.translate("取消")
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(dp(4), 0, dp(4), 0)
            isClickable = true
            setOnClickListener { cancelCommandInput() }
        }
        val editInput = ScrollableInlineEditText(ctx).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setHintTextColor(0xFFFFFFFF.toInt())
            hint = ""
            textSize = 14f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSingleLine = true
            maxLines = 1
            setHorizontallyScrolling(true)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(8), 0, dp(8), 0)
            background = rounded(18, 0xFF223A40.toInt())
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setSelectAllOnFocus(false)
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                runCatching {
                    val cursor = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        setColor(0xFFFFFFFF.toInt())
                        setSize(dp(2), dp(16))
                    }
                    textCursorDrawable = cursor
                }
            }
        }
        val sendInput = TextView(ctx).apply {
            text = UiText.translate("发送")
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            background = rounded(18, ORANGE)
            setPadding(dp(10), 0, dp(10), 0)
            isClickable = true
            isEnabled = false
            alpha = 0.55f
            setOnClickListener { submitCommandInput() }
        }
        editInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateInputSendState()
        })
        editInput.setOnEditorActionListener { _, actionId, event ->
            val enterKey = event != null &&
                (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEND || enterKey) {
                submitCommandInput()
                true
            } else {
                false
            }
        }
        inputRow.addView(cancelInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)))
        inputRow.addView(
            editInput,
            LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            },
        )
        inputRow.addView(sendInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(30)))
        val progress = OverlayProgressView(ctx)
        scroll.addView(transcript, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // Fixed-width status slot sized to the longest label ("自动执行", 4 CJK chars) measured with
        // the actual paint/font scale so it never truncates while the transcript/terminate button
        // keep their layout.
        val measuredStatus = ceil(status.paint.measureText("自动执行")).toInt() + dp(4)
        val statusWidthPx = maxOf(dp(STATUS_WIDTH_DP), measuredStatus)
        row.addView(status, LinearLayout.LayoutParams(statusWidthPx, dp(BUTTON_HEIGHT_DP)).apply {
            marginEnd = dp(4)
        })
        row.addView(scroll, LinearLayout.LayoutParams(0, dp(BUTTON_HEIGHT_DP), 1f))
        row.addView(button, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(BUTTON_HEIGHT_DP)))
        bar.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        bar.addView(inputRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        bar.addView(progress, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        parent.addView(bar, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        barContainer = bar
        barRow = row
        this.inputRow = inputRow
        inputEdit = editInput
        inputSendButton = sendInput
        statusView = status
        transcriptView = transcript
        transcriptScroll = scroll
        actionButton = button
        progressView = progress
    }

    private fun buildConfirmViews(parent: FrameLayout) {
        val row = LinearLayout(parent.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = rounded(24, DARK_BAR).apply { setStroke(dp(2), AMBER) }
            visibility = View.GONE
        }
        val reject = compactButton(UiText.translate("拒绝"), fill = SECONDARY_BTN, textColor = 0xFFFFFFFF.toInt()) {}
        val allow = compactButton(UiText.translate("允许"), fill = ORANGE, textColor = 0xFFFFFFFF.toInt()) {}
        confirmRejectButton = reject
        confirmAllowButton = allow
        row.addView(reject, LinearLayout.LayoutParams(0, dp(BUTTON_HEIGHT_DP), 1f))
        row.addView(allow, LinearLayout.LayoutParams(0, dp(BUTTON_HEIGHT_DP), 1f).apply {
            marginStart = dp(4)
        })
        parent.addView(row, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        confirmBar = row
    }

    private fun compactButton(
        text: String,
        fill: Int,
        textColor: Int,
        onClick: () -> Unit,
    ): TextView = TextView(windowContext).apply {
        this.text = text
        textSize = 13f
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        setTextColor(textColor)
        background = rounded(19, fill)
        setPadding(dp(4), 0, dp(4), 0)
        isClickable = true
        isEnabled = true
        contentDescription = text
        setOnClickListener { onClick() }
    }

    private fun renderLabelLocked(status: String, transcript: String) {
        statusView?.let { view ->
            if (view.text.toString() != status) view.text = status
        }
        val scroll = transcriptScroll ?: return
        val view = transcriptView ?: return
        val clean = OverlayTextFormatter.transcript(transcript)
        if (view.text.toString() == clean) return
        view.text = clean
        view.alpha = 1f
        if (clean.isEmpty()) {
            scroll.scrollTo(0, 0)
            return
        }
        // Keep the newest words visible: tail-follow instead of a looping marquee that starts from the oldest text.
        scroll.post { scroll.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun renderContentLocked() {
        val action = actionButton ?: return
        val flash = flashTone
        if (flash != null) {
            action.visibility = View.GONE
            renderLabelLocked(
                UiText.translate(if (flash == OverlayTone.Success) "完成" else "失败"),
                if (flash == OverlayTone.Failed) flashMessage else "",
            )
        } else {
            action.visibility = View.VISIBLE
            renderLabelLocked(barLabel, barTranscript)
            barAction?.let { renderActionLocked(it) }
        }
    }

    private fun renderProgressLocked() {
        val flash = flashTone
        val progress = if (flash != null) OverlayProgress.Determinate(1, 1) else barProgress
        val tone = flash ?: barTone
        progressView?.apply {
            this.tone = tone
            this.progress = progress
        }
        edgeView?.apply {
            this.tone = tone
            this.progress = progress
        }
    }

    private fun renderActionLocked(action: OverlayAction) {
        actionButton?.apply {
            text = action.label
            contentDescription = action.label
            background = rounded(19, if (action.danger) ORANGE else SECONDARY_BTN)
            setOnClickListener { action.onClick() }
        }
    }

    private fun applyModeLocked() {
        root ?: return
        val confirming = currentRequest != null
        // Screen capture must not read the phone-only confirmation bar while it is shown.
        applySecureFlagLocked(confirming)
        val flashing = flashTone != null
        val showBar = !confirming && (barDesiredVisible || flashing)
        if (!confirming && !showBar) {
            removeViewLocked()
            return
        }
        if (inputMode && !confirming) {
            cancelModeTransitionLocked()
            applyWindowModeLocked(false)
            barContainer?.visibility = View.VISIBLE
            confirmBar?.visibility = View.GONE
            edgeView?.visibility = View.GONE
            barRow?.visibility = View.GONE
            inputRow?.visibility = View.VISIBLE
            renderProgressLocked()
            return
        }
        // While the pill is sliding vertically between the expanded and edge modes, state
        // updates may keep arriving (partial transcript, progress); keep the sliding pill
        // visible and only refresh its content until the transition finishes.
        if (transitionTargetCollapsed != null && !confirming) {
            barContainer?.visibility = View.VISIBLE
            confirmBar?.visibility = View.GONE
            edgeView?.visibility = View.GONE
            renderContentLocked()
            renderProgressLocked()
            return
        }
        val collapsedMode = !confirming && collapsed
        cancelModeTransitionLocked()
        applyWindowModeLocked(collapsedMode)
        barContainer?.visibility = if (showBar && !collapsedMode) View.VISIBLE else View.GONE
        confirmBar?.visibility = if (confirming) View.VISIBLE else View.GONE
        edgeView?.visibility = if (showBar && collapsedMode) View.VISIBLE else View.GONE
        barRow?.visibility = View.VISIBLE
        inputRow?.visibility = View.GONE
        renderContentLocked()
        renderProgressLocked()
        if (showBar && !collapsedMode) transcriptScroll?.post { transcriptScroll?.fullScroll(View.FOCUS_RIGHT) }
    }

    private fun applySecureFlagLocked(secure: Boolean) {
        val view = root ?: return
        val lp = view.layoutParams as? WindowManager.LayoutParams ?: return
        val next = if (secure) {
            lp.flags or WindowManager.LayoutParams.FLAG_SECURE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_SECURE.inv()
        }
        if (next == lp.flags) return
        lp.flags = next
        runCatching { windowManager.updateViewLayout(view, lp) }
    }

    private fun applyWindowModeLocked(collapsedMode: Boolean) {
        cancelModeTransitionLocked()
        val current = root ?: return
        val lp = current.layoutParams as? WindowManager.LayoutParams ?: return
        // Keep the same horizontal footprint in both modes; only the vertical position/height
        // changes, so collapsing/expanding never animates left or right.
        val wantW = dp(COMPACT_WIDTH_DP)
        val wantH = dp(if (collapsedMode) EDGE_HEIGHT_DP else COMPACT_HEIGHT_DP)
        val wantY = if (collapsedMode) 0 else topSafeInsetPx() + dp(COMPACT_MARGIN_DP)
        if (lp.width == wantW && lp.height == wantH && lp.y == wantY) return
        lp.width = wantW
        lp.height = wantH
        lp.y = wantY
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        runCatching { windowManager.updateViewLayout(current, lp) }
    }

    private fun topSafeInsetPx(): Int {
        val statusBar = appContext.resources.getIdentifier("status_bar_height", "dimen", "android")
            .takeIf { it > 0 }?.let { appContext.resources.getDimensionPixelSize(it) } ?: dp(24)
        val insetsTop = runCatching {
            windowManager.currentWindowMetrics.windowInsets
                .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout())
                .top
        }.getOrDefault(0)
        return maxOf(statusBar, insetsTop)
    }

    /**
     * Programmatic collapse/expand (voice/local commands and overlay_control). Works even before
     * the window is attached so the preference applies as soon as the bar is shown; an active
     * confirmation bar is never hidden or collapsed. Must run on the main thread.
     */
    override suspend fun setEdgeCollapsed(collapse: Boolean): Boolean =
        withContext(Dispatchers.Main.immediate) {
            if (currentRequest != null || inputMode) return@withContext false
            if (collapse) {
                if (!collapsed) {
                    collapsed = true
                    if (root != null) startModeTransitionLocked(collapse = true)
                }
            } else if (collapsed) {
                collapsed = false
                if (root != null) startModeTransitionLocked(collapse = false)
            }
            true
        }

    internal val edgeCollapsedForTest: Boolean
        get() = collapsed

    private fun collapseFromFloating() {
        if (collapsed || currentRequest != null || inputMode || root == null) return
        collapsed = true
        root?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        startModeTransitionLocked(collapse = true)
    }

    private fun expandFromEdge() {
        if (!collapsed || currentRequest != null) return
        collapsed = false
        root?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        startModeTransitionLocked(collapse = false)
    }

    /**
     * Vertical-only transition between the expanded pill and the top-edge strip.
     * The window width is kept constant (240dp); only [WindowManager.LayoutParams.y] changes.
     */
    private fun startModeTransitionLocked(collapse: Boolean) {
        val current = root ?: return
        val lp = current.layoutParams as? WindowManager.LayoutParams ?: return
        cancelModeTransitionLocked()
        val compactHeight = dp(COMPACT_HEIGHT_DP)
        val expandedY = topSafeInsetPx() + dp(COMPACT_MARGIN_DP)
        val startY: Int
        val targetY: Int
        if (collapse) {
            transitionTargetCollapsed = true
            lp.width = dp(COMPACT_WIDTH_DP)
            lp.height = compactHeight
            startY = lp.y
            targetY = -compactHeight
        } else {
            transitionTargetCollapsed = false
            lp.width = dp(COMPACT_WIDTH_DP)
            lp.height = compactHeight
            // Start at the visible top-edge bar position and slide straight down. Starting
            // above the screen (negative y) made the edge bar vanish and played a short
            // off-screen pause before the pill appeared, which looked like a hide animation.
            lp.y = 0
            startY = 0
            targetY = expandedY
            barContainer?.visibility = View.VISIBLE
            confirmBar?.visibility = View.GONE
            edgeView?.visibility = View.GONE
            renderContentLocked()
            renderProgressLocked()
        }
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        runCatching { windowManager.updateViewLayout(current, lp) }
        val animator = ValueAnimator.ofFloat(startY.toFloat(), targetY.toFloat()).apply {
            duration = MODE_TRANSITION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                if (modeAnimator !== va) return@addUpdateListener
                val view = root ?: return@addUpdateListener
                val params = view.layoutParams as? WindowManager.LayoutParams ?: return@addUpdateListener
                val nextY = (va.animatedValue as Float).roundToInt()
                if (params.y == nextY) return@addUpdateListener
                params.y = nextY
                runCatching { windowManager.updateViewLayout(view, params) }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (modeAnimator !== animation) return
                    modeAnimator = null
                    transitionTargetCollapsed = null
                    applyModeLocked()
                }
            })
        }
        modeAnimator = animator
        animator.start()
    }

    private fun cancelModeTransitionLocked() {
        val animator = modeAnimator
        modeAnimator = null
        transitionTargetCollapsed = null
        if (animator != null) runCatching { animator.cancel() }
    }

    private fun cancelFlashLocked() {
        flashRunnable?.let { mainHandler.removeCallbacks(it) }
        flashRunnable = null
        flashTone = null
        flashMessage = ""
    }

    private fun removeViewLocked() {
        cancelModeTransitionLocked()
        clearConfirmButtonListenersLocked()
        val current = root ?: return
        runCatching { windowManager.removeView(current) }
        root = null
        suppressedOriginalFlags = null
        barContainer = null
        barRow = null
        inputRow = null
        inputEdit = null
        inputSendButton = null
        inputOriginalFlags = null
        inputOriginalSoftInput = null
        statusView = null
        transcriptView = null
        transcriptScroll = null
        actionButton = null
        progressView = null
        edgeView = null
        confirmBar = null
        confirmRejectButton = null
        confirmAllowButton = null
        boundConfirmInstanceId = null
    }

    private fun rounded(radiusDp: Int, color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(radiusDp).toFloat()
        setColor(color)
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    private inner class OverlayRootLayout(context: Context) : FrameLayout(context) {
        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
            if (inputMode && event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                cancelCommandInput()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
    }

    /**
     * Single-line overlay input that scrolls horizontally by dragging instead of moving the cursor
     * or selecting text. Tapping still places the cursor and shows the keyboard.
     */
    private class ScrollableInlineEditText(context: Context) : EditText(context) {
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startScrollX = 0
        private var dragging = false

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    startScrollX = scrollX
                    dragging = false
                    isPressed = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (!dragging && abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxScroll = maxScrollX()
                        scrollX = (startScrollX - dx.roundToInt()).coerceIn(0, maxScroll)
                        return true
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    isPressed = false
                    if (!dragging) {
                        requestFocus()
                        placeCursorAt(event.x)
                        showKeyboard()
                        performClick()
                    }
                    dragging = false
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    isPressed = false
                    dragging = false
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun maxScrollX(): Int {
            val layout = layout ?: return 0
            val viewport = width - totalPaddingLeft - totalPaddingRight
            return (layout.getLineWidth(0).roundToInt() - viewport).coerceAtLeast(0)
        }

        private fun placeCursorAt(x: Float) {
            val layout = layout ?: return
            val contentX = (x - totalPaddingLeft + scrollX).coerceAtLeast(0f)
            val offset = layout.getOffsetForHorizontal(0, contentX)
            val length = text?.length ?: 0
            setSelection(offset.coerceIn(0, length))
        }

        private fun showKeyboard() {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    private class CollapsibleBarLayout(
        context: Context,
        private val thresholdPx: Int,
        private val onSwipeUp: () -> Unit,
    ) : FrameLayout(context) {
        private var downY = 0f
        private var tracking = false

        override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = ev.rawY
                    tracking = true
                    return false
                }
                MotionEvent.ACTION_MOVE -> if (checkSwipe(ev)) return true
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
            }
            return false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downY = event.rawY
                    tracking = true
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    checkSwipe(event)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> tracking = false
            }
            return true
        }

        private fun checkSwipe(ev: MotionEvent): Boolean {
            if (!tracking) return false
            if (downY - ev.rawY >= thresholdPx) {
                tracking = false
                onSwipeUp()
                return true
            }
            return false
        }
    }

    companion object {
        const val COMPACT_WIDTH_DP = 240
        const val COMPACT_HEIGHT_DP = 48
        const val BUTTON_HEIGHT_DP = 38
        const val STATUS_WIDTH_DP = 44
        const val EDGE_HEIGHT_DP = 20
        const val COMPACT_MARGIN_DP = 8
        const val COLLAPSE_SWIPE_DP = 24
        const val MODE_TRANSITION_MS = 180L
        const val FLASH_MS = 650L
        const val SUPPRESS_SETTLE_MS = 70L
        const val ORANGE = 0xFFE4532B.toInt()
        const val AMBER = 0xFFF0BD62.toInt()
        const val SECONDARY_BTN = 0xFF35505A.toInt()
        const val DARK_BAR = 0xFF162A2E.toInt()
    }
}
