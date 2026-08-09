package dev.motionkey.ui

/**
 * Whether the full-frame white wash that says "a photo was just taken" is on
 * screen — as a value, so the one overlay in MotionKey that covers the camera
 * can be reasoned about off-device.
 *
 * ## The bug this type exists to make impossible
 *
 * The wash used to be a raw `Boolean` set by a coroutine that turned it on,
 * slept for the flash, and turned it off:
 *
 * ```
 * LaunchedEffect(photoCount) {
 *     if (photoCount == 0) return@LaunchedEffect
 *     firing = true
 *     delay(FLASH_MS)
 *     firing = false      // never reached if the effect is cancelled first
 * }
 * ```
 *
 * Entering gesture control cancels it, every time. The Activity clears the
 * previous session's captures in a `LaunchedEffect` — see
 * `CreatorStudio.reset` — so the recognition screen composes once with the
 * *old* photo count, the effect starts a flash for a photo taken minutes ago,
 * and the reset then drops the count to zero. That is a key change, so Compose
 * cancels the effect inside `delay`, `firing = false` never runs, and the
 * re-keyed effect returns early because the count is now zero. Nothing was left
 * that could ever clear it: **the camera sat behind a translucent white sheet
 * until the user navigated away and back**, which disposed the `remember` and
 * started a fresh one. Tapping *Start gesture control* was the reliable way to
 * trigger it, because that is the tap that resets the studio.
 *
 * Two rules fix it, and both are properties of this type rather than of the
 * effect that drives it:
 *
 *  1. **A flash starts only on an increase.** [onCount] fires when the count
 *     goes *up* while the screen is mounted. Entering with a stale count, and
 *     the reset that follows it, both leave the wash off — so the flash can no
 *     longer be started by a photo the user did not just take.
 *  2. **Settling only ever clears.** [settled] cannot turn the wash on, and it
 *     takes the count it belongs to, so a cancelled flash cannot clear a newer
 *     one that has already started.
 *
 * Together those mean the wash is off in every state except the ~120 ms after a
 * capture, whatever order the effects run in and whichever of them is
 * cancelled. `ShutterFlashTest` drives the full entry sequence.
 *
 * Pure Kotlin — no Compose, no Android — which is the point.
 */
data class ShutterFlash(
    /** The photo count already accounted for. */
    val seen: Int = 0,
    /** True while the white wash is drawn over the whole frame. */
    val firing: Boolean = false,
) {

    /**
     * A new photo count arrived.
     *
     * Fires only on an increase. A decrease is the session reset clearing the
     * previous run's captures, and an equal count is a redraw; neither is a
     * photo being taken, and neither may put anything over the camera.
     */
    fun onCount(count: Int): ShutterFlash =
        ShutterFlash(seen = count, firing = count > seen)

    /**
     * The flash for [count] is over — its timer elapsed, or its effect was
     * cancelled.
     *
     * Ignored unless [count] is still the flash on screen, so an older,
     * cancelled flash finishing late cannot cut a newer one short. It can never
     * turn the wash *on*, which is what makes "the wash is off" the state every
     * path converges to.
     */
    fun settled(count: Int): ShutterFlash =
        if (seen == count) copy(firing = false) else this

    companion object {

        /**
         * How long the wash is drawn for.
         *
         * Driven by the photo count rather than by a timestamp compared against
         * the screen's clock: that clock ticks four times a second, and a flash
         * this short sampled at 250 ms is a flash that sometimes does not
         * happen.
         */
        const val FLASH_MS = 120L

        /**
         * The state to open the recognition screen in.
         *
         * Seeded with whatever count is already in the snapshot, so a session
         * that captured photos an hour ago cannot flash on the way in — the
         * first thing this screen does must never be to cover the camera.
         */
        fun entering(count: Int): ShutterFlash = ShutterFlash(seen = count, firing = false)
    }
}
