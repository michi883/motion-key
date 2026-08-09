package dev.motionkey.inference

import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteRT wrapper around the personalized hand-gesture model.
 *
 * Takes one raw landmark sequence, applies exactly the preprocessing the
 * trainer applied (sequence normalization, then standardization with the
 * training-set statistics carried in labels.json), and returns the winning
 * class.
 *
 * Hot path is allocation-free: the scratch, input, and output buffers are
 * created once and reused. XNNPACK is enabled explicitly so inference hits
 * Arm-optimized kernels on the Pixel CPU.
 */
class GestureClassifier(
    modelFile: File,
    labelsFile: File,
    /** Only the benchmark turns this off, to measure what XNNPACK is worth on Arm. */
    useXnnpack: Boolean = true,
) : AutoCloseable {

    /** The user's gesture names and actions, as trained. */
    val metadata: ModelMetadata = ModelMetadata.parse(labelsFile.readText())

    val classes: List<GestureClass> get() = metadata.classes
    val labels: List<String> get() = metadata.labels
    val sequenceFrames: Int get() = metadata.sequenceFrames
    val strideFrames: Int get() = metadata.strideFrames
    val fps: Int get() = metadata.fps
    val channels: Int get() = metadata.channels

    private val mean = metadata.mean
    private val std = metadata.std

    private val interpreter: Interpreter
    private val normalized: FloatArray
    private val inputBuffer: ByteBuffer
    private val outputBuffer: ByteBuffer

    /** Scores of the most recent [classify] call, parallel to [classes]. */
    val scores: FloatArray

    /** Grid spacing the sequence buffer must resample incoming frames onto. */
    val frameIntervalMillis: Long get() = 1000L / fps

    init {
        val options = Interpreter.Options().apply {
            numThreads = 1
            useXNNPACK = useXnnpack
        }
        require(modelFile.exists()) { "model file missing: ${modelFile.name}" }
        interpreter = Interpreter(modelFile, options)

        // labels.json and the .tflite are fetched as two separate files, so they
        // can get out of step — a half-finished download, or a model swapped by
        // hand. Catching it here turns a silent wrong-class-name bug into a
        // startup error that names the mismatch.
        val outputShape = interpreter.getOutputTensor(0).shape()
        val outputs = outputShape.last()
        require(outputs == metadata.classes.size) {
            "model has $outputs output classes but labels.json describes " +
                "${metadata.classes.size} (${metadata.labels}). Fetch the model and " +
                "its labels again — they came from different training runs."
        }
        val inputShape = interpreter.getInputTensor(0).shape()
        require(inputShape.size == 3 && inputShape[1] == sequenceFrames && inputShape[2] == channels) {
            "model expects input ${inputShape.toList()}, but labels.json says " +
                "[1, $sequenceFrames, $channels]"
        }

        normalized = FloatArray(sequenceFrames * channels)
        inputBuffer = ByteBuffer.allocateDirect(sequenceFrames * channels * 4)
            .order(ByteOrder.nativeOrder())
        outputBuffer = ByteBuffer.allocateDirect(classes.size * 4).order(ByteOrder.nativeOrder())
        scores = FloatArray(classes.size)
    }

    /**
     * Classify one raw sequence (sequenceFrames * channels floats, oldest frame
     * first) as produced by [SequenceBuffer.snapshotInto].
     * [scores] holds the full distribution behind the returned [Prediction].
     */
    fun classify(rawSequence: FloatArray): Prediction {
        LandmarkNormalizer.normalizeInto(rawSequence, normalized, sequenceFrames)
        inputBuffer.clear()
        for (i in normalized.indices) {
            val c = i % channels
            inputBuffer.putFloat((normalized[i] - mean[c]) / std[c])
        }
        inputBuffer.rewind()
        outputBuffer.clear()
        interpreter.run(inputBuffer, outputBuffer)
        outputBuffer.rewind()
        var best = 0
        for (i in scores.indices) {
            scores[i] = outputBuffer.getFloat(i * 4)
            if (scores[i] > scores[best]) best = i
        }
        // [scores] is the reusable buffer, handed out rather than copied so the
        // hot path stays allocation-free. Callers read it on this call or not at
        // all — see Prediction.
        return Prediction(best, scores[best], scores)
    }

    /** Last-invoke latency in nanoseconds as reported by the interpreter, for benchmarks. */
    fun lastLatencyNanos(): Long = interpreter.lastNativeInferenceDurationNanoseconds ?: -1L

    override fun close() = interpreter.close()
}
