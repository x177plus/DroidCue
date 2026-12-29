package dev.droidcue.app.workflow

data class BoundsRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
}

/** Parses "left,top,right,bottom" into a rect with right >= left and bottom >= top. */
fun parseBounds(bounds: String?): BoundsRect? {
    val raw = bounds?.trim().orEmpty()
    if (raw.isEmpty()) return null
    val parts = raw.split(',').map { it.trim() }
    if (parts.size != 4) return null
    val nums = parts.map { it.toIntOrNull() ?: return null }
    val left = nums[0]
    val top = nums[1]
    val right = nums[2]
    val bottom = nums[3]
    if (right < left || bottom < top) return null
    return BoundsRect(left, top, right, bottom)
}

/** Center of "left,top,right,bottom" in screen pixels; a 1x1 point yields the point itself. */
fun boundsCenter(bounds: String?): Pair<Float, Float>? {
    val rect = parseBounds(bounds) ?: return null
    return rect.centerX to rect.centerY
}
