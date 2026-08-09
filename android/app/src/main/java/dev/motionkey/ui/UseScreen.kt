package dev.motionkey.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.motionkey.actions.CreatorStudio
import dev.motionkey.inference.RecognitionState
import dev.motionkey.inference.RecognitionStatus
import kotlinx.coroutines.delay

/** What the active gesture control screen can ask the Activity to do. */
class UseActions(
    val exit: () -> Unit,
    val stopRecognizing: () -> Unit,
    val toggleDiagnostics: () -> Unit,
    val openMedia: () -> Unit,
    val openHelp: () -> Unit,
)

/**
 * Gesture control, running: the camera, what MotionKey sees in it, and what the
 * creator surface did about it.
 *
 * The camera is the screen — the Activity draws the full-screen preview behind
 * this, and everything here floats on top of it. Three bands, all fixed:
 * controls and the two system states pinned to the top, the recognition HUD
 * anchored to whichever end of the frame the hand is *not* in, and the creator
 * surface at the bottom.
 *
 * **Two systems, two states, never merged.** Gesture recognition and the camera
 * are independent: recognition can be running while the camera is idle, and the
 * camera can be recording while recognition is stopped. That is why the two
 * pills survived a redesign whose whole purpose was removing status text — they
 * are not commentary, they are the answer to "is it listening?" and "is it
 * rolling?", and a creator who cannot tell them apart loses takes. It is also
 * why the button says **Stop gesture control** rather than "Stop".
 *
 * The shortcut list is not here. It lives on the landing page the user came
 * through moments ago, where it can be read without covering the frame they are
 * about to gesture into.
 *
 * Everything here comes from on-device state. No network call is made to reach
 * it, which is what the offline pill asserts.
 */
@Composable
fun UseScreen(
    state: RecognitionState,
    studio: CreatorStudio.Snapshot,
    nowMs: Long,
    hudAnchor: HudAnchor,
    /** Deferred: only built when the diagnostics panel is actually open. */
    diagnostics: () -> Diagnostics,
    diagnosticsExpanded: Boolean,
    captureError: String?,
    actions: UseActions,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxSize()) {
        Column(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ControlBar(state.running, actions)
            SystemStates(state.running, state.armed, studio, nowMs)
            captureError?.let {
                Text(
                    "Capture failed: $it",
                    Modifier
                        .fillMaxWidth()
                        .background(Color(0xCCB3261E), RoundedCornerShape(12.dp))
                        .padding(10.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White,
                )
            }
            // The HUD sits under the top band when the hand is low in frame.
            if (hudAnchor == HudAnchor.TOP) RecognitionHud(state)
        }

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (hudAnchor == HudAnchor.BOTTOM) RecognitionHud(state)
            CreatorSurface(studio, nowMs, onOpenMedia = actions.openMedia)
            DiagnosticsPanel(
                state = state,
                diagnostics = diagnostics,
                expanded = diagnosticsExpanded,
                onToggle = actions.toggleDiagnostics,
            )
        }

        // The count, centred over the frame — a sibling of the two bands, so it
        // cannot move either of them.
        (state.status as? RecognitionStatus.CountingDown)?.let { counting ->
            CountdownOverlay(counting.secondsLeft, Modifier.align(Alignment.Center))
        }

        ShutterFlashOverlay(studio.photoCount, Modifier.align(Alignment.Center))
    }
}

/**
 * The shutter: a white wash over the whole frame for a fifth of a second.
 *
 * The thumbnail sliding into the creator surface says a photo was *saved*; this
 * says one was *taken*, at the instant it was taken, which is the half a creator
 * standing three metres from the phone can actually perceive. Without it the
 * only evidence of a capture is a small tile changing in the corner.
 *
 * **This is the only thing in MotionKey that covers the camera, and it is the
 * one that stranded.** Every decision about when it is on screen lives in
 * [ShutterFlash], which explains the bug in full: a wash started for a stale
 * photo count, cancelled by the session reset before it could clear itself, and
 * left over the preview until the screen was disposed. The effect below now owns
 * only the timing — what it *means* is a value, and the value can never say
 * "wash on" for anything but a photo captured while this screen was up.
 *
 * Suppressed entirely when the phone has animations turned down — a full-screen
 * white flash is exactly the kind of thing that setting exists to stop.
 */
@Composable
private fun ShutterFlashOverlay(photoCount: Int, modifier: Modifier = Modifier) {
    if (rememberReducedMotion()) return
    // Seeded with the count that is already on screen: entering gesture control
    // is not a capture, whatever the previous session left in the snapshot.
    var flash by remember { mutableStateOf(ShutterFlash.entering(photoCount)) }
    LaunchedEffect(photoCount) {
        flash = flash.onCount(photoCount)
        if (!flash.firing) return@LaunchedEffect
        try {
            delay(ShutterFlash.FLASH_MS)
        } finally {
            // In `finally`, so cancellation — which is exactly what the session
            // reset does to this effect — clears the wash rather than stranding
            // it. Keyed on the count so a late-cancelled flash cannot cut short
            // the one that replaced it.
            flash = flash.settled(photoCount)
        }
    }
    val alpha by animateFloatAsState(
        targetValue = if (flash.firing) 0.85f else 0f,
        animationSpec = tween(if (flash.firing) 40 else 260),
        label = "shutterFlash",
    )
    if (alpha > 0.01f) {
        Box(modifier.fillMaxSize().background(Color.White.copy(alpha = alpha)))
    }
}

/**
 * The controls that must never scroll away: out of gesture control, stop
 * recognizing, the way to what was captured, and help.
 */
@Composable
private fun ControlBar(running: Boolean, actions: UseActions) {
    // Compact padding on all of them: at the default button padding they did not
    // fit a 1080px screen, and Compose resolved that by silently truncating the
    // last one to "M".
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DarkButton("Back", actions.exit)
        Button(
            onClick = actions.stopRecognizing,
            enabled = running,
            contentPadding = COMPACT_BUTTON,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC102027)),
        ) {
            // Never just "Stop": the other stoppable thing on this screen is the
            // video recording, and confusing the two costs a take. Both labels
            // stay on one line — a longer disabled label wrapped inside the
            // button and grew the whole top band.
            Text(
                if (running) "Stop gesture control" else "Stopped",
                color = Color.White,
                maxLines = 1,
                style = MaterialTheme.typography.labelLarge,
            )
        }
        Box(Modifier.weight(1f))
        DarkButton("Media", actions.openMedia)
        HelpButton(HelpTopic.USE, onOpen = actions.openHelp, onDark = true)
    }
}

@Composable
private fun DarkButton(label: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        contentPadding = COMPACT_BUTTON,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC102027)),
    ) {
        Text(
            label,
            color = Color.White,
            maxLines = 1,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

private val COMPACT_BUTTON = PaddingValues(horizontal = 12.dp, vertical = 6.dp)

/**
 * The two independent systems, plus the offline claim.
 *
 * While the app is arming, gesture control reads **Getting ready** rather than
 * Active: saying "Active" during the one window where nothing can fire is the
 * pill contradicting the HUD directly above it, and the user would believe the
 * pill.
 *
 * The recording pill appears only when a gesture can actually start a recording.
 * "Not recording" on a screen where nothing the user configured could make it
 * anything else is not a state — it is a permanent label describing a feature
 * they are not using.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun SystemStates(
    running: Boolean,
    armed: Boolean,
    studio: CreatorStudio.Snapshot,
    nowMs: Long,
) {
    // FlowRow, not Row: on a narrow screen a Row squeezed the offline pill down
    // to a two-pixel sliver rather than moving it, so the one indicator asserting
    // the whole privacy story quietly disappeared.
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        StatePill(
            text = when {
                !running -> "Stopped"
                !armed -> "Getting ready"
                else -> "Gesture control on"
            },
            dot = when {
                !running -> Color(0xFFB0BEC5)
                !armed -> Color(0xFFFFD54F)
                else -> Color(0xFF69F0AE)
            },
            background = when {
                !running -> Color(0xCC37474F)
                !armed -> Color(0xCC4E3B00)
                else -> Color(0xCC00695C)
            },
        )
        if (studio.sections.recording) {
            StatePill(
                text = studio.recordingLabel(nowMs),
                dot = when {
                    studio.recording -> Color(0xFFFF5252)
                    studio.stopped -> Color(0xFF9CCC65)
                    else -> Color(0xFF90A4AE)
                },
                background = if (studio.recording) Color(0xCC7F1D1D) else Color(0xCC263238),
            )
        }
        StatePill(
            text = "Offline",
            dot = Color(0xFF69F0AE),
            background = Color(0xCC1B3A2F),
        )
    }
}

@Composable
private fun StatePill(text: String, dot: Color, background: Color) {
    Row(
        Modifier
            .background(background, RoundedCornerShape(13.dp))
            .padding(horizontal = 9.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).background(dot, RoundedCornerShape(4.dp)))
        Text(
            text,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
