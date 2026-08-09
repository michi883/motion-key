package dev.motionkey.media

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider

/**
 * Hands a capture to the system share sheet, and opens one in whatever the user
 * has for photos and videos.
 *
 * MotionKey writes captures to app-private storage and never to the gallery
 * ([MediaLibrary.SAVED_IN_APP]), which is the right default for an app that
 * watches you through the front camera — but it would make a captured photo a
 * dead end without this. Sharing is the user's way out, taken deliberately, one
 * file at a time.
 *
 * Nothing here throws: it is reached from a tap in Use mode, and a phone with no
 * app willing to open an mp4 is not a reason to crash out of a recording session.
 */
object MediaSharing {

    private const val TAG = "MediaSharing"

    /** MIME type for [item], which is all the share sheet needs to filter on. */
    fun mimeTypeOf(item: MediaItem): String =
        if (item.isVideo) "video/mp4" else "image/jpeg"

    /**
     * The share sheet for [item]. Returns false when the file has gone or no app
     * would take it — the caller says so rather than appearing to do nothing.
     */
    fun share(context: Context, item: MediaItem): Boolean = launch(context, item) { uri, mime ->
        Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }.let { Intent.createChooser(it, "Share this ${if (item.isVideo) "video" else "photo"}") }
    }

    /** Opens [item] in an external viewer or player. */
    fun open(context: Context, item: MediaItem): Boolean = launch(context, item) { uri, mime ->
        Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun launch(
        context: Context,
        item: MediaItem,
        build: (uri: android.net.Uri, mime: String) -> Intent,
    ): Boolean = try {
        if (!item.exists) {
            false
        } else {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.media",
                item.file,
            )
            context.startActivity(build(uri, mimeTypeOf(item)))
            true
        }
    } catch (e: Exception) {
        Log.w(TAG, "could not hand out ${item.file.name}: ${e.message}")
        false
    }
}
