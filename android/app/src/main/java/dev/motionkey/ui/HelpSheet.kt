package dev.motionkey.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The `?` that every main screen carries in its top-right corner.
 *
 * A round 44dp target — big enough to hit from a tripod-side lean, small enough
 * that it never competes with the screen's own primary action. The glyph is a
 * question mark, but the accessibility label is the word "Help" plus what the
 * help is about, because "question mark button" is not a thing a screen reader
 * user can act on.
 *
 * [onDark] is for the two camera pages, where the control sits on a live preview
 * and needs its own contrast rather than the theme's.
 */
@Composable
fun HelpButton(
    topic: HelpTopic,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    onDark: Boolean = false,
) {
    val background = if (onDark) Color(0xCC102027) else MaterialTheme.colorScheme.surfaceVariant
    val foreground = if (onDark) Color.White else MaterialTheme.colorScheme.onSurfaceVariant
    // A plain clickable Box rather than a TextButton: Material gives buttons a
    // 58dp minimum width, which turned the circle into a lozenge and pushed it
    // off the right edge of the two camera pages' top bars.
    Box(
        modifier
            .size(HELP_TARGET)
            .clip(CircleShape)
            .background(background)
            .clickable(role = Role.Button, onClick = onOpen)
            .semantics { contentDescription = "Help: ${topic.title}" },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "?",
            color = foreground,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
    }
}

/**
 * The help itself: a title and a handful of one-line points.
 *
 * A bottom sheet rather than a page, because help is a glance and a dismissal.
 * It is also why nothing in here is actionable — the moment help grows a button,
 * it becomes a place the workflow can route *through*, and then the screens start
 * relying on it being read.
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun HelpSheet(topic: HelpTopic, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 22.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                topic.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
            )
            for (point in topic.points) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .padding(top = 7.dp)
                            .size(7.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            point.heading,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            point.body,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text("Close")
            }
        }
    }
}

/** Comfortably past the 48dp minimum once the sheet's own padding is counted. */
private val HELP_TARGET = 44.dp
