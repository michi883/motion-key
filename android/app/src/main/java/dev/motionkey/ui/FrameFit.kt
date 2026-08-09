package dev.motionkey.ui

/**
 * Maps landmark coordinates onto a preview pane of any size.
 *
 * Landmarks live in "square space": y is 0..1 down the frame and x is 0..[aspect]
 * across it (x is pre-multiplied by the frame's aspect ratio, so one unit is the
 * same distance on both axes). The pane is whatever size the layout gives it.
 *
 * The old overlay multiplied straight through by the pane's width and height,
 * which is only correct while the pane is exactly the frame's shape. That held by
 * accident — the one camera pane was laid out 3:4 — and would have silently
 * skewed the skeleton the moment recognition got a full-screen pane. Fitting the
 * frame inside the pane and centring it is what `PreviewView` does with
 * `FIT_CENTER`, so the drawing now agrees with the pixels underneath it.
 *
 * Pure maths, no Compose: `FrameFitTest` covers it.
 */
data class FrameFit(val scale: Float, val offsetX: Float, val offsetY: Float) {

    /** Pane x for a landmark x. */
    fun x(value: Float): Float = offsetX + value * scale

    /** Pane y for a landmark y. */
    fun y(value: Float): Float = offsetY + value * scale

    companion object {

        /**
         * Fits a frame of ratio [aspect] (width/height) inside [paneWidth] ×
         * [paneHeight], centred, preserving shape.
         */
        fun of(paneWidth: Float, paneHeight: Float, aspect: Float): FrameFit {
            if (paneWidth <= 0f || paneHeight <= 0f || aspect <= 0f) {
                return FrameFit(0f, 0f, 0f)
            }
            // In square space the frame is `aspect` wide and 1 tall.
            val scale = minOf(paneWidth / aspect, paneHeight)
            return FrameFit(
                scale = scale,
                offsetX = (paneWidth - aspect * scale) / 2f,
                offsetY = (paneHeight - scale) / 2f,
            )
        }
    }
}
