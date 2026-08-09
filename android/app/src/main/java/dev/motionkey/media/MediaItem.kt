package dev.motionkey.media

import java.io.File

/** Photo or video. The two things a gesture can leave behind on disk. */
enum class MediaKind { PHOTO, VIDEO }

/**
 * One captured file, plus what MotionKey knows about it that the file itself
 * does not say.
 *
 * A video's duration lives in a sidecar written beside it
 * ([MediaLibrary.SIDECAR_SUFFIX]) rather than being re-derived: reading a
 * duration back out of an mp4 needs `MediaMetadataRetriever`, which is an Android
 * API, and the duration the user watched is the studio's own timer anyway.
 * Keeping it in a flat text file next to the video is what lets
 * `MediaLibraryTest` assert the whole lifecycle on the JVM.
 *
 * Pure `java.io` — no Android imports.
 */
data class MediaItem(
    val file: File,
    val kind: MediaKind,
    /** Wall clock at capture, parsed from the file name. */
    val capturedAtMs: Long,
    /** Length of a video in ms; 0 for a photo. */
    val durationMs: Long = 0L,
) {
    val isVideo: Boolean get() = kind == MediaKind.VIDEO

    val exists: Boolean get() = file.exists()

    val sizeBytes: Long get() = file.length()

    /** m:ss, the format a creator reads on a camera. */
    val durationLabel: String get() = clock(durationMs)

    /** "Photo" / "Video · 0:12" — the caption under a thumbnail. */
    val label: String get() = if (isVideo) "Video · $durationLabel" else "Photo"

    /** "Photo" / "Video" — the kind on its own, for a grid tile's caption. */
    val kindLabel: String get() = if (isVideo) "Video" else "Photo"

    /**
     * How long ago this was captured, in the words someone scanning a grid reads.
     *
     * A grid of identical-looking thumbnails is unnavigable without it — "which
     * of these is the one I just took" is the first question anyone asks — and an
     * absolute timestamp answers a question nobody was asking. Pure arithmetic so
     * the wording is pinned by a unit test rather than by whatever a device's
     * locale does with a date.
     */
    fun relativeLabel(nowMs: Long): String {
        val elapsed = nowMs - capturedAtMs
        return when {
            elapsed < 0L -> "Just now"
            elapsed < MINUTE -> "Just now"
            elapsed < HOUR -> "${elapsed / MINUTE} min ago"
            elapsed < DAY -> "${elapsed / HOUR} h ago"
            elapsed < 2 * DAY -> "Yesterday"
            else -> "${elapsed / DAY} days ago"
        }
    }

    companion object {
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        private const val DAY = 24 * HOUR

        fun clock(millis: Long): String {
            val total = (millis / 1000).coerceAtLeast(0)
            return "${total / 60}:${(total % 60).toString().padStart(2, '0')}"
        }
    }
}
