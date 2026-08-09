package dev.motionkey.ui

/** Where the recognition HUD sits over the preview. */
enum class HudAnchor { BOTTOM, TOP }

/**
 * Keeps the HUD off the user's hand.
 *
 * The HUD is small and translucent, but a creator standing across the room and
 * gesturing low — at chest height, or with the phone tilted up — still ends up
 * with their hand behind it, which is the one thing they need to see to aim. So
 * the HUD moves to the other end of the frame when the hand comes into the band
 * it occupies.
 *
 * **With hysteresis, deliberately.** A single threshold would make the HUD jump
 * back and forth every frame while the wrist hovers on the line, which is worse
 * than being covered. It moves out of the way at [EVICT] and only returns once
 * the hand is clearly out of the way at [RETURN]; in between it stays where it
 * is. The HUD's *size* never changes — only which end of the frame it is pinned
 * to — so nothing about it reflows.
 *
 * Pure Kotlin so `HudPlacementTest` pins the thresholds and the hysteresis.
 */
object HudPlacement {

    /** Wrist below this fraction of the frame height is behind a bottom HUD. */
    const val EVICT = 0.62f

    /** Wrist above this is clear of it again. */
    const val RETURN = 0.50f

    /**
     * Where the HUD should be, given where it is now.
     *
     * [wristY] is the wrist's y in frame coordinates (0 at the top, 1 at the
     * bottom), or null when no hand is visible.
     */
    fun anchor(current: HudAnchor, wristY: Float?): HudAnchor {
        // No hand to avoid: home position, which is where the eye expects it.
        if (wristY == null) return HudAnchor.BOTTOM
        return when {
            wristY >= EVICT -> HudAnchor.TOP
            wristY <= RETURN -> HudAnchor.BOTTOM
            else -> current
        }
    }
}
