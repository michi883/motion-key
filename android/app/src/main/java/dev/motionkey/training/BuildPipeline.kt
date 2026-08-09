package dev.motionkey.training

import android.util.Log
import dev.motionkey.actions.CreatorAction
import dev.motionkey.gestures.GestureRegistry
import dev.motionkey.gestures.GestureSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File

/** The three things "Build and install model" does, in order. */
/**
 * The three things a build does, each named three ways.
 *
 * [title] is the neutral name, used before the stage runs and in failure
 * messages; [runningTitle] is what it is doing; [doneTitle] is what happened.
 * The timeline reads as a sequence of accomplished facts once it is finished —
 * "Examples uploaded · Model trained · Installed on phone" — which is what makes
 * a build legible at a glance instead of a list of tasks with ticks on it.
 */
enum class BuildStage(
    val title: String,
    val runningTitle: String,
    val doneTitle: String,
) {
    UPLOAD("Upload examples", "Uploading examples", "Examples uploaded"),
    TRAIN("Train model", "Training model", "Model trained"),
    INSTALL("Install on phone", "Installing on phone", "Installed on phone"),
}

/**
 * Where one stage is.
 *
 * Each stage owns its own state, so one stage's result can never overwrite
 * another's — the old single `status` string meant a training error erased the
 * upload summary and vice versa.
 */
sealed interface StageState {

    data object Pending : StageState

    /** In progress. [message] is a live description, not a spinner caption. */
    data class Running(val message: String) : StageState

    /** Finished. [summary] is the line kept in the timeline. */
    data class Done(val summary: String) : StageState

    /** Failed, with a specific reason and something the user can retry. */
    data class Failed(val reason: String) : StageState
}

/**
 * The whole build, as the UI renders it: three stages plus the durable timeline
 * of what happened.
 */
data class BuildState(
    val running: Boolean = false,
    val session: String? = null,
    val stages: Map<BuildStage, StageState> =
        BuildStage.entries.associateWith { StageState.Pending },
    /** Set once every stage has succeeded. */
    val installedSummary: String? = null,
) {
    fun stage(stage: BuildStage): StageState = stages[stage] ?: StageState.Pending

    val failure: Pair<BuildStage, String>?
        get() = stages.entries
            .firstOrNull { it.value is StageState.Failed }
            ?.let { it.key to (it.value as StageState.Failed).reason }

    val complete: Boolean get() = stages.values.all { it is StageState.Done }

    /** True before any build has been attempted, so the timeline can stay hidden. */
    val untouched: Boolean
        get() = !running && session == null && stages.values.all { it is StageState.Pending }
}

/**
 * Runs upload → train → fetch as one action, exposing all three stages live.
 *
 * Every run gets a fresh server-side session, so the model that comes back was
 * trained on exactly the demos this run uploaded — not on whatever the server
 * happened to be holding. That is why there is no longer a "reset server data"
 * button to forget.
 *
 * Two rules the stage states depend on:
 *  - **A stage is marked Done when that stage finishes, not later.** The train
 *    summary used to be written during the install step, so a failed download
 *    left training showing a spinner forever even though the server had trained
 *    the model successfully.
 *  - **A successful install records the dataset fingerprint**, which is what lets
 *    the app notice later that the user has changed a gesture or added a
 *    recording and the installed model no longer matches.
 *
 * The pipeline never throws: a failure stops the run and lands in that stage's
 * [StageState.Failed] with the server's own explanation, which the UI offers to
 * retry. Every dependency arrives through [TrainingTransport], so `BuildPipelineTest`
 * drives the whole thing — including each failure — without a server.
 */
class BuildPipeline(private val transport: TrainingTransport) {

    private val _state = MutableStateFlow(BuildState())
    val state: StateFlow<BuildState> = _state.asStateFlow()

    /**
     * Runs the whole build.
     *
     * [demosFor] returns the recordings on disk for a class name; the caller owns
     * the file layout. Returns true when a model was installed.
     */
    suspend fun run(
        baseUrl: String,
        slots: List<GestureSlot>,
        demosFor: (String) -> List<File>,
    ): Boolean {
        _state.value = BuildState(running = true)

        // Taken before the first upload, so the fingerprint describes precisely
        // the dataset that is about to be sent.
        val fingerprint =
            DatasetFingerprint.of(slots) { demosFor(it).map { file -> file.name } }.encode()

        val session = try {
            transport.createSession(baseUrl)
        } catch (e: Exception) {
            return fail(BuildStage.UPLOAD, "Could not reach the server at $baseUrl. ${reason(e)}")
        }
        _state.value = _state.value.copy(session = session)
        Log.i(TAG, "build session=$session fingerprint=${fingerprint.lines().joinToString(" ")}")

        val uploaded = upload(baseUrl, session, slots, demosFor) ?: return false
        val report = train(baseUrl, session, uploaded) ?: return false
        return install(baseUrl, session, report, fingerprint)
    }

    /** Uploads every gesture registration and every recording. Returns the per-class counts. */
    private suspend fun upload(
        baseUrl: String,
        session: String,
        slots: List<GestureSlot>,
        demosFor: (String) -> List<File>,
    ): Map<String, Int>? {
        set(BuildStage.UPLOAD, StageState.Running("Starting upload…"))
        val counts = linkedMapOf<String, Int>()
        try {
            for (slot in slots) {
                // The action id is opaque to the trainer and the server — they
                // record it into labels.json and never interpret it. A slot whose
                // action this build removed sends the id it still holds, which
                // keeps the class table honest about what the mapping *was* while
                // GestureBindings keeps recognition from acting on it.
                transport.registerGesture(
                    baseUrl,
                    session,
                    slot.name,
                    slot.displayName,
                    slot.action?.id ?: slot.storedActionId ?: CreatorAction.UNMAPPED_ID,
                )
            }
            val work = buildList {
                for (slot in slots) addAll(demosFor(slot.name).map { slot.name to it })
                addAll(
                    demosFor(GestureRegistry.BACKGROUND_NAME)
                        .map { GestureRegistry.BACKGROUND_NAME to it }
                )
            }
            if (work.isEmpty()) {
                fail(BuildStage.UPLOAD, "No recordings to upload.")
                return null
            }
            work.forEachIndexed { i, (gesture, file) ->
                set(
                    BuildStage.UPLOAD,
                    StageState.Running("Uploading example ${i + 1} of ${work.size}…"),
                )
                transport.uploadDemo(baseUrl, session, gesture, file)
                counts[gesture] = (counts[gesture] ?: 0) + 1
            }
        } catch (e: Exception) {
            fail(BuildStage.UPLOAD, reason(e))
            return null
        }

        val named = counts.entries.joinToString(", ") { (name, n) ->
            val display = slots.firstOrNull { it.name == name }?.displayName
                ?: GestureRegistry.BACKGROUND_DISPLAY_NAME
            "$display × $n"
        }
        set(BuildStage.UPLOAD, StageState.Done("${counts.values.sum()} examples uploaded: $named"))
        return counts
    }

    /**
     * Trains on the server and files the result under [BuildStage.TRAIN] straight
     * away, so what the timeline says about training does not depend on whether
     * the download afterwards works.
     */
    private suspend fun train(
        baseUrl: String,
        session: String,
        uploaded: Map<String, Int>,
    ): JSONObject? {
        set(
            BuildStage.TRAIN,
            StageState.Running("Training on the server — a few seconds on Arm64…"),
        )
        val report = try {
            JSONObject(transport.train(baseUrl, session))
        } catch (e: Exception) {
            fail(BuildStage.TRAIN, reason(e))
            return null
        }
        set(BuildStage.TRAIN, StageState.Done(trainSummary(report, uploaded)))
        return report
    }

    /** The judged numbers: how long, how accurate, how big, on what machine. */
    private fun trainSummary(report: JSONObject, uploaded: Map<String, Int>): String {
        val train = report.optJSONObject("train")
        val quantize = report.optJSONObject("quantize")
        val classes = train?.optJSONArray("classes")
        val names = (0 until (classes?.length() ?: 0)).joinToString(", ") {
            classes!!.getJSONObject(it).optString("display_name").ifBlank {
                classes.getJSONObject(it).optString("name")
            }
        }
        val seconds = train?.optDouble("train_seconds") ?: 0.0
        val accuracy = train?.optDouble("holdout_accuracy") ?: 0.0
        val int8Kib = (quantize?.optInt("int8_bytes") ?: 0) / 1024
        val ratio = quantize?.optDouble("size_ratio") ?: 0.0
        return buildString {
            append("${train?.optInt("num_classes") ?: uploaded.size} classes [$names]")
            append(" · %.1fs".format(seconds))
            train?.optString("machine")?.takeIf { it.isNotBlank() }?.let { append(" on $it") }
            append(" · holdout accuracy %.0f%%".format(accuracy * 100))
            append(" · int8 $int8Kib KiB (%.1f× smaller than fp32)".format(ratio))
        }
    }

    /**
     * Downloads the model + labels and records what dataset they came from.
     *
     * The fingerprint is written only after both files are installed, so a build
     * that dies mid-download leaves the *previous* fingerprint in place and the
     * app keeps saying "rebuild" — the safe direction to be wrong in.
     */
    private suspend fun install(
        baseUrl: String,
        session: String,
        report: JSONObject,
        fingerprint: String,
    ): Boolean {
        set(BuildStage.INSTALL, StageState.Running("Downloading the model and labels…"))
        try {
            transport.download(baseUrl, session)
        } catch (e: Exception) {
            return fail(BuildStage.INSTALL, reason(e))
        }
        try {
            transport.writeFingerprint(fingerprint)
        } catch (e: Exception) {
            return fail(
                BuildStage.INSTALL,
                "The model installed but could not be marked as current: ${reason(e)}",
            )
        }

        val kib = transport.installedModelBytes() / 1024
        val accuracy = report.optJSONObject("train")?.optDouble("holdout_accuracy") ?: 0.0
        val summary = "$kib KiB installed · recognition runs offline from here"
        set(BuildStage.INSTALL, StageState.Done(summary))
        _state.value = _state.value.copy(running = false, installedSummary = summary)
        Log.i(TAG, "build complete: $summary (holdout accuracy $accuracy)")
        return true
    }

    /** Back to "no build has been attempted" — part of "Reset everything". */
    fun reset() {
        _state.value = BuildState()
    }

    private fun set(stage: BuildStage, value: StageState) {
        _state.value = _state.value.copy(stages = _state.value.stages + (stage to value))
    }

    private fun fail(stage: BuildStage, reason: String): Boolean {
        Log.w(TAG, "${stage.title} failed: $reason")
        set(stage, StageState.Failed(reason))
        _state.value = _state.value.copy(running = false)
        return false
    }

    /** The most specific message available, preferring the server's own words. */
    private fun reason(e: Exception): String = when (e) {
        is java.net.ConnectException, is java.net.SocketTimeoutException,
        is java.net.UnknownHostException ->
            "Could not reach the server — is ./scripts/serve.sh running, and " +
                "have you run ./scripts/connect_pixel.sh? (${e.message})"

        else -> e.message ?: e::class.java.simpleName
    }

    private companion object {
        const val TAG = "BuildPipeline"
    }
}
