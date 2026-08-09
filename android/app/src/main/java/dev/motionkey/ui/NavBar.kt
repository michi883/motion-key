package dev.motionkey.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector

/**
 * The persistent bar: Teach, Control, Media.
 *
 * The point of it is [NavSection.MEDIA] being on it at all. Captured files used
 * to be reachable only from an overflow menu on the gesture list and from a
 * thumbnail that appeared in the recognition screen *after* a capture, so a user
 * who wanted to see yesterday's photos had to either remember the menu or perform
 * a gesture to make the door appear. A capture action's result is half the
 * product; it does not live behind a gesture.
 *
 * Drawn on the three section heads and on the build page, and deliberately not
 * on the two camera pages ([Screen.showsNavBar]) — a nav bar over a live preview
 * covers the frame the user is gesturing into, and offers a one-tap exit from a
 * recording session that has state to lose.
 */
@Composable
fun MotionKeyNavBar(
    current: NavSection,
    onSelect: (NavSection) -> Unit,
    modifier: Modifier = Modifier,
) {
    NavigationBar(modifier) {
        for (section in NavSection.entries) {
            NavigationBarItem(
                selected = section == current,
                onClick = { onSelect(section) },
                icon = { Icon(iconFor(section), contentDescription = null) },
                label = {
                    Text(section.label, style = MaterialTheme.typography.labelMedium)
                },
                alwaysShowLabel = true,
            )
        }
    }
}

/**
 * Material's stock icons only. Anything hand-drawn here would be a third way of
 * saying what the label already says, and the labels are the part that has to be
 * unambiguous.
 */
private fun iconFor(section: NavSection): ImageVector = when (section) {
    NavSection.TEACH -> Icons.Filled.Edit
    NavSection.CONTROL -> Icons.Filled.PlayArrow
    NavSection.MEDIA -> Icons.AutoMirrored.Filled.List
}
