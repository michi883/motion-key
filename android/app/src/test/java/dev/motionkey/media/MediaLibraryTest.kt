package dev.motionkey.media

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Captures are files, and the things the user can do with them are file
 * operations.
 *
 * The claim these tests defend is that a photo or video a gesture produced is a
 * real artefact that outlives the process — findable after a restart, openable,
 * shareable, deletable, and in a video's case still carrying the length the user
 * watched. A counter can be faked; a file on disk with a sidecar next to it
 * cannot.
 *
 * They also pin the part the interface leans on: nothing in this class can reach
 * the network, so looking at what you captured works with the server stopped and
 * the radios off.
 */
class MediaLibraryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun library() = MediaLibrary(File(temp.root, "media"))

    private fun write(file: File, bytes: String = "not really a jpeg") {
        file.parentFile?.mkdirs()
        file.writeText(bytes)
    }

    @Test
    fun `a captured photo can be found again`() {
        val library = library()
        val file = library.newPhotoFile(nowMs = 1_700_000_000_000L)
        write(file)

        val items = library.items()

        assertEquals(1, items.size)
        assertEquals(MediaKind.PHOTO, items.single().kind)
        assertEquals(1_700_000_000_000L, items.single().capturedAtMs)
        assertEquals("Photo", items.single().label)
        assertTrue(items.single().exists)
    }

    @Test
    fun `two captures in the same millisecond get different files`() {
        // A burst of gestures can do this, and one overwriting the other would
        // lose a photo the user watched being taken.
        val library = library()
        val first = library.newPhotoFile(nowMs = 5_000L)
        write(first)
        val second = library.newPhotoFile(nowMs = 5_000L)

        assertFalse(first.name == second.name)
    }

    @Test
    fun `videos carry their duration`() {
        val library = library()
        val file = library.newVideoFile(nowMs = 9_000L)
        write(file, "not really an mp4")
        library.writeSidecar(file, durationMs = 12_400L)

        val video = library.videos().single()

        assertEquals(12_400L, video.durationMs)
        assertEquals("Video · 0:12", video.label)
        assertEquals("Video", video.kindLabel)
    }

    @Test
    fun `a saved photo is still there after a restart of the app`() {
        // "Restart" for a file-backed library is a second instance over the same
        // directory: nothing in-memory carries over, exactly as after a process
        // death. A capture that only exists while the app is running is not a
        // result, it is a counter with a file next to it.
        val root = File(temp.root, "media")
        write(MediaLibrary(root).newPhotoFile(nowMs = 1_700_000_000_000L))

        val reopened = MediaLibrary(root).items().single()

        assertEquals(MediaKind.PHOTO, reopened.kind)
        assertEquals(1_700_000_000_000L, reopened.capturedAtMs)
        assertTrue(reopened.exists)
    }

    @Test
    fun `a saved video and its duration are still there after a restart`() {
        val root = File(temp.root, "media")
        val file = MediaLibrary(root).newVideoFile(nowMs = 1_000L)
        write(file, "mp4")
        MediaLibrary(root).writeSidecar(file, 30_000L)

        val reopened = MediaLibrary(root).videos().single()

        assertEquals(30_000L, reopened.durationMs)
        assertEquals("Video · 0:30", reopened.label)
    }

    @Test
    fun `a sidecar from an older build keeps its duration`() {
        // Earlier builds wrote highlight offsets into the same file. Dropping the
        // feature must not cost every existing recording its length, so unknown
        // keys are skipped rather than treated as a format the reader rejects.
        val library = library()
        val file = library.newVideoFile(nowMs = 1L)
        write(file, "mp4")
        File(file.parentFile, file.name + MediaLibrary.SIDECAR_SUFFIX).writeText(
            "${MediaLibrary.SIDECAR_FORMAT}\nduration=8000\nhighlight=2000\nhighlight=5000"
        )

        assertEquals(8_000L, library.videos().single().durationMs)
    }

    @Test
    fun `a video with no sidecar reads as unknown rather than guessed`() {
        val library = library()
        write(library.newVideoFile(nowMs = 1L), "mp4")

        assertEquals(0L, library.videos().single().durationMs)
    }

    @Test
    fun `an empty library is empty rather than broken`() {
        // Reachable before the first capture — Media is on the navigation bar,
        // so it is often the first thing a new user opens.
        val library = library()

        assertTrue(library.items().isEmpty())
        assertNull(library.latest())
        assertEquals(0, library.count(MediaKind.PHOTO))
        assertEquals(0, library.count(MediaKind.VIDEO))
        assertTrue(MediaLibrary.EMPTY_NOTE.isNotBlank())
    }

    @Test
    fun `deleting a capture removes its sidecar too`() {
        val library = library()
        val file = library.newVideoFile(nowMs = 1L)
        write(file, "mp4")
        library.writeSidecar(file, 1_000L)
        val sidecar = File(file.parentFile, file.name + MediaLibrary.SIDECAR_SUFFIX)
        assertTrue(sidecar.exists())

        assertTrue(library.delete(library.videos().single()))

        assertFalse(file.exists())
        assertFalse("an orphaned sidecar would outlive its video", sidecar.exists())
        assertTrue(library.items().isEmpty())
    }

    @Test
    fun `newest comes first`() {
        val library = library()
        write(library.newPhotoFile(nowMs = 100L))
        write(library.newVideoFile(nowMs = 300L), "mp4")
        write(library.newPhotoFile(nowMs = 200L))

        assertEquals(listOf(300L, 200L, 100L), library.items().map { it.capturedAtMs })
        assertEquals(300L, library.latest()?.capturedAtMs)
        assertEquals(200L, library.latest(MediaKind.PHOTO)?.capturedAtMs)
    }

    @Test
    fun `files that are not ours are ignored`() {
        // The directory is app-private, but a stray sidecar or a partial write
        // must not turn into a capture with a nonsense timestamp.
        val library = library()
        write(File(temp.root, "media/notes.txt"))
        write(File(temp.root, "media/photo_notanumber.jpg"))
        write(library.newPhotoFile(nowMs = 42L))

        assertEquals(listOf(42L), library.items().map { it.capturedAtMs })
    }

    @Test
    fun `counting is per kind`() {
        val library = library()
        write(library.newPhotoFile(nowMs = 1L))
        write(library.newPhotoFile(nowMs = 2L))
        write(library.newVideoFile(nowMs = 3L), "mp4")

        assertEquals(2, library.count(MediaKind.PHOTO))
        assertEquals(1, library.count(MediaKind.VIDEO))
    }

    @Test
    fun `deleting everything leaves nothing behind`() {
        val library = library()
        write(library.newPhotoFile(nowMs = 1L))
        write(library.newVideoFile(nowMs = 2L), "mp4")

        assertTrue(library.deleteEverything())

        assertTrue(library.items().isEmpty())
    }

    @Test
    fun `where captures live is stated, not implied`() {
        // The app writes nothing to the gallery, and a user who assumes otherwise
        // will go looking for a photo that is not there.
        assertTrue(MediaLibrary.SAVED_IN_APP.contains("MotionKey"))
        assertTrue(MediaLibrary.SAVED_IN_APP.contains("gallery"))
        assertTrue(MediaLibrary.STORAGE_NOTE.contains("inside MotionKey"))
        assertTrue(MediaLibrary.STORAGE_NOTE.contains("share"))
    }

    @Test
    fun `looking at captures needs no network`() {
        // The behavioural half is in RecognitionPipelineInstrumentedTest, on a
        // device in airplane mode. This is the structural half, and it is the one
        // that fails on the commit that would break it: nothing this class is
        // built from can make a request.
        val types = MediaLibrary::class.java.declaredFields.map { it.type.name } +
            MediaLibrary::class.java.constructors.flatMap { it.parameterTypes.toList() }
                .map { it.name }
        assertTrue(
            "MediaLibrary took on a network type: $types",
            types.none { it.contains("http", ignoreCase = true) || it.contains("URL") },
        )
    }

    @Test
    fun `relative times read the way someone scanning a grid reads them`() {
        // A grid of frames from a phone that has not moved is unnavigable
        // without this: "which of these is the one I just took" is the first
        // question anyone asks it.
        val now = 1_700_000_000_000L
        fun at(elapsed: Long) =
            MediaItem(File("x"), MediaKind.PHOTO, now - elapsed).relativeLabel(now)

        assertEquals("Just now", at(0L))
        assertEquals("Just now", at(30_000L))
        assertEquals("5 min ago", at(5 * 60_000L))
        assertEquals("2 h ago", at(2 * 3_600_000L))
        assertEquals("Yesterday", at(30 * 3_600_000L))
        assertEquals("3 days ago", at(3 * 24 * 3_600_000L))
        // A clock that has gone backwards is not worth a special message.
        assertEquals("Just now", at(-5_000L))
    }

    @Test
    fun `the clock reads like a camera`() {
        assertEquals("0:00", MediaItem.clock(0))
        assertEquals("1:05", MediaItem.clock(65_000))
    }
}
