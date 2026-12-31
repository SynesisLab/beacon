package dev.beacon.feature.terminal

/**
 * DOM pointer state shared by the desktop and browser canvases.
 *
 * `MouseEvent.buttons` uses 1=left, 2=right, 4=middle, 8=back, 16=forward.
 * The frames/Chrome JSON transports use that mask directly. RFB uses a
 * different mask (1=left, 2=middle, 4=right, with back/forward in the extended
 * bits), so [domButtonsToRfb] is applied only at the RFB boundary.
 */
internal data class PointerSample(
    val x: Int,
    val y: Int,
    val pressed: Boolean,
    val buttons: Int,
    val touch: Boolean = false,
)

internal data class PointerEventData(
    val name: String,
    val x: Int,
    val y: Int,
    val buttons: Int,
    val button: String,
)

/** Convert Compose's Android button state to the DOM mask used by the web client. */
internal fun domButtonMask(
    primary: Boolean,
    secondary: Boolean,
    tertiary: Boolean,
    back: Boolean = false,
    forward: Boolean = false,
    pressed: Boolean,
    touch: Boolean,
): Int {
    if (touch) return if (pressed) 1 else 0
    var mask = 0
    if (primary) mask = mask or 1
    if (secondary) mask = mask or 2 // DOM right
    if (tertiary) mask = mask or 4 // DOM middle
    if (back) mask = mask or 8
    if (forward) mask = mask or 16
    // Some Android pointer sources report pressed without a button mask.
    // Retain the old left-button touch fallback for those sources.
    return if (mask == 0 && pressed) 1 else mask
}

/** Convert a DOM button mask to the RFB wire mask (noVNC _convertButtonMask). */
internal fun domButtonsToRfb(mask: Int): Int {
    var result = 0
    if (mask and 1 != 0) result = result or (1 shl 0) // left
    if (mask and 2 != 0) result = result or (1 shl 2) // right
    if (mask and 4 != 0) result = result or (1 shl 1) // middle
    if (mask and 8 != 0) result = result or (1 shl 7) // back
    if (mask and 16 != 0) result = result or (1 shl 8) // forward
    return result
}

/**
 * Turns pointer samples into the same event family as the web canvases:
 * press/release transitions plus movement, including hover movement. Button
 * transitions carry the changed button; movement carries `button="none"`.
 */
internal class PointerTracker {
    private var previousPosition: Pair<Int, Int>? = null
    private var previousButtons = 0

    fun accept(sample: PointerSample): List<PointerEventData> {
        val buttons = if (sample.touch) {
            if (sample.pressed) 1 else 0
        } else {
            sample.buttons
        }
        val positionChanged = previousPosition != null && previousPosition != (sample.x to sample.y)
        val pressedBits = buttons and previousButtons.inv()
        val releasedBits = previousButtons and buttons.inv()
        val events = ArrayList<PointerEventData>(2)

        if (releasedBits != 0) {
            events += event("mouseReleased", sample, buttons, releasedBits)
        }
        if (pressedBits != 0) {
            events += event("mousePressed", sample, buttons, pressedBits)
        }
        if (events.isEmpty() && positionChanged) {
            events += event("mouseMoved", sample, buttons, 0)
        }

        previousPosition = sample.x to sample.y
        previousButtons = buttons
        return events
    }

    private fun event(
        name: String,
        sample: PointerSample,
        buttons: Int,
        changedBits: Int,
    ): PointerEventData = PointerEventData(
        name = name,
        x = sample.x,
        y = sample.y,
        buttons = buttons,
        button = when {
            changedBits == 0 -> "none"
            changedBits and 1 != 0 -> "left"
            changedBits and 2 != 0 -> "right"
            changedBits and 4 != 0 -> "middle"
            // The Chrome web client maps back/forward to `none` as well.
            else -> "none"
        },
    )
}
