package dev.motionkey.capture

import dev.motionkey.gestures.GestureRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The recordings on disk: what a build uploads, and what the counts are counting. */
class DemoLibraryTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun library() = DemoLibrary(temp.root)

    private fun write(library: DemoLibrary, className: String, count: Int): List<File> =
        (0 until count).map {
            library.newClip(className).also { file ->
                file.parentFile?.mkdirs()
                file.writeText("clip\n")
            }
        }

    @Test
    fun `an unknown class has no clips`() {
        assertEquals(0, library().count("never_recorded"))
        assertEquals(emptyList<File>(), library().clips("never_recorded"))
    }

    @Test
    fun `clips are listed oldest first`() {
        val library = library()
        val written = write(library, "quokka_flick", 3)
        assertEquals(written.map { it.name }, library.clips("quokka_flick").map { it.name })
        assertEquals(3, library.count("quokka_flick"))
    }

    @Test
    fun `a fresh clip name is unique even within one millisecond`() {
        val library = library()
        val names = (0 until 5).map {
            library.newClip("quokka_flick").also { file ->
                file.parentFile?.mkdirs()
                file.writeText("x")
            }.name
        }
        assertEquals(names.size, names.toSet().size)
    }

    @Test
    fun `newClip does not create the file, so a discarded clip leaves nothing`() {
        val library = library()
        val clip = library.newClip("quokka_flick")
        assertFalse(clip.exists())
        assertEquals(0, library.count("quokka_flick"))
    }

    @Test
    fun `only the recorder's own files count`() {
        val library = library()
        write(library, "quokka_flick", 1)
        File(temp.root, "quokka_flick").let { dir ->
            File(dir, "notes.txt").writeText("not a clip")
            File(dir, "demo_broken.json").writeText("not a clip either")
        }
        assertEquals(1, library.count("quokka_flick"))
    }

    @Test
    fun `deleting one clip leaves the rest`() {
        val library = library()
        val clips = write(library, "quokka_flick", 3)
        assertTrue(library.delete(clips[1]))
        assertEquals(2, library.count("quokka_flick"))
        assertFalse(library.delete(clips[1]))
    }

    @Test
    fun `deleteLast removes the most recent clip`() {
        val library = library()
        val clips = write(library, "quokka_flick", 3)
        assertTrue(library.deleteLast("quokka_flick"))
        assertEquals(clips.dropLast(1).map { it.name }, library.clips("quokka_flick").map { it.name })
        library.deleteAll("quokka_flick")
        assertFalse(library.deleteLast("quokka_flick"))
    }

    @Test
    fun `deleteAll forgets a class entirely`() {
        val library = library()
        write(library, "quokka_flick", 2)
        library.deleteAll("quokka_flick")
        assertEquals(0, library.count("quokka_flick"))
    }

    @Test
    fun `renaming a gesture keeps its recordings with it`() {
        val library = library()
        write(library, "old_name", 2)
        assertTrue(library.rename("old_name", "new_name"))
        assertEquals(0, library.count("old_name"))
        assertEquals(2, library.count("new_name"))
    }

    @Test
    fun `renaming a class with no recordings is a no-op`() {
        assertFalse(library().rename("nothing_here", "somewhere_else"))
    }

    @Test
    fun `classes with clips are reported, so leftovers are visible`() {
        val library = library()
        write(library, "quokka_flick", 1)
        write(library, "_background", 2)
        library.newClip("empty_class") // never written
        assertEquals(listOf("_background", "quokka_flick"), library.classesWithClips())
    }

    @Test
    fun `the total counts every class, which is what a reset has to report`() {
        val library = DemoLibrary(temp.newFolder("demos"))
        assertEquals(0, library.totalClips())

        write(library, "one", 3)
        write(library, "two", 2)
        write(library, GestureRegistry.BACKGROUND_NAME, 4)

        assertEquals(9, library.totalClips())
    }

    @Test
    fun `deleting everything leaves nothing behind for any class`() {
        val library = DemoLibrary(temp.newFolder("demos"))
        write(library, "one", 3)
        write(library, GestureRegistry.BACKGROUND_NAME, 2)

        assertTrue(library.deleteEverything())

        assertEquals(0, library.totalClips())
        assertEquals(emptyList<String>(), library.classesWithClips())
        // And the library is still usable afterwards: a reset is a fresh start,
        // not a broken one.
        write(library, "one", 1)
        assertEquals(1, library.count("one"))
    }

    @Test
    fun `deleting everything from an untouched library is not a failure`() {
        assertTrue(DemoLibrary(File(temp.newFolder(), "never-created")).deleteEverything())
    }
}
