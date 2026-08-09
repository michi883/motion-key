package dev.motionkey.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The `3 · 2 · 1` before a photo, drawn over the live preview.
 *
 * ## Why there is no plate behind it
 *
 * The obvious version is a big numeral on a dark rounded card, and it is the
 * wrong one: the middle of the frame is where the user's face and hand are, and
 * the whole purpose of these three seconds is to let them get *into* that space
 * and see themselves do it. So the digit is the overlay — no background, no
 * scrim, no ring — with a soft drop shadow doing the work a plate would have
 * done. It stays legible over a bright wall and over a dark room, and it never
 * hides more than the strokes of one character.
 *
 * ## Why it cannot move the layout
 *
 * It lives in a **fixed-size box**, centred in the root `Box` of the recognition
 * screen as a sibling of the top and bottom bands. Nothing it does — the scale on
 * each new digit, the fade between them — changes its own footprint, so the HUD
 * and the creator surface do not shift while the user is watching the count.
 * That is the same rule the HUD keeps, and for the same reason: a screen that
 * jumps while it is being read is a screen nobody trusts.
 *
 * The count is also announced to screen readers as it changes ([LiveRegionMode]),
 * because "wait three seconds and look at the camera" is exactly the instruction
 * that cannot be delivered visually alone.
 */
@Composable
fun CountdownOverlay(secondsLeft: Int, modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    Box(
        modifier
            .size(DIGIT_BOX)
            .semantics {
                liveRegion = LiveRegionMode.Assertive
                contentDescription = "Photo in $secondsLeft"
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = secondsLeft,
            transitionSpec = {
                if (reduced) {
                    fadeIn(tween(0)) togetherWith fadeOut(tween(0))
                } else {
                    // In big and settling, out small and gone: the digit reads as
                    // a beat rather than a crossfade, and both halves stay inside
                    // the fixed box.
                    (scaleIn(tween(180), initialScale = 1.35f) + fadeIn(tween(140)))
                        .togetherWith(
                            scaleOut(tween(220), targetScale = 0.7f) + fadeOut(tween(220))
                        )
                }
            },
            label = "photoCountdown",
        ) { count ->
            Text(
                "$count",
                color = Color.White,
                style = TextStyle(
                    fontSize = 132.sp,
                    fontWeight = FontWeight.Bold,
                    // What the missing plate is made of.
                    shadow = Shadow(Color(0xCC000000), Offset(0f, 6f), blurRadius = 26f),
                ),
            )
        }
    }
}

/**
 * Big enough for a three-digit-tall numeral at its largest animated scale, and
 * fixed, so the box never resizes mid-count.
 */
private val DIGIT_BOX = 200.dp
