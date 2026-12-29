package dev.droidcue.app.agent

import android.util.Log
import dev.droidcue.app.accessibility.ElementTargetSpec
import dev.droidcue.app.accessibility.ScreenElement
import dev.droidcue.app.accessibility.UiSnapshot
import dev.droidcue.app.accessibility.pageContextFingerprint
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Release-visible diagnostics (tag DroidCueDiag) for device-only capture/stale/target issues.
 * Never logs secrets, full user input, or full screen text; labels are truncated.
 */
internal object DroidCueDiag {
    const val TAG = "DroidCueDiag"

    fun log(message: String) {
        runCatching { Log.i(TAG, message.take(900)) }
    }

    private fun hashText(text: String): String {
        if (text.isEmpty()) return "0"
        var h = 0
        for (c in text) h = 31 * h + c.code
        return Integer.toHexString(h)
    }

    fun briefText(raw: String, max: Int = 18): String =
        raw.replace('\n', ' ').replace('\r', ' ').trim().take(max)

    fun snapshotBrief(snap: UiSnapshot): String = buildString {
        append("id=").append(snap.id)
        append(" pkg=").append(snap.packageName)
        append(" windows=").append(snap.windowPackages.joinToString(","))
        append(" widHash=").append(hashText(snap.windowIdentity))
        append(" fp=").append(snap.fingerprint)
        append(" busy=").append(snap.busy)
        append(" scanIncomplete=").append(snap.sensitiveScanIncomplete)
        append(" sensitive=").append(snap.hasSensitiveField)
        append(" elems=").append(snap.elements.size)
        append(" pageLen=").append(snap.pageText.length)
        append(" pageHash=").append(hashText(snap.pageText))
        append(" winVer=").append(snap.windowVersion)
        append(" contentVer=").append(snap.contentVersion)
    }

    fun describeElement(element: ScreenElement): String = buildString {
        append("id=").append(element.id)
        append(" src=").append(element.source)
        append(" cls=").append(element.className.take(36))
        append(" viewId=").append(element.viewId.take(72))
        append(" bounds=").append(element.boundsText.ifBlank { "null" })
        append(" label=\"").append(briefText(element.label)).append("\"")
        append(" textLen=").append(element.text.length)
        append(" descLen=").append(element.description.length)
        append(" hintLen=").append(element.hint.length)
        append(" clickable=").append(element.clickable)
        append(" checkable=").append(element.checkable)
        append(" editable=").append(element.editable)
        append(" checked=").append(element.checked)
        append(" enabled=").append(element.enabled)
        append(" pkg=").append(element.packageName)
    }

    /** Safe argument summary for diagnostics (never logs typed text or long URLs). */
    fun safeCallArgs(callName: String, args: JsonObject): String = buildString {
        fun safeKey(key: String) = key in setOf(
            "snapshotId", "elementId", "x", "y", "x1", "y1", "x2", "y2", "key", "direction",
            "ms", "timeoutMs", "value", "count", "action",
        )
        val parts = mutableListOf<String>()
        for ((key, value) in args) {
            val primitive = value as? JsonPrimitive
            when {
                key == "text" -> parts += "textLen=${primitive?.contentOrNull?.length ?: 0}"
                key == "url" -> parts += "urlLen=${primitive?.contentOrNull?.length ?: 0}"
                safeKey(key) && primitive != null -> parts += "$key=${primitive.contentOrNull}"
                key == "package" || key == "app" -> parts += "$key=${primitive?.contentOrNull?.take(80)}"
                else -> parts += "$key=…"
            }
        }
        append(callName).append("(").append(parts.joinToString(",")).append(")")
    }

    fun diffSnapshots(
        expected: UiSnapshot,
        current: UiSnapshot,
        contextTarget: ElementTargetSpec? = null,
    ): String = buildString {
        if (expected.packageName != current.packageName) {
            append("package=").append(expected.packageName).append("->").append(current.packageName).append("; ")
        }
        if (expected.windowPackages != current.windowPackages) {
            append("windowPackages=").append(expected.windowPackages.joinToString(","))
                .append("->").append(current.windowPackages.joinToString(",")).append("; ")
        }
        if (expected.windowIdentity != current.windowIdentity) {
            append("windowIdentityChanged; ")
        }
        val expFp = expected.continuityFingerprint()
        val curFp = current.continuityFingerprint()
        if (expFp != curFp) {
            append("continuityFp=").append(expFp).append("->").append(curFp).append("; ")
        }
        val expCtx = pageContextFingerprint(expected.packageName, expected.elements)
        val curCtx = pageContextFingerprint(current.packageName, current.elements)
        if (expCtx != curCtx) {
            append("contextFp=").append(expCtx).append("->").append(curCtx).append("; ")
        }
        val expTree = expected.elements.filter { it.source != "ocr" }
        val curTree = current.elements.filter { it.source != "ocr" }
        if (expTree.size != curTree.size) {
            append("treeElems=").append(expTree.size).append("->").append(curTree.size).append("; ")
        }
        val limit = minOf(expTree.size, curTree.size)
        var reported = 0
        for (i in 0 until limit) {
            if (reported >= 3) break
            val a = expTree[i]
            val b = curTree[i]
            val changes = mutableListOf<String>()
            fun field(name: String, left: String, right: String) {
                if (left != right) {
                    changes += "$name=\"${briefText(left, 14)}\"->\"${briefText(right, 14)}\""
                }
            }
            field("text", a.text, b.text)
            field("desc", a.description, b.description)
            field("hint", a.hint, b.hint)
            field("labelHint", a.labelHint, b.labelHint)
            field("viewId", a.viewId, b.viewId)
            field("class", a.className, b.className)
            field("bounds", a.boundsText, b.boundsText)
            field("checked", a.checked.toString(), b.checked.toString())
            field("clickable", a.clickable.toString(), b.clickable.toString())
            field("editable", a.editable.toString(), b.editable.toString())
            field("checkable", a.checkable.toString(), b.checkable.toString())
            field("enabled", a.enabled.toString(), b.enabled.toString())
            if (changes.isNotEmpty()) {
                append("elem[$i/id=${a.id}->${b.id}] ").append(changes.joinToString(",")).append("; ")
                reported++
            }
        }
        if (reported == 0 && expTree.size == curTree.size && expFp == curFp) {
            append("noTreeDiff; ")
        }
        if (contextTarget != null) {
            append("target=").append(contextTarget.viewId.take(48)).append("/").append(contextTarget.className.take(24))
        }
    }
}
