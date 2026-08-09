package dev.motionkey.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.motionkey.actions.CreatorSections
import dev.motionkey.actions.CreatorStudio

/**
 * What the actions actually did, rendered as a creator would read it off a
 * camera — and **only the parts the user's gestures can reach**.
 *
 * This is the visible half of [CreatorStudio], and the reason the demo proves
 * anything. Without it, an action is a vibration plus a line of text — and the
 * text is written by the same code that would write it if nothing had happened.
 *
 * ## It follows the configuration
 *
 * Every row here used to be drawn always. Someone whose three gestures all took
 * photos still got a recording timer, a take number, a highlight tally and a
 * teleprompter, none of which anything they had configured could move — four rows
 * of interface asserting state that could not change, next to the one row that
 * could. Worse, a take duration left over from a recording gesture they had since
 * re-pointed sat there looking exactly as current as the photo count.
 *
 * So [CreatorSections] decides what is drawn, [CreatorStudio.retain] clears what
 * is not, and the two are driven from the same set of bound actions.
 *
 * ## And it is this session only
 *
 * The counts here start at zero every time gesture control starts. A photo count
 * inherited from an hour ago looks exactly like one produced by the gesture just
 * performed, which makes the surface useless as evidence of anything. Everything
 * ever captured is in Media, one tap away on the top bar.
 *
 * Every label is a word, not camera shorthand: `Recording` / `Video saved` /
 * `Ready`, `Photos: 2`. The wording lives on [CreatorStudio.Snapshot] so
 * `CreatorStudioTest` pins it.
 */
@Composable
fun CreatorSurface(
    studio: CreatorStudio.Snapshot,
    nowMs: Long,
    onOpenMedia: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sections = studio.sections
    // Nothing configured that this surface could show — so it is not drawn at
    // all, rather than drawn empty. An empty panel is still a panel over the
    // frame the user is gesturing into.
    if (sections.isEmpty) return

    Column(
        modifier
            .fillMaxWidth()
            .background(Color(0xD90D1114), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (sections.recording) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RecordingState(studio, nowMs)
                Box(Modifier.weight(1f))
                studio.latestVideo?.let {
                    Text(
                        "Videos: ${studio.videoCount}",
                        color = Color(0xFF9CCC65),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        if (sections.photos || studio.latestMedia != null) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LatestMediaTile(
                    item = studio.latestMedia,
                    shutter = studio.shutterActive(nowMs),
                    onOpen = onOpenMedia,
                )
                Column(Modifier.weight(1f)) {
                    if (sections.photos) {
                        Text(
                            studio.photoLabel,
                            color = if (studio.photoCount > 0) {
                                Color(0xFF80D8FF)
                            } else {
                                Color(0xFF78909C)
                            },
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    // The tile is the entry to the viewer, and a tap target with
                    // no label is a tap target nobody finds. Two words is enough
                    // — the tile is showing the capture it would open.
                    studio.latestMedia?.let {
                        Text(
                            "Tap to open",
                            color = Color(0xFF78909C),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.clickable(onClick = onOpenMedia),
                        )
                    }
                }
            }
        }

        if (sections.teleprompter) Teleprompter(studio, nowMs)
    }
}

/**
 * Three lines of script: where you were, where you are, where you are going.
 *
 * One line swapping for another is not obviously *movement* on a recording —
 * from across a room it reads as the text changing, which is what a bug looks
 * like too. Three lines with the current one bright between two dim ones makes
 * advancing visibly travel down the script, the current line slides up into
 * place when it changes so the motion is legible on camera, and a brief
 * **Next line** flag says the app did it on purpose. The progress bar answers
 * "how much of this is left", which is the other thing a presenter wants.
 *
 * Exactly one line moves per recognized gesture: the gate latches after firing
 * and does not release until a window comes back that is not that gesture, so a
 * held hand cannot walk the script.
 */
@Composable
private fun Teleprompter(studio: CreatorStudio.Snapshot, nowMs: Long) {
    val reducedForScript = rememberReducedMotion()
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                studio.teleprompterLabel,
                color = Color(0xFF90A4AE),
                style = MaterialTheme.typography.labelSmall,
            )
            if (studio.advanceActive(nowMs)) {
                Text(
                    "Next line",
                    color = Color(0xFF0B1416),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .background(Color(0xFF69F0AE), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp),
                )
            }
        }
        // The line just delivered, dimmest.
        Text(
            studio.previousScriptLine,
            color = Color(0xFF455A64),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        // Keyed on the line number, so advancing animates and a redraw at camera
        // frame rate does not. A fixed height, so the surface never resizes
        // mid-slide.
        AnimatedContent(
            targetState = studio.line,
            transitionSpec = {
                // The slide is what makes advancing read as *travel* down the
                // script on a recording. With animations turned down the line
                // simply changes, which the "Next line" flag still announces.
                if (reducedForScript) {
                    fadeIn(tween(0)).togetherWith(fadeOut(tween(0)))
                } else {
                    (slideInVertically(tween(260)) { it } + fadeIn(tween(260)))
                        .togetherWith(slideOutVertically(tween(260)) + fadeOut(tween(180)))
                }
            },
            label = "teleprompterLine",
        ) { line ->
            Text(
                studio.script.getOrElse(line) { "" },
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            studio.nextScriptLine,
            color = Color(0xFF607D8B),
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        LinearProgressIndicator(
            progress = { studio.scriptProgress },
            modifier = Modifier.fillMaxWidth().height(3.dp),
            color = Color(0xFF69F0AE),
            trackColor = Color(0xFF263238),
        )
    }
}

@Composable
private fun RecordingState(studio: CreatorStudio.Snapshot, nowMs: Long) {
    // The blinking dot is the one animation on this surface that carries
    // meaning — "rolling right now" — so with animations turned down it goes
    // solid rather than away, and the label beside it says the same thing.
    val reduced = rememberReducedMotion()
    val transition = rememberInfiniteTransition(label = "recording")
    val blink by transition.animateFloat(
        initialValue = 0.2f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "recordingBlink",
    )
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .size(13.dp)
                .background(
                    if (studio.recording) {
                        Color(0xFFFF1744).copy(alpha = if (reduced) 1f else blink)
                    } else {
                        Color(0xFF455A64)
                    },
                    RoundedCornerShape(7.dp),
                )
        )
        Text(
            studio.recordingLabel(nowMs),
            color = when {
                studio.recording -> Color(0xFFFF5252)
                studio.stopped -> Color(0xFF9CCC65)
                else -> Color(0xFF90A4AE)
            },
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
        )
    }
}
