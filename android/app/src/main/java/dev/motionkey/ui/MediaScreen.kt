package dev.motionkey.ui

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.widget.MediaController as SystemMediaController
import android.widget.VideoView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.motionkey.media.MediaItem

/** What the media screens can ask the Activity to do. */
class MediaActions(
    val back: () -> Unit,
    val open: (MediaItem) -> Unit,
    val close: () -> Unit,
    val delete: (MediaItem) -> Unit,
    val share: (MediaItem) -> Unit,
    val openExternally: (MediaItem) -> Unit,
    val openControl: () -> Unit,
    val openHelp: (HelpTopic) -> Unit,
)

/**
 * Everything gestures have captured: thumbnails, and what can be done with them.
 *
 * This screen is the other half of the two capture actions. A photo you cannot
 * look at and a video you cannot play are not results — they are counters that
 * happen to have a file behind them. The sequence a capture action promises only
 * completes here: gesture recognized → file written → thumbnail appears → **user
 * opens it**.
 *
 * ## What came off it
 *
 * Three lines of prose above the grid: how many captures there were and that
 * they were newest first (both visible), where the files are stored, and that
 * nothing is written to the gallery. The last two are the privacy claim the
 * whole app rests on and they still need saying — they say it in
 * [HelpTopic.MEDIA] now, rather than in eight-point grey above a photo grid
 * where nobody reads them anyway.
 *
 * One scroll region (the grid), as `ScreenStructureTest` requires.
 */
@Composable
fun MediaScreen(
    items: List<MediaItem>,
    viewing: MediaItem?,
    nowMs: Long,
    actions: MediaActions,
    modifier: Modifier = Modifier,
) {
    if (viewing != null) {
        MediaViewer(viewing, actions, modifier)
        return
    }
    Column(
        modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = actions.back) { Text("Back") }
            Text(
                "Media",
                Modifier.weight(1f),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )
            HelpButton(HelpTopic.MEDIA, onOpen = { actions.openHelp(HelpTopic.MEDIA) })
        }

        if (items.isEmpty()) {
            EmptyMedia(actions.openControl, Modifier.weight(1f))
            return@Column
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(3),
            modifier = Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(items, key = { it.file.path }) { item ->
                MediaTile(item, nowMs) { actions.open(item) }
            }
        }
    }
}

/**
 * An empty library, made legible.
 *
 * Reachable *before* the first capture — which is the whole reason Media is a tab
 * rather than a thumbnail that appears after one — so this state is the first
 * thing many users see here, and "an empty grid with a paragraph about storage
 * above it" is indistinguishable from a broken screen.
 */
@Composable
private fun EmptyMedia(onOpenControl: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(84.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(24.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text("📷", style = MaterialTheme.typography.displaySmall)
        }
        Text(
            "No media yet",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
        )
        Text(
            "Photos and videos your gestures capture appear here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Button(onClick = onOpenControl) { Text("Go to gesture control") }
    }
}

/**
 * One capture in the grid: its thumbnail, what kind it is, and when it happened.
 *
 * A grid of near-identical frames from a phone that has not moved is unnavigable
 * without the last part — "which of these is the one I just took" is the first
 * question anyone asks it.
 */
@Composable
private fun MediaTile(item: MediaItem, nowMs: Long, onOpen: () -> Unit) {
    Column(
        Modifier
            .clickable(onClick = onOpen)
            .semantics {
                contentDescription = "${item.label}, ${item.relativeLabel(nowMs)}"
            },
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF1B2429)),
            contentAlignment = Alignment.Center,
        ) {
            val thumb = rememberThumbnail(item)
            if (thumb != null) {
                Image(
                    bitmap = thumb,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            }
            // A video and a photo are the same rectangle otherwise, and "why
            // won't this one play" is a bad first question.
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(5.dp)
                    .background(Color(0xCC000000), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp)
            ) {
                Text(
                    if (item.isVideo) "▶ ${item.durationLabel}" else "📷",
                    color = Color.White,
                    style = MaterialTheme.typography.labelSmall,
                )
            }
        }
        Text(
            item.relativeLabel(nowMs),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/**
 * One capture, full screen, with the three things to do with it.
 *
 * Photos render inline. Videos get a real `VideoView` with transport controls,
 * because "open and play the saved video" is the whole claim being made — handing
 * the file straight to another app would prove the file exists but not that
 * MotionKey produced something usable.
 *
 * Nothing surrounds the media but its controls. The two notes that used to sit
 * above and below it (where the file lives, what Share does) are in
 * [HelpTopic.PHOTO] and [HelpTopic.VIDEO].
 */
@Composable
private fun MediaViewer(item: MediaItem, actions: MediaActions, modifier: Modifier = Modifier) {
    var confirmDelete by remember { mutableStateOf(false) }
    val topic = if (item.isVideo) HelpTopic.VIDEO else HelpTopic.PHOTO
    Column(
        modifier
            .fillMaxSize()
            .background(Color(0xFF07090B))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = actions.close) { Text("Back", color = Color(0xFF80D8FF)) }
            Text(
                item.label,
                Modifier.weight(1f),
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            HelpButton(topic, onOpen = { actions.openHelp(topic) }, onDark = true)
        }

        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.Black),
            contentAlignment = Alignment.Center,
        ) {
            if (item.isVideo) {
                AndroidView(
                    factory = { context ->
                        VideoView(context).apply {
                            setVideoPath(item.file.absolutePath)
                            setMediaController(
                                SystemMediaController(context).also { it.setAnchorView(this) }
                            )
                            setOnPreparedListener { it.isLooping = false }
                            start()
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                val bitmap = rememberThumbnail(item, full = true)
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = "Captured photo",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text(
                        "This file could not be opened.",
                        color = Color(0xFFEF9A9A),
                        textAlign = TextAlign.Center,
                    )
                }
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { actions.share(item) },
                colors = ButtonDefaults.buttonColors(containerColor = Ink.Primary),
            ) { Text("Share", color = Color.White, maxLines = 1) }
            Button(
                onClick = { actions.openExternally(item) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F)),
            ) { Text("Open in…", color = Color.White, maxLines = 1) }
            Box(Modifier.weight(1f))
            Button(
                onClick = { confirmDelete = true },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF7F1D1D)),
            ) { Text("Delete", color = Color.White, maxLines = 1) }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this ${if (item.isVideo) "video" else "photo"}?") },
            text = { Text("This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    actions.delete(item)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Keep") }
            },
        )
    }
}

/**
 * Decodes a capture for display, once per file.
 *
 * Photos come from `BitmapFactory`; a video's poster frame comes from
 * `MediaMetadataRetriever`. Videos used to show a plain black tile, which meant
 * a grid of recordings was three identical rectangles distinguishable only by
 * their durations.
 *
 * `remember` keyed on the path: this runs inside a grid, and decoding per
 * recomposition would make scrolling the one place in the app that stutters. Both
 * decoders are wrapped — a half-written file during finalization is a normal
 * state to catch the grid in, and it must show an empty tile rather than crash
 * the screen.
 */
@Composable
private fun rememberThumbnail(item: MediaItem, full: Boolean = false): ImageBitmap? =
    remember(item.file.path, full) {
        runCatching {
            if (item.isVideo) {
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(item.file.absolutePath)
                    // First frame rather than the middle: a recording that starts
                    // with a lens cap is worth seeing, and OPTION_CLOSEST_SYNC at
                    // 0 is the one seek that is always cheap.
                    retriever.getFrameAtTime(0L)?.asImageBitmap()
                }
            } else {
                val options = BitmapFactory.Options().apply {
                    // A 3-column grid never needs full resolution; a viewer does.
                    inSampleSize = if (full) 1 else 4
                }
                BitmapFactory.decodeFile(item.file.absolutePath, options)?.asImageBitmap()
            }
        }.getOrNull()
    }

/**
 * The one-tile summary the Use and Control screens show: the newest capture,
 * tappable.
 *
 * Small enough to sit in the creator surface without covering the frame, and the
 * entry point to everything above.
 */
@Composable
fun LatestMediaTile(
    item: MediaItem?,
    shutter: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .size(38.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color(0xFF1B2429))
            .border(
                width = if (shutter) 2.dp else 1.dp,
                color = if (shutter) Color.White else Color(0xFF37474F),
                shape = RoundedCornerShape(7.dp),
            )
            .clickable(enabled = item != null, onClick = onOpen)
            .semantics { contentDescription = "Latest capture" },
        contentAlignment = Alignment.Center,
    ) {
        val thumb = item?.let { rememberThumbnail(it) }
        if (thumb != null) {
            Image(
                bitmap = thumb,
                contentDescription = null,
                modifier = Modifier.fillMaxWidth().height(38.dp),
                contentScale = ContentScale.Crop,
            )
        }
        if (shutter) {
            // The flash: a white wash over the tile that fades with the shutter.
            Box(Modifier.size(38.dp).background(Color.White.copy(alpha = 0.75f)))
        } else if (item == null) {
            Text("▢", color = Color(0xFF546E7A), style = MaterialTheme.typography.titleMedium)
        } else if (item.isVideo) {
            Text("▶", color = Color.White, style = MaterialTheme.typography.titleMedium)
        }
    }
}
