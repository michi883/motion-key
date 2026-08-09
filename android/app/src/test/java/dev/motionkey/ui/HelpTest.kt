package dev.motionkey.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Help is the pressure valve this redesign depends on.
 *
 * Every explanation taken off a screen had to land somewhere, and the promise is
 * that it lands *here* — one tap away, specific to the screen the user was
 * looking at. If a topic can drift into a wall of prose, the wall has simply
 * moved; if a screen can end up without a topic, the explanation is gone rather
 * than relocated. So both are pinned.
 */
class HelpTest {

    @Test
    fun `every screen has help, and it is about that screen`() {
        // The `?` is on all six pages. A page whose help came from another page's
        // topic would be worse than no help at all.
        val topics = Screen.entries.map { HelpTopic.forScreen(it) }
        assertEquals(Screen.entries.size, topics.size)
        assertEquals(
            "each screen must map to its own topic",
            topics.size,
            topics.distinct().size,
        )
        for (screen in Screen.entries) assertNotNull(HelpTopic.forScreen(screen))
    }

    @Test
    fun `help is points, never paragraphs`() {
        // The shape is the rule: a heading you can scan and one sentence. An
        // explanation that will not fit that is usually a sign the screen is
        // doing something that needs simplifying rather than describing.
        for (topic in HelpTopic.entries) {
            assertTrue("${topic.name} has no title", topic.title.isNotBlank())
            assertTrue("${topic.name} has no points", topic.points.isNotEmpty())
            assertTrue(
                "${topic.name} has ${topic.points.size} points — that is a document",
                topic.points.size <= 5,
            )
            for (point in topic.points) {
                assertTrue("${topic.name}: blank heading", point.heading.isNotBlank())
                assertTrue(
                    "${topic.name}: heading “${point.heading}” is not scannable",
                    point.heading.length <= 28,
                )
                assertTrue(
                    "${topic.name}: “${point.body}” is longer than a sentence",
                    point.body.length <= 80,
                )
                assertTrue(
                    "${topic.name}: “${point.body}” is not one sentence",
                    point.body.count { it == '.' } <= 1,
                )
            }
        }
    }

    @Test
    fun `a heading never simply repeats its own sentence`() {
        for (topic in HelpTopic.entries) {
            for (point in topic.points) {
                assertFalse(
                    "${topic.name}: “${point.heading}” is restated in its body",
                    point.body.equals(point.heading, ignoreCase = true),
                )
            }
        }
    }

    @Test
    fun `help never uses the vocabulary the interface hides`() {
        // The internal words the app deliberately keeps off screen. Help is still
        // the interface — moving a term here rather than deleting it would be the
        // same leak with an extra tap in front of it.
        val internal = listOf(
            "_background", "background class", "classifier", "inference window",
            "debounce", "cooldown", "dataset", "metadata", "server session",
        )
        for (topic in HelpTopic.entries) {
            val copy = (topic.title + " " + topic.points.joinToString(" ") {
                it.heading + " " + it.body
            }).lowercase()
            for (term in internal) {
                assertFalse("${topic.name} uses “$term”", copy.contains(term))
            }
        }
    }

    @Test
    fun `the accidental-trigger explanation lives here, with its examples`() {
        // The one card whose whole content moved: a benefit-shaped title stayed
        // on screen, and the rationale plus the four things to picture came here.
        val topic = HelpTopic.EVERYDAY
        val copy = topic.points.joinToString(" ") { it.heading + " " + it.body }
        assertTrue(copy.contains("when not to react"))
        for (example in dev.motionkey.capture.CaptureSession.EVERYDAY_EXAMPLES) {
            assertTrue("help does not mention “$example”", copy.contains(example, true))
        }
    }

    @Test
    fun `the three things a user is most likely to get wrong are all covered`() {
        fun copyOf(topic: HelpTopic) =
            topic.points.joinToString(" ") { it.heading + " " + it.body }.lowercase()

        // Recording: whole hand, natural movement, vary it — the three the clip
        // checker rejects clips for.
        val record = copyOf(HelpTopic.RECORD)
        assertTrue(record.contains("whole hand"))
        assertTrue(record.contains("natural"))
        assertTrue(record.contains("differences") || record.contains("vary"))

        // Control: start deliberately, lower your hand, return to neutral — the
        // three things the arming sequence asks for without explaining itself.
        val control = copyOf(HelpTopic.CONTROL)
        assertTrue(control.contains("tap start"))
        assertTrue(control.contains("empty frame") || control.contains("lower your hand"))
        assertTrue(control.contains("neutral"))

        // Media: where captures live, how to get them out, that they work offline.
        val media = copyOf(HelpTopic.MEDIA)
        assertTrue(media.contains("gallery"))
        assertTrue(media.contains("share"))
        assertTrue(media.contains("no network") || media.contains("offline"))
    }
}
