package dev.motionkey.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.motionkey.inference.RecognitionState
import dev.motionkey.inference.RecognitionStatus
import dev.motionkey.inference.RecognitionTone

/**
 * The recognition state, as a small translucent HUD over the live preview.
 *
 * This replaces a full-width opaque card that was a fifth of the screen tall.
 * That card was readable, but it was also a wall: it covered the part of the
 * frame a creator gestures into, so the user could read what the phone thought
 * while being unable to see the hand it was thinking about.
 *
 * The rules it keeps from that card, because they were the right ones:
 *  - **fixed size** ([HUD_HEIGHT]), so nothing grows on "recognized" and shrinks
 *    on "ready" — the screen must not jump while it is being read;
 *  - **one primary state** ([RecognitionStatus.primary]), with the user's own
 *    name for the gesture folded into it rather than competing on another row;
 *  - confidence never appears — it is diagnostics, not feedback.
 *
 * And the ones it adds:
 *  - a dark translucent background, so the skeleton and the frame stay visible
 *    *through* it;
 *  - it gets out of the way ([HudPlacement]) when the hand moves into the band
 *    it occupies.
 *
 * The success pulse animates colour and the icon's scale. Nothing animates a
 * size or a position.
 */
@Composable
fun RecognitionHud(state: RecognitionState, modifier: Modifier = Modifier) {
    val palette = paletteFor(state.status.tone)
    val background by animateColorAsState(palette.background, tween(220), label = "hudColor")
    val status = state.status

    Row(
        modifier
            .fillMaxWidth()
            .height(HUD_HEIGHT)
            .background(background, RoundedCornerShape(18.dp))
            .border(1.dp, palette.foreground.copy(alpha = 0.22f), RoundedCornerShape(18.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(ICON_SIZE), contentAlignment = Alignment.Center) {
            StatusIcon(state, palette)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                status.primary,
                color = palette.foreground,
                fontSize = 21.sp,
                lineHeight = 25.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                status.secondary,
                color = palette.foreground.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodySmall,
                // One line, always: the HUD has a fixed height, so a sentence
                // that wrapped would be clipped rather than shown.
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * One icon slot, fixed size: a ring while confirming, a tick that pulses when an
 * action fires, a pulsing hand while waiting.
 */
@Composable
private fun StatusIcon(state: RecognitionState, palette: Palette) {
    when (val status = state.status) {
        is RecognitionStatus.Fired -> {
            // The pulse is decoration on a state the words already carry, so a
            // phone with animations turned off simply gets a steady tick.
            val reduced = rememberReducedMotion()
            val transition = rememberInfiniteTransition(label = "fired")
            val pulse by transition.animateFloat(
                initialValue = 0.55f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(420), RepeatMode.Reverse),
                label = "firedPulse",
            )
            Text(
                "✓",
                fontSize = 34.sp,
                color = palette.foreground,
                textAlign = TextAlign.Center,
                modifier = Modifier.alpha(if (reduced) 1f else pulse),
            )
        }

        is RecognitionStatus.Confirming -> {
            val progress by animateFloatAsState(status.progress, label = "confirmRing")
            CircularProgressIndicator(
                progress = { progress },
                modifier = Modifier.size(ICON_SIZE),
                color = palette.foreground,
                trackColor = palette.foreground.copy(alpha = 0.25f),
                strokeWidth = 5.dp,
            )
        }

        is RecognitionStatus.Tracking -> CircularProgressIndicator(
            progress = { status.progress },
            modifier = Modifier.size(ICON_SIZE),
            color = palette.foreground,
            trackColor = palette.foreground.copy(alpha = 0.25f),
            strokeWidth = 5.dp,
        )

        is RecognitionStatus.Cooldown -> CircularProgressIndicator(
            modifier = Modifier.size(ICON_SIZE),
            color = palette.foreground,
            strokeWidth = 4.dp,
        )

        is RecognitionStatus.Ready, is RecognitionStatus.Watching -> {
            // A slow pulse says "running, waiting for you" — a static HUD looks
            // like a frozen app from three metres away. Unless the user has
            // asked for stillness, in which case the pill above already says it.
            val reduced = rememberReducedMotion()
            val transition = rememberInfiniteTransition(label = "waiting")
            val alpha by transition.animateFloat(
                initialValue = 0.35f,
                targetValue = 1f,
                animationSpec = infiniteRepeatable(tween(1100), RepeatMode.Reverse),
                label = "waitingPulse",
            )
            Text(
                "✋",
                fontSize = 28.sp,
                color = palette.foreground,
                modifier = Modifier.alpha(if (reduced) 1f else alpha),
            )
        }

        is RecognitionStatus.MoveIntoFrame -> Text("⤢", fontSize = 28.sp, color = palette.foreground)

        is RecognitionStatus.Holding -> Text("↓", fontSize = 30.sp, color = palette.foreground)

        is RecognitionStatus.NotRecognized ->
            Text("↺", fontSize = 28.sp, color = palette.foreground)

        else -> if (state.status.isProblem) {
            Text("!", fontSize = 30.sp, color = palette.foreground, fontWeight = FontWeight.Bold)
        }
    }
}

private data class Palette(val background: Color, val foreground: Color)

/**
 * Translucent throughout: the alpha is what keeps the hand and the frame visible
 * behind the HUD, and the success state is the only one that gets close to
 * opaque, for the one beat it is on screen.
 */
private fun paletteFor(tone: RecognitionTone): Palette = when (tone) {
    RecognitionTone.PROBLEM -> Palette(Color(0xE0B3261E), Color.White)
    RecognitionTone.SUCCESS -> Palette(Color(0xEA00701F), Color.White)
    RecognitionTone.CONFIRMING -> Palette(Color(0xD40B4F9E), Color.White)
    RecognitionTone.TRACKING -> Palette(Color(0xC400363D), Color(0xFFB8F5E6))
    RecognitionTone.OFF -> Palette(Color(0xC4263238), Color(0xFFECEFF1))
    RecognitionTone.NEUTRAL -> Palette(Color(0xB3000000), Color(0xFFE8F5F1))
}

/**
 * The HUD's geometry, as plain numbers, so `RecognitionHudLayoutTest` can check
 * it stays small enough to be worth the change — and fixed.
 */
object RecognitionHudLayout {
    const val HEIGHT = 76f
    const val ICON = 40f
    const val PADDING = 10f

    /** Room the two lines get inside the fixed height. */
    val textHeight: Float get() = HEIGHT - 2 * PADDING
}

private val HUD_HEIGHT = RecognitionHudLayout.HEIGHT.dp
private val ICON_SIZE = RecognitionHudLayout.ICON.dp
