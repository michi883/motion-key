package dev.motionkey.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.motionkey.capture.CaptureSession
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import dev.motionkey.training.ClassReadiness
import dev.motionkey.training.DatasetReadiness
import dev.motionkey.training.ModelAction
import dev.motionkey.training.ModelStatus
import dev.motionkey.training.ModelStatusReport

/** Which slot the editor is open for; a null [slot] means "creating a new one". */
data class GestureEditing(val slot: GestureSlot?)

/** Everything the gesture list can ask the Activity to do. */
class GestureListActions(
    val openEditor: (GestureSlot?) -> Unit,
    val deleteGesture: (GestureSlot) -> Unit,
    val reRecord: (GestureSlot) -> Unit,
    val recordEveryday: () -> Unit,
    val openBuild: () -> Unit,
    val openControl: () -> Unit,
    val resetEverything: () -> Unit,
    val openAdvanced: () -> Unit,
    val openHelp: (HelpTopic) -> Unit,
)

/**
 * Teach: your gestures, and the one thing to do next.
 *
 * ## What came off this screen
 *
 * It used to open with a model card carrying a headline and an explanation, then
 * a section heading counting the slots, then per gesture: a name, an action, an
 * example count, a progress bar, a sentence about where the installed model
 * stood on *that* gesture, a "Test action: Take a photo" button, and — when the
 * mapping was broken — two more sentences about what was and was not invalidated.
 * Then an "Add a gesture" button that expanded a form *inside the list*, and
 * finally an everyday-movements card with a heading, a rationale and a bulleted
 * list of examples.
 *
 * Every line of that was true and most of it was earned by some earlier bug. It
 * still added up to a screen you *read* rather than one you *use*. The rule now
 * is that a card answers three questions at a glance — what is it called, what
 * does it do, is it ready — and everything else is one tap away: rationale behind
 * the `?`, setup on its own surface, per-gesture model detail in Advanced.
 *
 * One scrolling container, no nested ones, as `ScreenStructureTest` requires.
 */
@Composable
fun GestureListScreen(
    slots: List<GestureSlot>,
    readiness: DatasetReadiness,
    model: ModelStatusReport,
    busy: Boolean,
    actions: GestureListActions,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = { TeachBar(actions) },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ModelCard(model, busy, actions)

            for (slot in slots) {
                GestureCard(
                    slot = slot,
                    readiness = readiness.classes.first { it.name == slot.name },
                    enabled = !busy,
                    onReRecord = { actions.reRecord(slot) },
                    onEdit = { actions.openEditor(slot) },
                    onDelete = { actions.deleteGesture(slot) },
                )
            }

            AddGestureTile(
                enabled = slots.size < GestureRegistry.MAX_SLOTS && !busy,
                full = slots.size >= GestureRegistry.MAX_SLOTS,
                onClick = { actions.openEditor(null) },
            )

            readiness.noCommand?.let { everyday ->
                EverydayCard(
                    readiness = everyday,
                    enabled = !busy,
                    onRecord = actions.recordEveryday,
                    onHelp = { actions.openHelp(HelpTopic.EVERYDAY) },
                )
            }

            Box(Modifier.height(8.dp))
        }
    }
}

/**
 * Title, help, and the overflow that holds everything that is not the workflow.
 *
 * Three entries, in the order they are wanted: help, the developer drawer, and
 * the one destructive thing. Media used to be in here and is now a tab — a
 * destination reached through an overflow menu is not a destination.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun TeachBar(actions: GestureListActions) {
    var menu by remember { mutableStateOf(false) }
    TopAppBar(
        title = { Text("Teach", fontWeight = FontWeight.Bold) },
        actions = {
            HelpButton(HelpTopic.TEACH, onOpen = { actions.openHelp(HelpTopic.TEACH) })
            Box {
                TextButton(
                    onClick = { menu = true },
                    modifier = Modifier.semantics { contentDescription = "More options" },
                ) { Text("More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text("Help") },
                        onClick = {
                            menu = false
                            actions.openHelp(HelpTopic.TEACH)
                        },
                    )
                    // The model card only offers a build when one is *needed*, so
                    // with an up-to-date model the build screen — and the size,
                    // accuracy and timing behind its View details — would
                    // otherwise be unreachable.
                    DropdownMenuItem(
                        text = { Text("Build model") },
                        onClick = {
                            menu = false
                            actions.openBuild()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Advanced") },
                        onClick = {
                            menu = false
                            actions.openAdvanced()
                        },
                    )
                    DropdownMenuItem(
                        text = {
                            Text("Reset everything", color = MaterialTheme.colorScheme.error)
                        },
                        onClick = {
                            menu = false
                            actions.resetEverything()
                        },
                    )
                }
            }
        },
    )
}

/**
 * The model, in one component: the state it is in and the single thing to do
 * about it.
 *
 * Never a training session id, a class table, or a sentence about server
 * synchronization. The states are the six in [ModelStatus] and each one has
 * exactly one button, which is what makes this readable at arm's length while
 * the phone is on a tripod.
 */
@Composable
private fun ModelCard(
    model: ModelStatusReport,
    busy: Boolean,
    actions: GestureListActions,
) {
    val tone = toneFor(model.status)
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = tone.tint),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (model.status == ModelStatus.BUILDING) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    model.headline,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    model.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            when (model.action) {
                // "Open gesture control", never "Use my gestures": the button
                // opens a page that shows what the gestures do and waits to be
                // told to start.
                ModelAction.USE -> Button(
                    onClick = actions.openControl,
                    colors = ButtonDefaults.buttonColors(containerColor = Ink.Primary),
                ) { Text(ModelAction.USE.label, maxLines = 1) }

                ModelAction.BUILD, ModelAction.REBUILD, ModelAction.RETRY -> Button(
                    onClick = actions.openBuild,
                    enabled = !busy,
                ) { Text(model.action.label, maxLines = 1) }

                ModelAction.RECORD, null -> Unit
            }
        }
    }
}

private fun toneFor(status: ModelStatus): StatusTone = when (status) {
    ModelStatus.READY -> StatusTone.READY
    ModelStatus.FAILED -> StatusTone.PROBLEM
    ModelStatus.NOT_TRAINED -> StatusTone.NEUTRAL
    else -> StatusTone.ATTENTION
}

/**
 * One user-created gesture: **name → action → progress**, and one button.
 *
 * The card leads with the mapping because a custom gesture *is* a physical
 * shortcut, and the two things a user checks on this screen are "which one is
 * this" and "does it still need work".
 *
 * The rest went behind the overflow or into help. In particular there is no
 * longer a per-card sentence about the installed model ("In your model",
 * "Examples changed") — with three cards on screen that was three variations on
 * a status the model card above already states once, and re-recording one
 * gesture made the other two look stale as well. There is also no "Test action"
 * button: trying a shortcut is part of choosing one, so it lives on the setup
 * surface where the choosing happens.
 */
@Composable
private fun GestureCard(
    slot: GestureSlot,
    readiness: ClassReadiness,
    enabled: Boolean,
    onReRecord: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    slot.displayName,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // Always the example readiness, even when the mapping is broken.
                // A "No action" chip beside a red "⚠️ No action" row below it was
                // the same three words twice, and it cost the card the one fact
                // the chip is for — whether this gesture still needs recording.
                StatusChip(
                    readiness.statusLabel,
                    if (readiness.ready) StatusTone.READY else StatusTone.ATTENTION,
                )
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(slot.actionIcon, style = MaterialTheme.typography.titleMedium)
                Text(
                    slot.actionShortLabel,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = if (slot.needsAction) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    readiness.exampleLine,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ExampleDots(readiness.demos, readiness.recommended, readiness.ready)
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (slot.needsAction) {
                    Button(enabled = enabled, onClick = onEdit) { Text("Choose action") }
                } else {
                    Button(enabled = enabled, onClick = onReRecord) {
                        Text(if (readiness.demos == 0) "Record examples" else "Re-record")
                    }
                }
                Box(Modifier.weight(1f))
                Box {
                    TextButton(
                        onClick = { menu = true },
                        enabled = enabled,
                        modifier = Modifier.semantics {
                            contentDescription = "More options for ${slot.displayName}"
                        },
                    ) { Text("•••") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text("Change name or action") },
                            onClick = {
                                menu = false
                                onEdit()
                            },
                        )
                        if (readiness.demos > 0) {
                            DropdownMenuItem(
                                text = { Text("Re-record") },
                                onClick = {
                                    menu = false
                                    onReRecord()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = {
                                Text(
                                    "Delete gesture",
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            onClick = {
                                menu = false
                                onDelete()
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * The way into gesture setup: a tile, not a button and not a form.
 *
 * "Add a gesture" used to expand an editor *inside the list*, which pushed the
 * everyday card off screen and made the most interesting thing the app does — you
 * invent a gesture — look like a settings row. Inventing something deserves its
 * own surface, and the entry point to it should look like an invitation.
 */
@Composable
private fun AddGestureTile(enabled: Boolean, full: Boolean, onClick: () -> Unit) {
    OutlinedCard(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(18.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "＋",
                style = MaterialTheme.typography.headlineMedium,
                color = if (enabled) Ink.Primary else MaterialTheme.colorScheme.outline,
            )
            Column(Modifier.weight(1f)) {
                Text(
                    if (full) "All ${GestureRegistry.MAX_SLOTS} gestures created" else
                        "Teach a new gesture",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.outline
                    },
                )
                if (!full) {
                    Text(
                        "Invent a movement and pick what it does",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Text("✋", style = MaterialTheme.typography.headlineSmall)
        }
    }
}

/**
 * The no-command class, sold by what it buys.
 *
 * The card has been through three shapes. "Everyday movements" named the data.
 * "Teach when to do nothing" named the task and needed a sentence of rationale
 * and three bulleted examples beside it. This one names the *benefit*, which is
 * the only thing that answers "why would I spend six recordings on this", and
 * carries a `?` for everyone the benefit does not immediately explain.
 */
@Composable
private fun EverydayCard(
    readiness: ClassReadiness,
    enabled: Boolean,
    onRecord: () -> Unit,
    onHelp: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    CaptureSession.EVERYDAY_TITLE,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                HelpButton(HelpTopic.EVERYDAY, onOpen = onHelp)
                Box(Modifier.weight(1f))
                StatusChip(
                    readiness.statusLabel,
                    if (readiness.ready) StatusTone.READY else StatusTone.ATTENTION,
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    readiness.exampleLine,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ExampleDots(readiness.demos, readiness.recommended, readiness.ready)
            }
            Button(enabled = enabled, onClick = onRecord) {
                Text(
                    if (readiness.demos == 0) "Record examples" else CaptureSession.EVERYDAY_ACTION
                )
            }
        }
    }
}
