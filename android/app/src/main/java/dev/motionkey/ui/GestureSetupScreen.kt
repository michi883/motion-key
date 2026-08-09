package dev.motionkey.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureSlot

/** Everything the setup surface can save about a gesture. All of it is local metadata. */
data class GestureEdit(
    val displayName: String,
    val action: CreatorAction,
    val haptics: Boolean,
    val sound: Boolean,
    val photoCountdown: Boolean,
)

/**
 * Setting up one gesture, on a surface of its own: a name, what it does, and
 * **Save gesture**.
 *
 * ## Why it is not in the list any more
 *
 * This used to be a card that unfolded inside the gesture list. Everything below
 * it jumped down the screen, the everyday card went out of view, and the most
 * interesting thing the app does — you invent a gesture nobody has ever defined
 * before — was presented as a settings row that happened to expand. Naming a
 * thing and choosing what it does is a task, and a task gets a surface.
 *
 * ## What came off it
 *
 * A supporting line under the name field ("Whatever you want to call it"), a
 * sentence of evidence under the action picker, and a green card explaining that
 * the edit applies immediately and does not invalidate the model. That last one
 * was load-bearing copy — users reasonably assume a rename needs a retrain,
 * because for one version it did — but it was three lines of reassurance on
 * every visit, forever. It is now the last point in [HelpTopic.GESTURE_SETUP],
 * where the people who want it can find it and everyone else is not charged for
 * it.
 *
 * What stayed on the surface: **Test action**, because trying the shortcut is
 * part of choosing it, and one tap here saves a two-minute training round trip
 * to discover you picked the wrong one.
 */
@Composable
fun GestureSetupScreen(
    editing: GestureSlot?,
    error: String?,
    onSave: (GestureEdit) -> Unit,
    onCancel: () -> Unit,
    onTest: (CreatorAction) -> Unit,
    onHelp: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var name by remember(editing) { mutableStateOf(editing?.displayName.orEmpty()) }
    var action by remember(editing) {
        mutableStateOf(editing?.action ?: CreatorAction.entries.first())
    }
    var haptics by remember(editing) { mutableStateOf(editing?.haptics ?: true) }
    var sound by remember(editing) { mutableStateOf(editing?.sound ?: true) }
    var countdown by remember(editing) { mutableStateOf(editing?.photoCountdown ?: true) }
    var feedbackOpen by remember(editing) { mutableStateOf(false) }

    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onCancel) { Text("Cancel") }
            Text(
                if (editing == null) "New gesture" else "Edit gesture",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            HelpButton(HelpTopic.GESTURE_SETUP, onOpen = onHelp)
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 18.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            // Opened to repair a mapping rather than to change one: say what
            // happened before the user starts wondering what they did wrong.
            if (editing?.needsAction == true) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Ink.ProblemTint)
                ) {
                    Text(
                        CreatorAction.unavailableNote(editing.storedActionId),
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Gesture name") },
                isError = error != null,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "What should it do?",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                for (candidate in CreatorAction.entries) {
                    ActionTile(
                        action = candidate,
                        selected = action == candidate,
                        onSelect = { action = candidate },
                    )
                }
            }

            // Only the photo waits. Delaying "start recording" would delay the
            // moment the take begins, and delaying a teleprompter line is
            // delaying a line — neither has a reason to give the user time to
            // get out of shot.
            if (action == CreatorAction.TAKE_PHOTO) {
                PhotoTimer(countdown = countdown, onChange = { countdown = it })
            }

            OutlinedButton(
                onClick = { onTest(action) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Test action") }

            FeedbackSection(
                open = feedbackOpen,
                onToggle = { feedbackOpen = !feedbackOpen },
                haptics = haptics,
                onHaptics = { haptics = it },
                sound = sound,
                onSound = { sound = it },
            )

            Box(Modifier.size(4.dp))
        }

        Box(Modifier.fillMaxWidth().padding(18.dp)) {
            PrimaryButton(
                label = "Save gesture",
                onClick = { onSave(GestureEdit(name, action, haptics, sound, countdown)) },
            )
        }
    }
}

/**
 * One action, as a tile you can hit from a metre away rather than a chip in a
 * row of chips.
 *
 * The icon is never alone — it sits beside the label — so it is a way of
 * recognizing a row already read, not a symbol to decode.
 */
@Composable
private fun ActionTile(
    action: CreatorAction,
    selected: Boolean,
    onSelect: () -> Unit,
) {
    OutlinedCard(
        onClick = onSelect,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                contentDescription =
                    "${action.label}${if (selected) ", selected" else ""}"
            },
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) Ink.Primary else MaterialTheme.colorScheme.outlineVariant,
        ),
        colors = CardDefaults.outlinedCardColors(
            containerColor = if (selected) {
                Ink.SuccessTint
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(action.icon, style = MaterialTheme.typography.headlineSmall)
            Text(
                action.label,
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            )
            // A tick as well as the border and the tint: selection must not be a
            // colour difference alone.
            if (selected) Text("✓", color = Ink.Success, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * When the photo is taken: three seconds from now, or the instant the gesture
 * lands.
 *
 * On by default, and the default is the interesting claim. The gesture *is* the
 * shutter button, so an immediate capture photographs the user with their arm
 * up and their eyes on the phone — a picture that proves the shortcut fired and
 * is worth nothing else. Immediate stays available because a gesture aimed at
 * something happening in front of the lens, rather than at the person
 * performing it, wants no delay at all.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun PhotoTimer(countdown: Boolean, onChange: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "When to take it",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // FilterChip draws a tick on the selected one, so the choice is never
            // carried by colour alone.
            FilterChip(
                selected = countdown,
                onClick = { onChange(true) },
                label = { Text("3-second countdown") },
                leadingIcon = { if (countdown) Text("✓") },
            )
            FilterChip(
                selected = !countdown,
                onClick = { onChange(false) },
                label = { Text("Immediate") },
                leadingIcon = { if (!countdown) Text("✓") },
            )
        }
    }
}

/** Vibration and tone, collapsed — nobody sets these while inventing a gesture. */
@Composable
private fun FeedbackSection(
    open: Boolean,
    onToggle: () -> Unit,
    haptics: Boolean,
    onHaptics: (Boolean) -> Unit,
    sound: Boolean,
    onSound: (Boolean) -> Unit,
) {
    Column {
        TextButton(onClick = onToggle) {
            Text(if (open) "Feedback ▾" else "Feedback ▸")
        }
        AnimatedVisibility(visible = open) {
            Column(
                Modifier.padding(start = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Toggle("Vibrate when it fires", haptics, onHaptics)
                Toggle("Play a tone when it fires", sound, onSound)
            }
        }
    }
}

@Composable
private fun Toggle(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
        Switch(checked = checked, onCheckedChange = onChange)
    }
}
