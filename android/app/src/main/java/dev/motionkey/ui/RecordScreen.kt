package dev.motionkey.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motionkey.capture.CaptureSession
import dev.motionkey.capture.ClipVerdict
import dev.motionkey.capture.FramingAdvice

/** What the recording screen can ask the Activity to do. */
class RecordActions(
    val again: () -> Unit,
    val replaceLast: () -> Unit,
    val deleteLast: () -> Unit,
    val restart: () -> Unit,
    val pause: () -> Unit,
    val resume: () -> Unit,
    val finish: () -> Unit,
    val cancel: () -> Unit,
    val help: () -> Unit,
)

/**
 * A recording session, full-screen on the camera: **one gesture, one example,
 * one state**.
 *
 * The session drives itself — get ready → record → verdict → next — and the
 * screen's whole job is to say where in that loop it is, large enough to read
 * from a tripod's distance.
 *
 * ## What came off it
 *
 * Under the state block sat a line reading "2 more for better reliability", and
 * under *that*, when the class was below its minimum, a second line reading
 * "Stopping now leaves “X” below the minimum, so building stays disabled". Both
 * describe the same axis as the "Example 3 of 8" counter above them, and neither
 * is something a person counting themselves in can act on. There is now one
 * short chip: **3 more needed** or **Ready to finish**.
 *
 * A rejected clip used to be headed with its specific cause ("Retry: hand partly
 * outside the frame") and explained with a percentage ("Your whole hand was in
 * shot for only 43% of the clip…"). Now every rejection reads **Try again** with
 * one instruction under it, because the difference between rejections is the fix
 * and not the fact.
 *
 * The controls narrowed to what is wanted mid-session: **Pause**, and **Finish**
 * once stopping would not leave the class short. Replace, delete and start-over
 * moved under `•••` — they are corrections, and a correction that sits beside the
 * main control is one mis-tap from being the main control.
 *
 * The layout is deliberately top-and-bottom: what to do is pinned above the
 * frame, the controls below it, and the middle left clear because that is where
 * the user's hand has to be. No scroll regions at all — a control that can be
 * scrolled away is a control the user cannot reach from across the room.
 */
@Composable
fun RecordScreen(
    session: CaptureSession,
    /** Deferred: reading it here keeps frame-rate updates inside this screen. */
    advice: () -> FramingAdvice,
    actions: RecordActions,
    modifier: Modifier = Modifier,
) {
    val step = session.step
    Box(modifier.fillMaxSize()) {
        TopBand(session, actions, Modifier.align(Alignment.TopCenter))

        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(stepColor(step), RoundedCornerShape(22.dp))
                .padding(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            when (step) {
                is CaptureSession.Step.GetReady -> GetReadyStep(session, step)
                is CaptureSession.Step.Recording -> RecordingStep(session, step)
                is CaptureSession.Step.Review -> ReviewStep(step.verdict)
                CaptureSession.Step.Paused -> Headline("Paused", null)
                CaptureSession.Step.Finished -> Headline(
                    if (session.meetsMinimum) "Done" else "Stopped early",
                    session.summaryLine,
                )
            }

            // Framing advice is only actionable before and during a clip, and only
            // worth a line when something needs fixing. Just the short form: the
            // "detail" sentence was a second instruction competing with the state.
            val framing = advice()
            if (!framing.ready &&
                (step is CaptureSession.Step.GetReady || step is CaptureSession.Step.Recording)
            ) {
                Text(
                    framing.message,
                    color = Color(0xFFFFE082),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                )
            }

            RecordControls(session, actions)
        }
    }
}

/**
 * Which gesture, which example, and the two ways out.
 *
 * The example number lives up here beside the name rather than down in the
 * status panel, so the panel is free to say exactly one thing at a time.
 */
@Composable
private fun TopBand(
    session: CaptureSession,
    actions: RecordActions,
    modifier: Modifier = Modifier,
) {
    var menu by remember { mutableStateOf(false) }
    Column(
        modifier.fillMaxWidth().padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Button(
                onClick = actions.cancel,
                contentPadding = COMPACT,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC102027)),
            ) { Text("Cancel", color = Color.White, maxLines = 1) }
            Box(Modifier.weight(1f))
            HelpButton(HelpTopic.RECORD, onOpen = actions.help, onDark = true)
            Box {
                Button(
                    onClick = { menu = true },
                    contentPadding = COMPACT,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xCC102027)),
                    modifier = Modifier.semantics { contentDescription = "More options" },
                ) { Text("•••", color = Color.White, maxLines = 1) }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Replace last example") },
                        enabled = session.recorded > 0,
                        onClick = {
                            menu = false
                            actions.replaceLast()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Delete last example") },
                        enabled = session.recorded > 0,
                        onClick = {
                            menu = false
                            actions.deleteLast()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Start over") },
                        enabled = session.recorded > 0,
                        onClick = {
                            menu = false
                            actions.restart()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Recording help") },
                        onClick = {
                            menu = false
                            actions.help()
                        },
                    )
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xB3000000), RoundedCornerShape(16.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                session.displayName,
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (session.step is CaptureSession.Step.Finished) {
                    session.remainingLine
                } else {
                    session.progressLine
                },
                color = Color.White.copy(alpha = 0.82f),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun GetReadyStep(session: CaptureSession, step: CaptureSession.Step.GetReady) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (step.secondsLeft > 0) "${step.secondsLeft}" else "Go",
            color = Color.White,
            fontSize = 52.sp,
            fontWeight = FontWeight.Bold,
        )
        Column {
            Text(
                "Get ready",
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            Text(
                session.prompt,
                color = Color.White.copy(alpha = 0.92f),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}

@Composable
private fun RecordingStep(session: CaptureSession, step: CaptureSession.Step.Recording) {
    Headline("Recording", session.prompt)
    // The bar is the clock. Animating it is decoration on a value that already
    // moves every frame, so a phone with animations turned off simply gets the
    // raw value.
    val reduced = rememberReducedMotion()
    val animated by animateFloatAsState(step.progress, label = "clipProgress")
    LinearProgressIndicator(
        progress = { if (reduced) step.progress else animated },
        modifier = Modifier.fillMaxWidth().height(12.dp),
        color = Color.White,
        trackColor = Color.White.copy(alpha = 0.3f),
    )
}

/**
 * The verdict: a tick and one word, or **Try again** and one instruction.
 *
 * An accepted clip needs no explanation and no button — the session advances
 * itself. A rejected one stops and waits, because a rejection needs reading.
 */
@Composable
private fun ReviewStep(verdict: ClipVerdict) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            if (verdict.accepted) "✓" else "↺",
            color = Color.White,
            fontSize = 36.sp,
            fontWeight = FontWeight.Bold,
        )
        Column {
            Text(
                verdict.headline,
                color = Color.White,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            if (verdict.detail.isNotEmpty()) {
                Text(
                    verdict.detail,
                    color = Color.White.copy(alpha = 0.92f),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
    }
}

@Composable
private fun Headline(headline: String, detail: String?) {
    Text(
        headline,
        color = Color.White,
        style = MaterialTheme.typography.headlineSmall,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
    )
    if (!detail.isNullOrBlank()) {
        Text(
            detail,
            color = Color.White.copy(alpha = 0.9f),
            style = MaterialTheme.typography.bodyLarge,
            textAlign = TextAlign.Center,
        )
    }
}

/**
 * One or two controls, never more.
 *
 * **Finish only appears once it would not leave the class short** — that is what
 * replaced the warning sentence about building staying disabled. Below the
 * minimum the way out is Cancel, at the top, where leaving belongs.
 */
@Composable
private fun RecordControls(session: CaptureSession, actions: RecordActions) {
    val step = session.step
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            step is CaptureSession.Step.Review && !step.verdict.accepted ->
                Button(onClick = actions.again) { Text("Retry") }

            step is CaptureSession.Step.Paused ->
                Button(onClick = actions.resume) { Text("Resume") }

            step is CaptureSession.Step.Finished -> {
                Button(onClick = actions.again) { Text("Record another") }
                Button(onClick = actions.cancel) { Text("Done") }
            }

            step is CaptureSession.Step.Review -> OnDark("Pause", actions.pause)

            else -> OnDark("Pause", actions.pause)
        }

        if (step !is CaptureSession.Step.Finished && session.finishable) {
            Button(
                onClick = actions.finish,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00695C)),
            ) { Text("Finish", color = Color.White) }
        }
    }

    if (step !is CaptureSession.Step.Finished) {
        StatusChip(
            session.remainingLine,
            if (session.finishable) StatusTone.READY else StatusTone.ATTENTION,
        )
    }
}

/** A text button that stays legible on the session's coloured panel. */
@Composable
private fun OnDark(label: String, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
    }
}

private val COMPACT = PaddingValues(horizontal = 12.dp, vertical = 6.dp)

private fun stepColor(step: CaptureSession.Step): Color = when (step) {
    is CaptureSession.Step.Recording -> Color(0xF28E1F1F)
    is CaptureSession.Step.Review ->
        if (step.verdict.accepted) Color(0xF214532D) else Color(0xF27A4A00)

    is CaptureSession.Step.GetReady -> Color(0xF2123A5E)
    CaptureSession.Step.Paused -> Color(0xF237474F)
    CaptureSession.Step.Finished -> Color(0xF2263238)
}
