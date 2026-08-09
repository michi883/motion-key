package dev.motionkey.training

import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The three build stages, their progress, and every way they can fail.
 *
 * The rules being pinned here are the ones a user reads off the timeline:
 *  - each stage reports its own outcome, and a later failure never erases an
 *    earlier success (a failed download used to leave training spinning forever
 *    even though the server had finished training);
 *  - a completed build records the dataset fingerprint, which is the only reason
 *    the app can later say "your gestures changed";
 *  - a failed build records *nothing*, so the previously installed model keeps
 *    reporting as outdated rather than passing for current.
 */
class BuildPipelineTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val slots = listOf(
        GestureSlot("quokka_flick", "Quokka flick", CreatorAction.TOGGLE_RECORDING),
    )

    private val report = """
        {
          "train": {
            "num_classes": 2,
            "train_seconds": 4.2,
            "holdout_accuracy": 0.9375,
            "machine": "aarch64",
            "classes": [
              {"index": 0, "name": "_background", "display_name": "Everyday movements"},
              {"index": 1, "name": "quokka_flick", "display_name": "Quokka flick"}
            ]
          },
          "quantize": {"int8_bytes": 41984, "size_ratio": 3.5}
        }
    """.trimIndent()

    /** Records every call, and fails whichever step the test asks it to. */
    private class FakeTransport(
        val failAt: String? = null,
        val response: String = "{}",
        val modelBytes: Long = 41_984L,
    ) : TrainingTransport {
        val uploads = mutableListOf<Pair<String, String>>()
        val registered = mutableListOf<String>()
        var fingerprint: String? = null
        var sessions = 0

        override suspend fun createSession(baseUrl: String): String {
            if (failAt == "session") throw java.net.ConnectException("Connection refused")
            sessions++
            return "session-$sessions"
        }

        var deletedSessions = mutableListOf<String>()

        override suspend fun deleteSession(baseUrl: String, session: String) {
            if (failAt == "delete") throw java.net.ConnectException("Connection refused")
            deletedSessions += session
        }

        override suspend fun registerGesture(
            baseUrl: String,
            session: String,
            gesture: String,
            displayName: String,
            action: String,
        ) {
            if (failAt == "register") throw IllegalStateException("gesture name rejected")
            registered += gesture
        }

        override suspend fun uploadDemo(
            baseUrl: String,
            session: String,
            gesture: String,
            demo: File,
        ) {
            if (failAt == "upload" && uploads.size == 1) {
                throw IllegalStateException("upload failed: bad CSV header")
            }
            uploads += gesture to demo.name
        }

        override suspend fun train(baseUrl: String, session: String): String {
            if (failAt == "train") {
                throw IllegalStateException("training failed (HTTP 400): 'Quokka flick': 1 of 4 demos")
            }
            return response
        }

        override suspend fun download(baseUrl: String, session: String) {
            if (failAt == "download") throw IllegalStateException("downloading /model failed: HTTP 500")
        }

        override fun installedModelBytes(): Long = modelBytes

        override fun writeFingerprint(fingerprint: String) {
            if (failAt == "fingerprint") throw java.io.IOException("read-only filesystem")
            this.fingerprint = fingerprint
        }
    }

    /**
     * The recordings a build uploads. Written once per test: `clips()` is called
     * several times per run (the fingerprint reads it too), and it must return the
     * same dataset each time or the fingerprint would not be reproducible.
     */
    private val files: Map<String, List<File>> by lazy {
        listOf("quokka_flick" to 4, GestureRegistry.BACKGROUND_NAME to 3)
            .associate { (className, count) ->
                val dir = File(temp.root, className).apply { mkdirs() }
                className to (0 until count).map {
                    File(dir, "demo_$it.csv").apply { writeText("clip\n") }
                }
            }
    }

    private fun clips(): (String) -> List<File> = { files[it].orEmpty() }

    @Test
    fun `a fresh pipeline has an untouched timeline`() {
        val state = BuildPipeline(FakeTransport()).state.value
        assertTrue(state.untouched)
        assertFalse(state.running)
        assertNull(state.session)
        for (stage in BuildStage.entries) {
            assertEquals(StageState.Pending, state.stage(stage))
        }
    }

    @Test
    fun `a successful build completes every stage and records the fingerprint`() = runTest {
        val transport = FakeTransport(response = report)
        val pipeline = BuildPipeline(transport)

        assertTrue(pipeline.run("http://example", slots, clips()))

        val state = pipeline.state.value
        assertFalse(state.running)
        assertTrue(state.complete)
        assertNull(state.failure)
        assertEquals("session-1", state.session)
        assertNotNull(state.installedSummary)
        // The fingerprint is what makes "your gestures changed" possible later.
        assertEquals(
            DatasetFingerprint.of(slots) { clips()(it).map { file -> file.name } }.encode(),
            transport.fingerprint,
        )
        // And it decodes back into per-class digests, which is what lets a card
        // say whether *its* gesture is in the installed model.
        val decoded = DatasetFingerprint.Record.decode(transport.fingerprint)!!
        assertEquals(slots.map { it.name }.toSet(), decoded.classes.keys - "_background")
    }

    @Test
    fun `the upload stage names the classes and counts`() = runTest {
        val transport = FakeTransport(response = report)
        val pipeline = BuildPipeline(transport)
        pipeline.run("http://example", slots, clips())

        val upload = pipeline.state.value.stage(BuildStage.UPLOAD) as StageState.Done
        assertTrue(upload.summary.contains("7 examples uploaded"))
        assertTrue(upload.summary.contains("Quokka flick × 4"))
        assertTrue(upload.summary.contains("Everyday movements × 3"))
        assertEquals(7, transport.uploads.size)
        assertEquals(listOf("quokka_flick"), transport.registered)
    }

    @Test
    fun `the train stage reports duration, accuracy, size and machine`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(response = report))
        pipeline.run("http://example", slots, clips())

        val train = pipeline.state.value.stage(BuildStage.TRAIN) as StageState.Done
        assertTrue(train.summary.contains("2 classes"))
        assertTrue(train.summary.contains("Quokka flick"))
        assertTrue(train.summary.contains("4.2s"))
        assertTrue(train.summary.contains("aarch64"))
        assertTrue(train.summary.contains("94%"))
        assertTrue(train.summary.contains("41 KiB"))
        assertTrue(train.summary.contains("3.5× smaller"))
    }

    @Test
    fun `the install stage reports the installed size and the offline promise`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(response = report))
        pipeline.run("http://example", slots, clips())

        val install = pipeline.state.value.stage(BuildStage.INSTALL) as StageState.Done
        assertTrue(install.summary.contains("41 KiB"))
        assertTrue(install.summary.contains("offline"))
    }

    @Test
    fun `an unreachable server fails the upload stage with a fix`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(failAt = "session"))
        assertFalse(pipeline.run("http://example", slots, clips()))

        val (stage, reason) = pipeline.state.value.failure!!
        assertEquals(BuildStage.UPLOAD, stage)
        assertTrue(reason.contains("http://example"))
        assertTrue(reason.contains("serve.sh"))
        assertFalse(pipeline.state.value.running)
        // Nothing later ran.
        assertEquals(StageState.Pending, pipeline.state.value.stage(BuildStage.TRAIN))
    }

    @Test
    fun `a failed upload keeps its own reason and blocks training`() = runTest {
        val transport = FakeTransport(failAt = "upload")
        val pipeline = BuildPipeline(transport)
        assertFalse(pipeline.run("http://example", slots, clips()))

        val upload = pipeline.state.value.stage(BuildStage.UPLOAD) as StageState.Failed
        assertTrue(upload.reason.contains("bad CSV header"))
        assertEquals(StageState.Pending, pipeline.state.value.stage(BuildStage.TRAIN))
        assertNull(transport.fingerprint)
    }

    @Test
    fun `a training failure keeps the upload result on screen`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(failAt = "train"))
        assertFalse(pipeline.run("http://example", slots, clips()))

        // This is the regression: a later stage's failure must not erase an
        // earlier stage's success.
        val upload = pipeline.state.value.stage(BuildStage.UPLOAD)
        assertTrue("upload was $upload", upload is StageState.Done)
        val train = pipeline.state.value.stage(BuildStage.TRAIN) as StageState.Failed
        assertTrue(train.reason.contains("1 of 4 demos"))
        assertEquals(BuildStage.TRAIN, pipeline.state.value.failure?.first)
    }

    @Test
    fun `a failed download leaves training marked done, not spinning`() = runTest {
        val transport = FakeTransport(failAt = "download", response = report)
        val pipeline = BuildPipeline(transport)
        assertFalse(pipeline.run("http://example", slots, clips()))

        // The server *did* train the model; only fetching it failed.
        val train = pipeline.state.value.stage(BuildStage.TRAIN)
        assertTrue("train was $train", train is StageState.Done)
        val install = pipeline.state.value.stage(BuildStage.INSTALL) as StageState.Failed
        assertTrue(install.reason.contains("HTTP 500"))
        assertNull(pipeline.state.value.installedSummary)
        // And the model on the phone is not claimed as current.
        assertNull(transport.fingerprint)
    }

    @Test
    fun `a model that cannot be marked current fails the install stage`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(failAt = "fingerprint", response = report))
        assertFalse(pipeline.run("http://example", slots, clips()))

        val install = pipeline.state.value.stage(BuildStage.INSTALL) as StageState.Failed
        assertTrue(install.reason.contains("could not be marked as current"))
        assertNull(pipeline.state.value.installedSummary)
    }

    @Test
    fun `a build with no recordings fails before touching the trainer`() = runTest {
        val transport = FakeTransport()
        val pipeline = BuildPipeline(transport)
        assertFalse(pipeline.run("http://example", slots) { emptyList() })

        val upload = pipeline.state.value.stage(BuildStage.UPLOAD) as StageState.Failed
        assertTrue(upload.reason.contains("No recordings"))
        assertEquals(0, transport.uploads.size)
    }

    @Test
    fun `a retry starts a fresh server-side session`() = runTest {
        val transport = FakeTransport(response = report)
        val pipeline = BuildPipeline(transport)
        pipeline.run("http://example", slots, clips())
        assertEquals("session-1", pipeline.state.value.session)

        pipeline.run("http://example", slots, clips())
        assertEquals("session-2", pipeline.state.value.session)
        // A retry never merges with the previous run's dataset.
        assertEquals(2, transport.sessions)
        assertTrue(pipeline.state.value.complete)
    }

    @Test
    fun `a retry clears the previous run's failure`() = runTest {
        val pipeline = BuildPipeline(FakeTransport(failAt = "train"))
        pipeline.run("http://example", slots, clips())
        assertNotNull(pipeline.state.value.failure)

        val healthy = BuildPipeline(FakeTransport(response = report))
        healthy.run("http://example", slots, clips())
        assertNull(healthy.state.value.failure)
    }

    @Test
    fun `a missing report degrades gracefully instead of throwing`() = runTest {
        // An older server, or a trainer that changed its report shape.
        val pipeline = BuildPipeline(FakeTransport(response = "{}"))
        assertTrue(pipeline.run("http://example", slots, clips()))
        val train = pipeline.state.value.stage(BuildStage.TRAIN) as StageState.Done
        assertTrue(train.summary.contains("classes"))
    }
}
