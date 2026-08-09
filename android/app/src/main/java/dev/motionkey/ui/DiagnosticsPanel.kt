package dev.motionkey.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.motionkey.inference.RecognitionState
import dev.motionkey.training.ModelFreshness

/** The numbers a developer or a judge wants, and a user never needs. */
data class Diagnostics(
    val delegate: String?,
    val detectMillis: Double,
    val luma: Float,
    val handSpan: Float,
    val modelKib: Long,
    val modelClasses: String,
    val freshness: ModelFreshness,
    val sequenceFrames: Int,
    val fps: Int,
    /** Class-table format the installed model was written with. */
    val modelFormat: String,
    /**
     * The server-side dataset the installed model came from, and how the last
     * build ended. Mechanics, not product: the build screen used to print the
     * session id, which told a user nothing they could act on and implied there
     * was some dataset synchronization for them to manage.
     */
    val buildSession: String?,
    val buildOutcome: String,
)

/**
 * Advanced diagnostics, collapsed by default.
 *
 * Confidence, top class, latency percentiles and raw gate state used to sit in the
 * middle of the recognition screen, which put the two least actionable numbers on
 * the app (a confidence and a p95) in the most prominent place and left the user
 * reading telemetry instead of their own gesture. They are all still here —
 * benchmarking and judging need them — one tap away.
 */
@Composable
fun DiagnosticsPanel(
    state: RecognitionState,
    diagnostics: () -> Diagnostics,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        TextButton(onClick = onToggle) {
            Text(
                if (expanded) "Hide diagnostics" else "Diagnostics",
                color = Color(0xFF90A4AE),
                style = MaterialTheme.typography.labelMedium,
            )
        }
        if (!expanded) return@Column
        val values = diagnostics()
        Column(
            Modifier
                .fillMaxWidth()
                .background(Color(0xFF0E1317), RoundedCornerShape(12.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Line("Top class", "${state.topGesture ?: "—"} at %.2f".format(state.confidence))
            Line("Gate state", state.status::class.java.simpleName)
            Line("Phase", state.phase.name)
            Line(
                "Windows",
                "recognized ${state.recognitions} · actions fired ${state.triggers}",
            )
            Line("Collect / confirm", "%.0f%% / %.0f%%".format(
                state.collectProgress * 100, state.confirmProgress * 100
            ))
            Line(
                "End-to-end latency",
                "p50 %.1f ms · p95 %.1f ms".format(state.pipelineP50Ms, state.pipelineP95Ms),
            )
            Line("MediaPipe", "%.0f ms · %s".format(
                values.detectMillis, values.delegate ?: "—"
            ))
            Line(
                "Sequence",
                "${values.sequenceFrames} frames at ${values.fps} fps",
            )
            Line(
                "Model",
                "${values.modelKib} KiB int8 · ${values.modelFormat} · ${values.freshness.name}",
            )
            Line("Classes", values.modelClasses)
            Line(
                "Frame",
                "luma %.2f · hand span %.2f".format(values.luma, values.handSpan),
            )
            Line("Server dataset", values.buildSession ?: "none this session")
            Line("Last build", values.buildOutcome)
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    Text(
        buildString {
            append(label)
            append(": ")
            append(value)
        },
        style = MaterialTheme.typography.bodySmall,
        color = Color(0xFFB0BEC5),
        fontWeight = FontWeight.Normal,
    )
}
