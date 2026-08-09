package dev.motionkey.ui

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
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * The facts about this installation that are worth having and are nobody's next
 * step.
 *
 * Everything on this screen used to be somewhere in the workflow: the training
 * server URL was a collapsible card on the build page, "Remove installed model"
 * was an entry in the same overflow menu as "Reset everything", and the class
 * table and model size were only visible inside the live diagnostics panel,
 * which meant reading them required *starting recognition*.
 *
 * They are not workflow. A creator who wants to teach a gesture should never
 * pass a server address on the way, and a judge who wants the model size should
 * not have to point a camera at themselves to see it.
 */
data class AdvancedInfo(
    val modelInstalled: Boolean,
    val modelKib: Long,
    val modelFormat: String,
    val freshness: String,
    /** One line per class the installed model knows: "Wave — in your model". */
    val classes: List<String>,
    val device: String,
    val androidVersion: String,
    val delegate: String?,
    val serverSession: String?,
)

/**
 * Advanced: training server, model details, developer information, and the one
 * destructive option that is not "reset everything".
 *
 * Collapsed out of the main navigation and visually secondary — plain rows, no
 * cards, no colour — because the point of the separation is that a normal
 * session never needs to come here.
 *
 * One scroll region.
 */
@Composable
fun AdvancedScreen(
    info: AdvancedInfo,
    serverUrl: String,
    onServerUrl: (String) -> Unit,
    onRemoveModel: () -> Unit,
    onClose: () -> Unit,
    onHelp: () -> Unit,
    modifier: Modifier = Modifier,
) {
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
            TextButton(onClick = onClose) { Text("Back") }
            Text(
                "Advanced",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            HelpButton(HelpTopic.ADVANCED, onOpen = onHelp)
        }

        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(22.dp),
        ) {
            Section("Training server") {
                OutlinedTextField(
                    value = serverUrl,
                    onValueChange = { onServerUrl(it.trim()) },
                    label = { Text("Server URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Fact("Used only while building. Recognition never touches the network.")
            }

            Section("Model") {
                if (!info.modelInstalled) {
                    Fact("No model installed.")
                } else {
                    Fact("${info.modelKib} KiB int8 · format ${info.modelFormat}")
                    Fact("Freshness: ${info.freshness}")
                    for (line in info.classes) Fact(line)
                }
                info.serverSession?.let { Fact("Training session: $it") }
            }

            Section("Diagnostics") {
                Fact("Confidence, latency and gate state update live.")
                Fact("Open them from inside gesture control.")
            }

            Section("Developer information") {
                Fact(info.device)
                Fact("Android ${info.androidVersion}")
                Fact("Hand Landmarker delegate: ${info.delegate ?: "not started"}")
            }

            OutlinedButton(
                onClick = onRemoveModel,
                enabled = info.modelInstalled,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Remove installed model", color = MaterialTheme.colorScheme.error)
            }

            Box(Modifier.size(16.dp))
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        content()
    }
}

@Composable
private fun Fact(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}
