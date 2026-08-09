package dev.motionkey.media

import java.io.File

/**
 * The photos and videos gestures have captured, on disk, in app-private storage.
 *
 * **Everything MotionKey captures stays inside MotionKey.** Nothing is written to
 * the device gallery and no storage permission is requested — the app already
 * asks to watch the user through the front camera, and quietly filling their
 * camera roll on top of that is not a trade anyone agreed to. The interface says
 * so in as many words (`SAVED_IN_APP`), and *Share* hands the file to the system
 * sheet so exporting it to the gallery stays the user's decision.
 *
 * A video carries one thing the mp4 does not: how long the user watched it run.
 * It goes in a flat sidecar next to the file, so the duration on the tile is a
 * property of the filesystem rather than of a process that is still running.
 *
 * **Nothing here can reach the network.** No Android imports either, only
 * `java.io`, which is both why `MediaLibraryTest` covers the whole lifecycle on
 * the JVM and why looking at what you captured works in airplane mode.
 */
class MediaLibrary(private val root: File) {

    /** Everything captured, newest first. */
    fun items(): List<MediaItem> = root.listFiles().orEmpty()
        .filter { it.isFile }
        .mapNotNull { describe(it) }
        .sortedByDescending { it.capturedAtMs }

    fun photos(): List<MediaItem> = items().filter { it.kind == MediaKind.PHOTO }

    fun videos(): List<MediaItem> = items().filter { it.kind == MediaKind.VIDEO }

    fun count(kind: MediaKind): Int = items().count { it.kind == kind }

    /** The most recent capture of any kind, for the Use screen's thumbnail. */
    fun latest(): MediaItem? = items().firstOrNull()

    fun latest(kind: MediaKind): MediaItem? = items().firstOrNull { it.kind == kind }

    /** Looks one up again after it may have changed on disk. */
    fun refresh(item: MediaItem): MediaItem? =
        item.file.takeIf { it.exists() }?.let { describe(it) }

    /**
     * A fresh file for the next capture. Not created here — the camera writes it
     * — so an abandoned capture leaves nothing behind.
     *
     * The name carries the capture time and is unique even when two land in the
     * same millisecond, which a burst of gestures can do.
     */
    fun newPhotoFile(nowMs: Long = System.currentTimeMillis()): File =
        newFile(PHOTO_PREFIX, PHOTO_SUFFIX, nowMs)

    fun newVideoFile(nowMs: Long = System.currentTimeMillis()): File =
        newFile(VIDEO_PREFIX, VIDEO_SUFFIX, nowMs)

    private fun newFile(prefix: String, suffix: String, nowMs: Long): File {
        root.mkdirs()
        var stamp = nowMs
        while (File(root, "$prefix$stamp$suffix").exists()) stamp++
        return File(root, "$prefix$stamp$suffix")
    }

    /**
     * Records how long [video] ran.
     *
     * Called when a recording stops, so the length the user watched outlives the
     * process that timed it. Writing it beside the video rather than into it
     * means the duration is readable without an Android decoder.
     */
    fun writeSidecar(video: File, durationMs: Long) {
        root.mkdirs()
        sidecarOf(video).writeText(
            "$SIDECAR_FORMAT\nduration=${durationMs.coerceAtLeast(0L)}"
        )
    }

    /**
     * Deletes a capture and its sidecar. Returns true when the media file went
     * away — a missing sidecar is not a failure, only a video that had nothing
     * to say about itself.
     */
    fun delete(item: MediaItem): Boolean {
        sidecarOf(item.file).delete()
        return item.file.exists() && item.file.delete()
    }

    /** Every capture — the media half of "Reset everything". */
    fun deleteEverything(): Boolean = !root.exists() || root.deleteRecursively()

    fun totalBytes(): Long = items().sumOf { it.sizeBytes }

    /** Reads one file back into a [MediaItem], or null if it is not ours. */
    private fun describe(file: File): MediaItem? {
        val name = file.name
        val (kind, prefix, suffix) = when {
            name.startsWith(PHOTO_PREFIX) && name.endsWith(PHOTO_SUFFIX) ->
                Triple(MediaKind.PHOTO, PHOTO_PREFIX, PHOTO_SUFFIX)

            name.startsWith(VIDEO_PREFIX) && name.endsWith(VIDEO_SUFFIX) ->
                Triple(MediaKind.VIDEO, VIDEO_PREFIX, VIDEO_SUFFIX)

            else -> return null
        }
        val stamp = name.removePrefix(prefix).removeSuffix(suffix).toLongOrNull() ?: return null
        if (kind == MediaKind.PHOTO) {
            return MediaItem(file = file, kind = kind, capturedAtMs = stamp)
        }
        return MediaItem(
            file = file,
            kind = kind,
            capturedAtMs = stamp,
            durationMs = readSidecar(file),
        )
    }

    /**
     * Reads [writeSidecar] back. Anything unrecognizable — including no sidecar
     * at all — reads as a video of unknown length, which is the honest answer
     * rather than a guess.
     *
     * Unknown keys are skipped rather than rejected, which is what lets a video
     * recorded by an earlier build (whose sidecar also carried highlight offsets)
     * keep its duration instead of losing it to a format bump.
     */
    private fun readSidecar(video: File): Long {
        val text = runCatching { sidecarOf(video).readText() }.getOrNull() ?: return 0L
        val lines = text.trim().lines()
        if (lines.firstOrNull() != SIDECAR_FORMAT) return 0L
        for (line in lines.drop(1)) {
            if (line.substringBefore('=', "") == "duration") {
                return line.substringAfter('=', "").toLongOrNull() ?: 0L
            }
        }
        return 0L
    }

    private fun sidecarOf(media: File) = File(media.parentFile, media.name + SIDECAR_SUFFIX)

    companion object {
        private const val PHOTO_PREFIX = "photo_"
        private const val PHOTO_SUFFIX = ".jpg"
        private const val VIDEO_PREFIX = "video_"
        private const val VIDEO_SUFFIX = ".mp4"

        /** Appended to a media file's name to get its metadata sidecar. */
        const val SIDECAR_SUFFIX = ".meta"

        /** Bumped when the sidecar's shape changes. */
        const val SIDECAR_FORMAT = "media_v1"

        /**
         * Where captures live, stated plainly wherever media is shown.
         *
         * "Saved" with no object leaves the user guessing whether to look in
         * their gallery, and the answer is no.
         */
        const val SAVED_IN_APP = "Saved in MotionKey · not in your gallery"

        /** The same fact in a full sentence, for the grid's header. */
        const val STORAGE_NOTE =
            "Photos and videos are stored inside MotionKey until you share them or " +
                "open them in another app."

        /** What Share is for, said once next to it. */
        const val SHARE_NOTE = "Share to send it out of MotionKey."

        /** The grid with nothing in it — worded as a next step, not as an error. */
        const val EMPTY_NOTE =
            "Nothing captured yet. Map a gesture to “Take a photo” or “Start or stop " +
                "video recording”, then start gesture control."
    }
}
