package dev.motionkey.inference

/**
 * Loads a recorded demo CSV from test resources and replays it into a pipeline
 * exactly the way the camera would.
 *
 * The fixtures under `src/test/resources/replay/` are *real* recordings made on
 * a Pixel — irregular frame timing, real MediaPipe landmarks and all — so these
 * tests exercise the resampling and normalization the device actually performs
 * rather than a tidy synthetic signal. Their names are arbitrary: nothing in
 * MotionKey has a gesture vocabulary, and a fixture must not invent one.
 */
object LandmarkReplay {

    /** One recorded frame: the model's channel layout plus its timestamp. */
    data class Frame(val timestampMs: Long, val channels: FloatArray) {
        override fun equals(other: Any?) = this === other
        override fun hashCode() = System.identityHashCode(this)
    }

    /** Parses `t,present,x0,y0,z0,…` — the format `LandmarkRecorder` writes. */
    fun load(resource: String): List<Frame> {
        val text = checkNotNull(javaClass.getResourceAsStream(resource)) {
            "missing test fixture $resource"
        }.bufferedReader().readText()

        val lines = text.trim().lines()
        check(lines.first().trim() == LandmarkFormat.CSV_HEADER) {
            "fixture $resource is not a landmark recording"
        }
        return lines.drop(1).filter { it.isNotBlank() }.map { line ->
            val values = line.split(",").map { it.trim().toFloat() }
            check(values.size == LandmarkFormat.CHANNELS + 1) {
                "fixture $resource has ${values.size} columns"
            }
            Frame(
                timestampMs = (values[0] * 1000).toLong(),
                channels = FloatArray(LandmarkFormat.CHANNELS) { values[it + 1] },
            )
        }
    }

    /** A frame with no hand in it, as the analyzer produces when the user lowers their arm. */
    fun emptyFrame(): FloatArray = FloatArray(LandmarkFormat.CHANNELS)
}
