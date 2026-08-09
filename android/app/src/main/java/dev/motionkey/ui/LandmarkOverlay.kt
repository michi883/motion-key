package dev.motionkey.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import dev.motionkey.capture.FramingCheck
import dev.motionkey.inference.LandmarkFormat

/**
 * One camera frame's worth of hand landmarks, copied out of the analyzer's
 * reusable buffer so Compose can hold onto it.
 *
 * [aspect] is the frame's width/height; the x channels are in square space
 * (already multiplied by it), so drawing divides it back out. [trail] is the
 * wrist's recent path as x,y pairs, oldest first. [luma] is the frame's mean
 * brightness (0..1, or negative when unknown), which is what lets the framing
 * advice blame the room rather than the user.
 */
class HandSnapshot(
    val frame: FloatArray,
    val aspect: Float,
    val detectMillis: Double,
    val trail: FloatArray = FloatArray(0),
    val luma: Float = -1f,
) {
    val present: Boolean get() = LandmarkFormat.isPresent(frame)

    val fullyVisible: Boolean get() = LandmarkFormat.isFullyVisible(frame, aspect)

    /** How big the hand is in frame, as a fraction of frame height. */
    val handSpan: Float get() = FramingCheck.handSpan(frame)
}

/**
 * Draws the detected hand over the camera preview: the skeleton whenever a hand
 * is visible at all, plus the wrist's motion trail so the user can see that
 * their *movement* is being read, not just their hand detected.
 *
 * [highlight] tints and thickens the skeleton when the pipeline is actively
 * working on a gesture, which is what makes "tracking" legible from across a
 * room. Coordinates are already mirrored to match the front-camera preview, and
 * are fitted to the pane through [FrameFit] so this is correct whether the pane
 * is a thumbnail in Teach or the full screen in Use.
 */
@Composable
fun LandmarkOverlay(
    hand: HandSnapshot?,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    partial: Boolean = false,
) {
    val glow by animateFloatAsState(if (highlight) 1f else 0f, label = "handGlow")

    Canvas(modifier) {
        val snapshot = hand ?: return@Canvas
        if (!snapshot.present) return@Canvas
        val frame = snapshot.frame
        val fit = FrameFit.of(size.width, size.height, snapshot.aspect)

        fun point(x: Float, y: Float) = Offset(fit.x(x), fit.y(y))

        fun landmark(index: Int): Offset {
            val c = LandmarkFormat.channel(index, 0)
            return point(frame[c], frame[c + 1])
        }

        // Motion trail first, so the skeleton sits on top of it. Older points
        // fade out, which reads as direction without needing an arrowhead.
        val trail = snapshot.trail
        val points = trail.size / 2
        for (i in 1 until points) {
            val age = i.toFloat() / points
            drawLine(
                color = Color(0xFF00E5A0).copy(alpha = 0.10f + 0.55f * age),
                start = point(trail[(i - 1) * 2], trail[(i - 1) * 2 + 1]),
                end = point(trail[i * 2], trail[i * 2 + 1]),
                strokeWidth = (1.5f + 3.5f * age).dp.toPx(),
            )
        }

        val skeleton = when {
            partial -> Color(0xFFFFB300)
            highlight -> Color(0xFF7CFFCB)
            else -> Color(0xFF00E5A0)
        }
        for ((a, b) in LandmarkFormat.CONNECTIONS) {
            drawLine(
                color = skeleton,
                start = landmark(a),
                end = landmark(b),
                strokeWidth = (3f + 3f * glow).dp.toPx(),
            )
        }
        for (l in 0 until LandmarkFormat.NUM_LANDMARKS) {
            drawCircle(
                color = if (l == LandmarkFormat.WRIST) Color(0xFFFFC400) else Color.White,
                radius = (4f + 2f * glow).dp.toPx(),
                center = landmark(l),
            )
        }
    }
}
