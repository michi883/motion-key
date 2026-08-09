package dev.motionkey.capture

import java.io.File

/**
 * The recordings on disk, per class. One directory per class name, one CSV per
 * example — exactly what a build uploads.
 *
 * Pulled out of the Activity so "how many examples does this class have", "give
 * me a file to write the next one into" and "delete this one example" are one
 * testable thing rather than three inlined `listFiles()` calls. Only `java.io`,
 * no Android imports, so `DemoLibraryTest` covers it on the JVM.
 *
 * Clip names carry their creation time ([PREFIX]`<millis>.csv`), so sorting by
 * name is chronological: example 1 is the oldest, which is what the UI numbers.
 */
class DemoLibrary(private val root: File) {

    /** Recordings for [className], oldest first. */
    fun clips(className: String): List<File> =
        dir(className).listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(PREFIX) && it.name.endsWith(SUFFIX) }
            .sortedBy { it.name }

    fun count(className: String): Int = clips(className).size

    /**
     * A fresh file for the next recording. Not created here — the recorder
     * writes it — so a discarded clip leaves nothing behind.
     *
     * The name is unique even when two recordings land in the same millisecond,
     * which a fast retry can do.
     */
    fun newClip(className: String): File {
        val dir = dir(className)
        var stamp = System.currentTimeMillis()
        while (File(dir, "$PREFIX$stamp$SUFFIX").exists()) stamp++
        return File(dir, "$PREFIX$stamp$SUFFIX")
    }

    /** Deletes one recording. Returns true when a file went away. */
    fun delete(clip: File): Boolean = clip.exists() && clip.delete()

    /** Deletes the most recent recording for [className] — "replace this example". */
    fun deleteLast(className: String): Boolean =
        clips(className).lastOrNull()?.let { delete(it) } ?: false

    /** Forgets a class entirely, e.g. when the user deletes the gesture. */
    fun deleteAll(className: String): Boolean = dir(className).deleteRecursively()

    /** Every recording, across every class — the dataset half of "Reset everything". */
    fun deleteEverything(): Boolean = !root.exists() || root.deleteRecursively()

    /** How many recordings exist in total, for the reset confirmation. */
    fun totalClips(): Int =
        root.listFiles().orEmpty().filter { it.isDirectory }.sumOf { count(it.name) }

    /** Moves recordings when a gesture is renamed, so they stay with their class. */
    fun rename(from: String, to: String): Boolean {
        val source = dir(from)
        if (!source.exists()) return false
        dir(to).parentFile?.mkdirs()
        return source.renameTo(dir(to))
    }

    /**
     * Every class that has at least one recording, including ones with no slot —
     * used to spot leftovers from a gesture that was deleted.
     */
    fun classesWithClips(): List<String> =
        root.listFiles().orEmpty().filter { it.isDirectory }.map { it.name }
            .filter { count(it) > 0 }
            .sorted()

    private fun dir(className: String) = File(root, className)

    private companion object {
        const val PREFIX = "demo_"
        const val SUFFIX = ".csv"
    }
}
