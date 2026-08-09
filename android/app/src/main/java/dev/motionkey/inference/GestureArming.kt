package dev.motionkey.inference

/**
 * The safety catch between "gesture control started" and "a gesture can fire an
 * action".
 *
 * ## The bug this exists to make impossible
 *
 * Recognition used to begin the moment the recognition screen appeared. The
 * camera is bound for the whole life of the Activity, so landmark frames were
 * already flowing; the pipeline was constructed, the sliding window filled from
 * whatever the lens happened to be looking at, and about 1.6 seconds later the
 * classifier had a full window to judge. If the user was holding a gesture while
 * they opened the screen — which is exactly what happens when you are checking
 * whether the app recognizes a gesture you just performed, or when your hand is
 * near the phone because you just tapped it — an action fired that nobody asked
 * for. With "Start or stop video recording" bound, that is a take started or
 * ended by the act of navigating.
 *
 * Every other entry into the screen had the same shape: coming back from the
 * media viewer, returning from the camera-permission dialog, resuming the app
 * from the background.
 *
 * ## The rule
 *
 * After a reset, **the camera must observe a neutral state for
 * [neutralWindows] consecutive inference windows before anything can fire**.
 * Neutral means no hand in frame, or a window the model calls everyday movement:
 * either way the user is demonstrably not mid-gesture. Two windows is about two
 * thirds of a second of agreement on top of the 1.6-second window itself, so a
 * held gesture cannot slip through on one lucky frame — and it costs a user with
 * their hand already down nothing they will notice.
 *
 * This is a *separate* guard from [GestureGate], and deliberately so. The gate
 * decides whether a gesture was performed clearly enough to act on; this decides
 * whether the app has any business acting yet. Merging them would mean the state
 * that must survive a gesture (the latch, the cooldown) and the state that must
 * be destroyed on every entry (everything) lived in one object.
 *
 * Pure logic, no Android dependencies — see `GestureArmingTest`.
 */
class GestureArming(val neutralWindows: Int = DEFAULT_NEUTRAL_WINDOWS) {

    private var neutralSeen = 0
    private var armed = false

    /** True once the neutral sequence has completed and actions may fire. */
    val isArmed: Boolean get() = armed

    /** How many consecutive neutral windows have been observed so far. */
    val neutral: Int get() = neutralSeen

    /** 0..1 towards being armed, for the "Getting ready" indicator. */
    val progress: Float
        get() = if (armed) 1f else (neutralSeen.toFloat() / neutralWindows).coerceIn(0f, 1f)

    /**
     * Feeds one classified window. Returns whether gesture control is armed
     * *after* this observation.
     *
     * A single non-neutral window resets the count to zero rather than
     * decrementing it: the requirement is a neutral run, not a neutral average,
     * because a hand that keeps drifting in and out of a gesture is precisely the
     * case where firing would be wrong.
     */
    fun observe(neutralNow: Boolean): Boolean {
        if (armed) return true
        neutralSeen = if (neutralNow) neutralSeen + 1 else 0
        if (neutralSeen >= neutralWindows) {
            armed = true
            neutralSeen = neutralWindows
        }
        return armed
    }

    /**
     * Back to requiring the neutral sequence.
     *
     * Called on every entry into gesture control and after every interruption.
     * There is deliberately no way to arm without going through [observe]: a
     * "force armed" escape hatch is how this guarantee would erode, one
     * convenient caller at a time.
     */
    fun disarm() {
        neutralSeen = 0
        armed = false
    }

    companion object {

        /**
         * Consecutive neutral windows required before anything can fire.
         *
         * Windows arrive one per stride (~333 ms) and each covers the last 1.6 s,
         * so two of them is roughly two seconds of the camera agreeing that
         * nothing is being asked for.
         */
        const val DEFAULT_NEUTRAL_WINDOWS = 2
    }
}
