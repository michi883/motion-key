package dev.motionkey.training

import java.io.File

/**
 * Everything a build needs from the outside world, as one seam.
 *
 * `ModelStore` is the real implementation (OkHttp, app-private files); a fake one
 * lets `BuildPipelineTest` drive all three stages — including a server that
 * refuses to train and a download that dies halfway — on the JVM. Before this
 * existed, the only way to see what the timeline did on a failure was to break
 * the server by hand.
 *
 * Deliberately the *whole* network surface of a build. Nothing here is reachable
 * from recognition, which is what keeps the offline guarantee checkable by
 * looking at one interface.
 */
interface TrainingTransport {

    /** Starts a fresh, empty server-side dataset and returns its id. */
    suspend fun createSession(baseUrl: String): String

    /** Declares one user-created gesture — the name they typed, the action they picked. */
    suspend fun registerGesture(
        baseUrl: String,
        session: String,
        gesture: String,
        displayName: String,
        action: String,
    )

    suspend fun uploadDemo(baseUrl: String, session: String, gesture: String, demo: File)

    /** Trains + quantizes on the server; returns the JSON report. */
    suspend fun train(baseUrl: String, session: String): String

    /** Fetches the model *and* its labels, installing both only once both arrive. */
    suspend fun download(baseUrl: String, session: String)

    /**
     * Discards a server-side dataset. Part of "Reset everything", so the user's
     * recordings do not outlive the reset on the training machine.
     *
     * Best effort by contract: the server may already have dropped it, or be
     * unreachable, and neither is a reason to block a local reset.
     */
    suspend fun deleteSession(baseUrl: String, session: String)

    /** Size of the model now installed, for the timeline summary. */
    fun installedModelBytes(): Long

    /**
     * Records which dataset the freshly installed model was trained on, so the
     * app can tell later that the user has changed something since.
     */
    fun writeFingerprint(fingerprint: String)
}
