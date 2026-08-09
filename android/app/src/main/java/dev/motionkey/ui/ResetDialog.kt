package dev.motionkey.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontWeight
import dev.motionkey.training.ResetPlan

/**
 * The confirmation for anything destructive: what it is called, what goes, and
 * the two buttons.
 *
 * It used to enumerate all six kinds a reset can touch — including the ones with
 * nothing to remove, greyed out, each with its own detail line — so the list was
 * the same shape every time and nothing could go silently. The intent was right
 * and the result was a modal with a dozen lines of body copy standing between a
 * user and a decision they had already made. A dialog nobody finishes reading is
 * not more honest than one they do.
 *
 * So [ResetPlan.body] now carries the whole answer in a sentence, and the only
 * thing that keeps a clause of its own is the captured photos and videos — the
 * one thing a reset destroys that has value outside MotionKey. The structured
 * [ResetPlan.items] stay behind it: they are what [ResetPlan.empty] is computed
 * from, so a reset with nothing to remove still cannot be confirmed.
 */
@Composable
fun ResetDialog(
    plan: ResetPlan,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(plan.title, fontWeight = FontWeight.Bold) },
        text = { Text(plan.body, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm, enabled = !plan.empty) {
                Text(plan.confirmLabel, color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
