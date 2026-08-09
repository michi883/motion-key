package dev.motionkey.inference

import android.content.Context
import dev.motionkey.training.TrainingTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Talks to the MotionKey server: uploads landmark demos, triggers training, and
 * fetches the personalized model + labels into app-private storage. Falls back
 * to the model bundled in assets (trained on synthetic demos) so a fresh
 * install can run recognition before the first training round.
 *
 * **Every build runs in its own server-side session.** [createSession] returns
 * an id, and the gestures, demos, training and download for one *Build and
 * install model* all quote it. A training run therefore sees exactly the demos
 * this run uploaded — never a class the user has since renamed or deleted, and
 * never yesterday's leftovers. It also removes the old ".sent" bookkeeping,
 * which could silently skip a demo the server had never actually received.
 *
 * Every network call here happens between takes — recognition itself never
 * needs the network, and nothing in this class is reachable from
 * [RecognitionEngine].
 */
class ModelStore(private val context: Context) : TrainingTransport {

    private val client = OkHttpClient.Builder()
        // Training is synchronous on the server; at this model size it is seconds,
        // but give it room on a cold Arm64 instance.
        .callTimeout(10, TimeUnit.MINUTES)
        .readTimeout(10, TimeUnit.MINUTES)
        .build()
    private val dir = File(context.filesDir, "model")

    val modelFile: File get() = File(dir, "model_int8.tflite")
    val labelsFile: File get() = File(dir, "labels.json")

    /**
     * Which dataset the installed model was trained on. Absent for the bundled
     * asset model, which is nobody's dataset.
     */
    private val fingerprintFile: File get() = File(dir, "dataset.fingerprint")

    fun isModelAvailable(): Boolean = modelFile.exists() && labelsFile.exists()

    /** Size of the installed model, for the UI summary. */
    override fun installedModelBytes(): Long = modelFile.length()

    /** The dataset fingerprint recorded at install time, or null if there is none. */
    fun installedFingerprint(): String? =
        runCatching { fingerprintFile.readText().trim().ifBlank { null } }.getOrNull()

    override fun writeFingerprint(fingerprint: String) {
        dir.mkdirs()
        fingerprintFile.writeText(fingerprint)
    }

    /** True when a fingerprint is on file, i.e. some model here was built from a dataset. */
    fun hasFingerprint(): Boolean = fingerprintFile.exists()

    /**
     * Removes the installed model, its class table and its fingerprint.
     *
     * Deliberately not "delete the directory": the caller may be holding the
     * model open in an interpreter, and the three files are the whole of what an
     * install writes. Recognition must be stopped first — [RecognitionEngine.stop]
     * closes the interpreter — which the UI does before calling this.
     */
    fun clearInstalled(): Boolean {
        var ok = true
        for (file in listOf(modelFile, labelsFile, fingerprintFile)) {
            if (file.exists() && !file.delete()) ok = false
        }
        return ok
    }

    /** The class table of the installed model, or null if none is installed. */
    fun installedMetadata(): ModelMetadata? = runCatching {
        ModelMetadata.parse(labelsFile.readText())
    }.getOrNull()

    /**
     * Copies the bundled asset model into place if nothing is installed yet.
     *
     * No fingerprint is written, and any leftover one is removed: the bundled
     * model was trained on synthetic demos, so it belongs to no dataset on this
     * phone and must report as [ModelFreshness.BUNDLED][dev.motionkey.training.ModelFreshness]
     * rather than passing for the user's own.
     */
    fun installBundledModelIfAny(): Boolean = try {
        dir.mkdirs()
        var copied = false
        for ((asset, dest) in listOf(
            "model_int8.tflite" to modelFile,
            "labels.json" to labelsFile,
        )) {
            if (!dest.exists()) {
                context.assets.open(asset).use { input ->
                    dest.outputStream().use { input.copyTo(it) }
                }
                copied = true
            }
        }
        if (copied) fingerprintFile.delete()
        true
    } catch (_: java.io.FileNotFoundException) {
        false
    }

    /** Starts a fresh, empty server-side dataset and returns its id. */
    override suspend fun createSession(baseUrl: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/sessions")
            .post("".toRequestBody(null))
            .build()
        val body = call(request, "starting a training session")
        JSONObject(body).getString("session")
    }

    /**
     * Declares one user-created gesture in [session]: the name they typed and
     * the action they picked. Idempotent. The server stores it next to the demos
     * and the trainer copies it into labels.json.
     */
    override suspend fun registerGesture(
        baseUrl: String,
        session: String,
        gesture: String,
        displayName: String,
        action: String,
    ): Unit = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("display_name", displayName)
            .put("action", action)
            .toString()
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/sessions/$session/gestures/$gesture")
            .post(payload.toRequestBody("application/json".toMediaType()))
            .build()
        call(request, "registering “$displayName”")
    }

    override suspend fun uploadDemo(
        baseUrl: String,
        session: String,
        gesture: String,
        demo: File,
    ): Unit = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("files", demo.name, demo.asRequestBody("text/csv".toMediaType()))
            .build()
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/sessions/$session/demos/$gesture")
            .post(body)
            .build()
        call(request, "uploading ${demo.name}")
    }

    /** Discards a server-side dataset. Failures are the caller's to ignore. */
    override suspend fun deleteSession(baseUrl: String, session: String): Unit =
        withContext(Dispatchers.IO) {
            val request = Request.Builder()
                .url("${baseUrl.trimEnd('/')}/sessions/$session")
                .delete()
                .build()
            call(request, "clearing the training session")
        }

    /** The server's view of whether [session] can be trained. */
    suspend fun readiness(baseUrl: String, session: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/sessions/$session/readiness")
            .build()
        call(request, "checking the dataset")
    }

    /** Triggers training + quantization for [session]; returns its JSON report. */
    override suspend fun train(baseUrl: String, session: String): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("${baseUrl.trimEnd('/')}/sessions/$session/train")
            .post("".toRequestBody(null))
            .build()
        call(request, "training")
    }

    /**
     * Fetches this session's model *and* its labels, installing both only once
     * both have arrived.
     *
     * Downloading straight into place would leave a model paired with the
     * previous run's labels if the second request failed — the class table is
     * the contract that maps an output index to the user's gesture and action,
     * so a mismatched pair fires the wrong action rather than failing loudly.
     */
    override suspend fun download(baseUrl: String, session: String): Unit = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val staged = listOf(
            "/sessions/$session/model" to File(dir, "model_int8.tflite.part"),
            "/sessions/$session/labels" to File(dir, "labels.json.part"),
        )
        try {
            for ((path, dest) in staged) {
                val request = Request.Builder().url(baseUrl.trimEnd('/') + path).build()
                client.newCall(request).execute().use { response ->
                    check(response.isSuccessful) {
                        "downloading $path failed: HTTP ${response.code}"
                    }
                    dest.outputStream().use { response.body!!.byteStream().copyTo(it) }
                }
            }
            // Validate before installing: a captive portal or an error page would
            // otherwise be installed as "the model" and fail at recognition time.
            val labels = ModelMetadata.parse(staged[1].second.readText())
            check(staged[0].second.length() > 0) { "downloaded model is empty" }
            check(labels.classes.size >= 2) { "downloaded labels.json has no gestures" }

            check(staged[0].second.renameTo(modelFile)) { "could not install the model file" }
            check(staged[1].second.renameTo(labelsFile)) { "could not install labels.json" }
        } finally {
            staged.forEach { (_, part) -> part.delete() }
        }
    }

    /**
     * Runs a request and returns its body, turning a failure into a message that
     * names what was being attempted. The server puts the useful detail
     * (per-class readiness, a trainer stack trace) in the body, so it is kept.
     */
    private fun call(request: Request, what: String): String =
        client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw ServerException("$what failed (HTTP ${response.code})", text)
            }
            text
        }

    /** A server-side failure, carrying the body so the UI can explain it. */
    class ServerException(message: String, val body: String) : Exception(
        if (body.isBlank()) message else "$message: ${detail(body)}"
    ) {
        companion object {
            /** FastAPI puts errors under "detail"; fall back to the raw body. */
            fun detail(body: String): String = runCatching {
                val root = JSONObject(body)
                val detail = root.opt("detail") ?: return@runCatching body
                if (detail is JSONObject) {
                    val problems = detail.optJSONArray("problems")
                    if (problems != null) {
                        return@runCatching (0 until problems.length())
                            .joinToString("; ") { problems.getString(it) }
                    }
                    detail.optString("error", detail.toString())
                } else {
                    detail.toString()
                }
            }.getOrDefault(body).take(400)
        }
    }
}
