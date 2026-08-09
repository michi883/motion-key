package dev.motionkey.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * The camera preview with the landmark overlay on top, and nothing else.
 *
 * It used to carry chips of its own — framing advice at the top, hand presence at
 * the bottom — which put a second running commentary on screen next to the
 * status panel's. "No hand in frame" over the preview and "Show a gesture"
 * underneath it are one message written twice, and the user has to read both to
 * find out they say the same thing. The overlay's job is to *show* the hand; the
 * words are the panel's job.
 *
 * The [PreviewView] is owned by the Activity ([dev.motionkey.capture.CameraSession])
 * and placed by exactly one call site, so navigating between screens never
 * re-parents it and never re-opens the camera.
 */
@Composable
fun CameraPane(
    previewView: PreviewView,
    hand: HandSnapshot?,
    modifier: Modifier = Modifier,
    highlight: Boolean = false,
    partial: Boolean = false,
) {
    Box(modifier.background(Color.Black)) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        LandmarkOverlay(hand, Modifier.fillMaxSize(), highlight = highlight, partial = partial)
    }
}

/** Placeholder with the same footprint as the pane, for the no-permission case. */
@Composable
fun CameraUnavailable(message: String, modifier: Modifier = Modifier) {
    Box(
        modifier.background(Color(0xFF101418)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            message,
            Modifier.fillMaxWidth().padding(24.dp),
            color = Color(0xFFE0E0E0),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
        )
    }
}
