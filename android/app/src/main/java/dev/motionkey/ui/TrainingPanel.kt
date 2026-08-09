package dev.motionkey.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.motionkey.training.BuildStage
import dev.motionkey.training.BuildState
import dev.motionkey.training.ClassReadiness
import dev.motionkey.training.DatasetReadiness
import dev.motionkey.training.StageState

/**
 * The build, as three steps with a state each.
 *
 * This is the whole of the build screen's middle now, and it is deliberately
 * pictorial: a filled circle for done, a spinner for running, a hollow one for
 * waiting. The per-stage summaries the pipeline records ("21 clips uploaded")
 * moved behind **View details** — during a build nobody is reading them, and
 * after one the only question is whether it worked.
 */
@Composable
fun BuildTimeline(build: BuildState, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        for (stage in BuildStage.entries) StageRow(stage, build.stage(stage))
    }
}

@Composable
private fun StageRow(stage: BuildStage, state: StageState) {
    val label = when (state) {
        StageState.Pending -> stage.title
        is StageState.Running -> stage.runningTitle
        is StageState.Done -> stage.doneTitle
        is StageState.Failed -> "${stage.title} failed"
    }
    Row(
        Modifier
            .fillMaxWidth()
            .semantics { contentDescription = "$label, ${stateWord(state)}" },
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            when (state) {
                is StageState.Running ->
                    if (rememberReducedMotion()) {
                        Dot(Ink.Primary, "●")
                    } else {
                        CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                    }

                is StageState.Done -> Dot(Ink.Success, "✓")
                is StageState.Failed -> Dot(Ink.Problem, "✕")
                StageState.Pending -> Box(
                    Modifier.size(22.dp).background(Color(0x33546E7A), CircleShape)
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = when (state) {
                    is StageState.Running, is StageState.Failed -> FontWeight.Bold
                    else -> FontWeight.Normal
                },
                color = when (state) {
                    is StageState.Failed -> MaterialTheme.colorScheme.error
                    StageState.Pending -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
            // The one case where a stage still explains itself: it broke, and the
            // reason is the only thing that lets the user act on it.
            if (state is StageState.Failed) {
                Text(
                    state.reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

private fun stateWord(state: StageState): String = when (state) {
    StageState.Pending -> "waiting"
    is StageState.Running -> "in progress"
    is StageState.Done -> "done"
    is StageState.Failed -> "failed"
}

@Composable
private fun Dot(color: Color, glyph: String) {
    Box(
        Modifier.size(30.dp).background(color, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(glyph, color = Color.White, fontWeight = FontWeight.Bold)
    }
}

/**
 * A one-beat celebration when the build lands.
 *
 * Restrained on purpose: it breathes, it does not move the layout, and with
 * animations turned down it is simply the tick and the words.
 */
@Composable
fun BuildSuccess(modifier: Modifier = Modifier) {
    val reduced = rememberReducedMotion()
    val transition = rememberInfiniteTransition(label = "built")
    val glow by transition.animateFloat(
        initialValue = 0.7f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1400), RepeatMode.Reverse),
        label = "builtGlow",
    )
    Column(
        modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .alpha(if (reduced) 1f else glow)
                .size(56.dp)
                .background(Ink.Success, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("✓", color = Color.White, style = MaterialTheme.typography.headlineSmall)
        }
        Text(
            "Your gestures are ready",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * Per-class example counts, behind **View details**.
 *
 * They used to be the first thing on the build screen: a card headed "Ready to
 * train · 21 examples in total", then a row per class carrying a count, a
 * fraction, a progress bar, an example line and the action it fires, then a
 * "Still needed:" list, then an advisory paragraph naming the thin classes.
 * Six blocks of numbers to answer one question — can I press the button — which
 * the button being enabled already answers.
 */
@Composable
fun ReadinessDetails(readiness: DatasetReadiness, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (c in readiness.classes) ClassRow(c)
    }
}

@Composable
private fun ClassRow(c: ClassReadiness) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            c.displayName,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            maxLines = 1,
        )
        Text(
            c.exampleLine,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            color = if (c.ready) Ink.Success else Ink.Attention,
        )
    }
}
