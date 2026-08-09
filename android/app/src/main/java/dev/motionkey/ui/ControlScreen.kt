package dev.motionkey.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.motionkey.actions.CreatorAction
import dev.motionkey.actions.CreatorStudio
import dev.motionkey.gestures.GestureSlot
import dev.motionkey.media.MediaItem
import dev.motionkey.training.ControlReadiness
import dev.motionkey.training.ControlRemedy

/** What the Gesture control landing page can ask the Activity to do. */
class ControlActions(
    val start: () -> Unit,
    val openMedia: () -> Unit,
    val openGestures: () -> Unit,
    val openBuild: () -> Unit,
    val resetScript: () -> Unit,
    val openHelp: () -> Unit,
)

/**
 * The landing page for gesture control: what your gestures do, and one button.
 *
 * ## Why this page exists
 *
 * Opening "Use my gestures" used to *be* recognition. The camera is bound for the
 * whole life of the Activity, so the moment the screen appeared the sliding
 * window began filling from whatever the lens was pointed at, and a second and a
 * half later the classifier had a full window to judge. Anyone who opened the
 * screen while holding a gesture — exactly what you do when you are checking
 * whether the app knows a gesture you just performed — fired an action they never
 * asked for. With "Start or stop video recording" bound, navigating to a screen
 * started or ended a take.
 *
 * This page is the first half of the fix: recognition is something the user asks
 * for. `GestureArming` is the second: even after they ask, nothing fires until
 * the camera has watched them do nothing.
 *
 * ## What came off it
 *
 * A two-sentence paragraph under the title explaining what gesture control is,
 * a storage note under the media card, a "Ready · Your model is installed.
 * Everything runs on this phone." card *above* the button, and a line under the
 * button explaining the arming behaviour. Four blocks of prose around one
 * control, on the page a creator passes through every single time they use the
 * app. All four are in [HelpTopic.CONTROL] now.
 *
 * What stayed is the shortcut list, because from across the room there is no way
 * to check which invented gesture does what, and a gesture with a removed action
 * is worth finding out about *before* walking back to the tripod.
 *
 * One scrolling container and a pinned button, so the primary action is on
 * screen whatever the page is scrolled to.
 */
@Composable
fun ControlScreen(
    slots: List<GestureSlot>,
    readiness: ControlReadiness,
    latestMedia: MediaItem?,
    mediaCount: Int,
    nowMs: Long,
    studio: CreatorStudio.Snapshot,
    actions: ControlActions,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "Gesture control",
                Modifier.weight(1f),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            TextButton(onClick = actions.openMedia) { Text("Media") }
            HelpButton(HelpTopic.CONTROL, onOpen = actions.openHelp)
        }

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Shortcuts(slots, actions.openGestures)
            RecentMedia(latestMedia, mediaCount, nowMs, actions.openMedia)
            if (studio.sections.teleprompter) Teleprompter(studio, actions.resetScript)
            Box(Modifier.size(4.dp))
        }

        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            StartBlock(readiness, actions)
        }
    }
}

/**
 * Your shortcuts: name on the left, what it does on the right.
 *
 * The last thing anyone reads before they walk back to the tripod. A gesture
 * whose action was removed is called out here rather than left looking like the
 * others — discovering it does nothing while standing three metres away is the
 * worst possible place to find out.
 */
@Composable
private fun Shortcuts(slots: List<GestureSlot>, onEdit: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionTitle("Your shortcuts")
        if (slots.isEmpty()) {
            Text(
                "No gestures yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (slot in slots) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // One neutral glyph for every gesture: MotionKey has no built-in
                // gesture vocabulary, so it cannot draw the user's movement and
                // must not pretend to.
                Text("✋", style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f)) {
                    Text(
                        slot.displayName,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(slot.actionIcon, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            slot.actionShortLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (slot.needsAction) {
                                MaterialTheme.colorScheme.error
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (slot.needsAction) {
                    TextButton(onClick = onEdit) { Text(CreatorAction.CHOOSE_NEW) }
                }
            }
        }
    }
}

/**
 * The newest capture, and the way to the rest.
 *
 * Media is a tab as well; this is here because "did that photo actually happen"
 * is asked from this page more than anywhere else.
 */
@Composable
private fun RecentMedia(
    latest: MediaItem?,
    count: Int,
    nowMs: Long,
    onOpenMedia: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Recent media", Modifier.weight(1f))
            if (latest != null) TextButton(onClick = onOpenMedia) { Text("See all") }
        }
        if (latest == null) {
            Text(
                "Nothing captured yet.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            Row(
                Modifier.fillMaxWidth().clickable(onClick = onOpenMedia),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LatestMediaTile(item = latest, shutter = false, onOpen = onOpenMedia)
                Column(Modifier.weight(1f)) {
                    Text(
                        latest.label,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "${latest.relativeLabel(nowMs)} · $count " +
                            if (count == 1) "capture" else "captures",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/**
 * Where the script is, and the way to put it back.
 *
 * Rewinding is deliberately not something a gesture can do — a shortcut that
 * undoes what another shortcut just did is unprovable on camera — so it lives
 * here, where the user is already standing at the phone.
 */
@Composable
private fun Teleprompter(studio: CreatorStudio.Snapshot, onReset: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle("Teleprompter", Modifier.weight(1f))
            TextButton(onClick = onReset, enabled = studio.line > 0) { Text("Reset") }
        }
        Text(
            studio.scriptLine,
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            studio.teleprompterLabel,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * The one button — or, when it cannot be offered, the one thing that would make
 * it available.
 *
 * There is never a disabled Start with an explanation beside it: a camera screen
 * that cannot perform an action is a screen with nothing on it the user can act
 * on, so it is not offered at all. And there is no longer a "Ready" card above
 * the button when everything is fine — a green card saying the button will work,
 * directly above the button, is the interface explaining itself to itself.
 */
@Composable
private fun StartBlock(readiness: ControlReadiness, actions: ControlActions) {
    if (readiness.canStart) {
        if (readiness.remedy == ControlRemedy.REPAIR) {
            // Startable, but say what will not work before they walk away.
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Ink.AttentionTint),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        readiness.detail,
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    TextButton(onClick = actions.openGestures) {
                        Text(ControlRemedy.REPAIR.label)
                    }
                }
            }
        }
        PrimaryButton("Start gesture control", actions.start)
        return
    }

    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Ink.AttentionTint),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                readiness.headline,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(readiness.detail, style = MaterialTheme.typography.bodyMedium)
            readiness.remedy?.let { remedy ->
                Button(
                    onClick = when (remedy) {
                        ControlRemedy.BUILD, ControlRemedy.REBUILD, ControlRemedy.WAIT ->
                            actions.openBuild

                        ControlRemedy.REPAIR, ControlRemedy.CREATE -> actions.openGestures
                    },
                    enabled = remedy != ControlRemedy.WAIT,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(remedy.label) }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        modifier,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
