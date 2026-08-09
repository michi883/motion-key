package dev.motionkey.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.motionkey.training.BuildPrompt
import dev.motionkey.training.BuildStage
import dev.motionkey.training.BuildState
import dev.motionkey.training.DatasetReadiness
import dev.motionkey.training.ModelStatusReport
import dev.motionkey.training.StageState

/** What the build screen can ask the Activity to do. */
class BuildActions(
    val build: () -> Unit,
    val useGestures: () -> Unit,
    val back: () -> Unit,
    val openAdvanced: () -> Unit,
    val openHelp: () -> Unit,
)

/**
 * Build: three steps, one picture, one button.
 *
 * ## What came off it
 *
 * The screen used to open with the model headline and its detail sentence, then
 * a readiness card listing every class with a count, a fraction, a progress bar,
 * an example line and its action, then the build button, then a "Build progress"
 * card repeating the three stages with a live message each, then a collapsible
 * training-server section with a URL field and a paragraph about `adb reverse`.
 * All of it on one scrolling page during a process that takes a few seconds and
 * asks nothing of the user.
 *
 * Now the three stages *are* the screen — filled circle, spinner, hollow circle —
 * and everything else is behind **View details** or in Advanced. The button is
 * pinned below the fold line rather than sitting in the scroll, so the one thing
 * to do is on screen whatever the page is showing.
 *
 * When the model on the phone matches the examples on the phone, the primary
 * action is **Open gesture control**, which goes to the Control landing page —
 * not into recognition. A button that begins classifying the moment a build
 * finishes is the same surprise this redesign removed everywhere else.
 *
 * That choice is [BuildPrompt]'s, and it asks about the *installed model*. It
 * used to ask [BuildState.complete] — "did a build finish during this run of the
 * app" — which stays true until the process dies, so after one successful build
 * nothing on this screen could start another one. See [BuildPrompt].
 *
 * One scroll region, as `ScreenStructureTest` requires.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun BuildScreen(
    readiness: DatasetReadiness,
    build: BuildState,
    model: ModelStatusReport,
    actions: BuildActions,
    modifier: Modifier = Modifier,
) {
    var details by remember { mutableStateOf(false) }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TopAppBar(
                title = { Text("Build model", fontWeight = FontWeight.Bold) },
                navigationIcon = { TextButton(onClick = actions.back) { Text("Back") } },
                actions = { HelpButton(HelpTopic.BUILD, onOpen = actions.openHelp) },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp),
        ) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                Box(Modifier.size(8.dp))

                if (build.complete) {
                    BuildSuccess()
                } else {
                    Text(
                        model.headline,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                }

                BuildTimeline(build)

                DetailsSection(
                    open = details,
                    onToggle = { details = !details },
                    readiness = readiness,
                    build = build,
                    onAdvanced = actions.openAdvanced,
                )

                Box(Modifier.size(8.dp))
            }

            // What the button does is a question about the *installed model*,
            // never about whether a build happened earlier in this run of the
            // app — see [BuildPrompt].
            val prompt = BuildPrompt.of(build, model)
            Column(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                PrimaryButton(
                    label = prompt.label,
                    onClick = if (prompt.builds) actions.build else actions.useGestures,
                    enabled = when (prompt) {
                        BuildPrompt.WAITING -> false
                        BuildPrompt.USE -> true
                        else -> readiness.ready
                    },
                )
                // "You do not need to" is a good default and a bad dead end: with
                // a current model the next step really is using it, but building
                // again has to stay one tap away — for a changed server address,
                // for a training-time measurement, or simply because the user
                // wants to.
                if (prompt == BuildPrompt.USE) {
                    TextButton(onClick = actions.build, enabled = readiness.ready) {
                        Text("Build again")
                    }
                }
                // The one blocking condition, stated only while it blocks.
                if (prompt.builds && !readiness.ready) {
                    Text(
                        readiness.problems.first(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Accuracy, size, timings and per-class counts — everything a judge wants and a
 * creator does not.
 *
 * Collapsed by default and never opened on the user's behalf: the numbers are
 * real and worth having, and putting them in the default view is what made a
 * five-second process feel like an operations console.
 */
@Composable
private fun DetailsSection(
    open: Boolean,
    onToggle: () -> Unit,
    readiness: DatasetReadiness,
    build: BuildState,
    onAdvanced: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        TextButton(onClick = onToggle) {
            Text(if (open) "Hide details" else "View details")
        }
        AnimatedVisibility(visible = open) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                ReadinessDetails(readiness)
                HorizontalDivider()
                for (stage in BuildStage.entries) {
                    val state = build.stage(stage)
                    val line = when (state) {
                        is StageState.Done -> state.summary
                        is StageState.Running -> state.message
                        is StageState.Failed -> state.reason
                        StageState.Pending -> null
                    }
                    line?.let {
                        Text(
                            "${stage.title}: $it",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                TextButton(onClick = onAdvanced) { Text("Advanced") }
            }
        }
    }
}
