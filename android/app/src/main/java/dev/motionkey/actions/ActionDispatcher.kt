package dev.motionkey.actions

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log

/**
 * Runs the creator action a recognized gesture is bound to.
 *
 * The binding is *not* here and it is not in the model either: it is chosen by
 * the user when they create the gesture, stored on the phone in
 * `GestureRegistry`, and resolved at recognition time by
 * [dev.motionkey.inference.GestureBindings]. This object only knows how to
 * perform each action, so a gesture called anything at all works without a code
 * change — and re-pointing one takes effect on the next gesture, with no
 * retraining.
 *
 * **Nothing here may throw.** Dispatch runs inside the camera analysis loop, and
 * feedback is a side effect of recognition, not a precondition for it. A missing
 * VIBRATE permission once escaped as a `SecurityException`, unwound past the
 * trigger bookkeeping, and was swallowed as a dropped camera frame — the app
 * showed confident predictions and a trigger count stuck at zero, with no error
 * anywhere. Every outcome is now a returned [ActionOutcome], and feedback
 * failures degrade the action instead of cancelling it.
 *
 * Feedback is per gesture ([haptics]/[sound]): both are presentation metadata
 * stored next to the action, so turning the tone off for one gesture is a local
 * edit that applies immediately, exactly like changing which action it fires.
 *
 * [ActionOutcome.Performed.label] carries the *result* ("Recording started",
 * "Highlight 3 marked at 0:14") and not the name of the action that was asked
 * for: "action fired" is not something a user can check.
 */
object ActionDispatcher {

    private const val TAG = "ActionDispatcher"

    /**
     * Performs the action with id [actionId] on behalf of [gestureName] (the
     * user's own name for the gesture, for logging).
     *
     * [studio] is the creator surface to act on. It is optional so a test — or a
     * benchmark that only cares that dispatch works — can call this without one;
     * with no studio the action still reports itself, using its catalog label.
     */
    fun dispatch(
        context: Context,
        gestureName: String,
        actionId: String?,
        studio: CreatorStudio? = null,
        nowMs: Long = System.currentTimeMillis(),
        haptics: Boolean = true,
        sound: Boolean = true,
    ): ActionOutcome {
        val action = CreatorAction.fromId(actionId)
        if (action == null) {
            Log.w(TAG, "gesture=$gestureName has no action this build knows ($actionId)")
            return ActionOutcome.NoMapping(actionId)
        }
        // Feedback first so it lands as close to the gesture as possible, but
        // its success is reported rather than allowed to abort the action.
        val haptic = haptics && haptic(context)
        val audio = sound && beep()
        return try {
            when (val result = studio?.perform(action, nowMs)) {
                null -> ActionOutcome.Performed(action.id, action.label, haptic, audio)

                is CreatorResult.Done -> {
                    Log.i(
                        TAG,
                        "gesture=$gestureName -> action=${action.id} result=\"${result.message}\" " +
                            "haptic=$haptic audio=$audio",
                    )
                    ActionOutcome.Performed(action.id, result.message, haptic, audio)
                }

                // Recognized, understood, nothing to act on. Not a failure.
                is CreatorResult.Unavailable -> {
                    Log.i(
                        TAG,
                        "gesture=$gestureName -> action=${action.id} unavailable: ${result.message}",
                    )
                    ActionOutcome.Unavailable(action.id, result.message)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "gesture=$gestureName action=${action.id} failed", e)
            ActionOutcome.Failed(actionId, e.message ?: e::class.java.simpleName)
        }
    }

    /**
     * One beat of a photo countdown: a short tap and a short blip.
     *
     * Deliberately not the same feedback as a fired action — the countdown is
     * three of these in a row and the capture is the event they lead up to, so a
     * count that felt like a trigger would make the photo itself unremarkable.
     * Shorter buzz, higher blip, and like everything else here it cannot throw:
     * a phone with no vibrator must not cost the user their photo.
     */
    fun tick(context: Context, haptics: Boolean = true, sound: Boolean = true) {
        if (haptics) {
            runCatching {
                val vibrator = context.getSystemService(Vibrator::class.java)
                if (vibrator?.hasVibrator() == true) {
                    vibrator.vibrate(VibrationEffect.createOneShot(25, 120))
                }
            }.onFailure { Log.w(TAG, "countdown haptic unavailable: ${it.message}") }
        }
        if (sound) {
            runCatching {
                ToneGenerator(AudioManager.STREAM_NOTIFICATION, 70)
                    .startTone(ToneGenerator.TONE_PROP_BEEP, 60)
            }.onFailure { Log.w(TAG, "countdown tone unavailable: ${it.message}") }
        }
    }

    /**
     * Vibrates, returning whether it worked. The VIBRATE permission is declared
     * in the manifest, but a user can revoke it and some builds simply have no
     * vibrator — neither is a reason to lose the trigger.
     */
    private fun haptic(context: Context): Boolean = try {
        val vibrator = context.getSystemService(Vibrator::class.java)
        if (vibrator?.hasVibrator() == true) {
            vibrator.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
            true
        } else {
            false
        }
    } catch (e: Exception) {
        Log.w(TAG, "haptic unavailable: ${e.message}")
        false
    }

    private fun beep(): Boolean = try {
        ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80)
            .startTone(ToneGenerator.TONE_PROP_ACK, 120)
        true
    } catch (e: Exception) {
        Log.w(TAG, "tone unavailable: ${e.message}")
        false
    }
}
