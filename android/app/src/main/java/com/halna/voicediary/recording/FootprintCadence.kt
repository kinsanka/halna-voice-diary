package com.halna.voicediary.recording

/** Elapsed time only. Compare against the last movement anchor so slow travel accumulates. */
internal class FootprintCadence {
    enum class Mode(val minutes: Int, val label: String) {
        MOVING(5, "移动中"), STILL(30, "静止"), RESTING(60, "长时间静止")
    }

    var mode = Mode.MOVING
        private set
    private var stationarySince: Long? = null
    private var lastSample: Long? = null

    // A small delivery jitter must not discard a whole interval.
    fun due(now: Long): Boolean = lastSample?.let { now - it >= mode.minutes * 60_000L - 5_000L } ?: true

    fun movement() {
        mode = Mode.MOVING
        stationarySince = null
    }

    /** Returns true when the caller should replace the location anchor. */
    fun sample(now: Long, distanceM: Float, errorM: Float, speedMps: Float): Boolean {
        val first = stationarySince == null
        lastSample = now
        if (first || distanceM >= errorM.coerceIn(100f, 300f) || speedMps >= 1.5f) {
            mode = Mode.MOVING
            stationarySince = now
            return true
        }
        mode = if (now - checkNotNull(stationarySince) >= 60 * 60_000L) Mode.RESTING else Mode.STILL
        return false
    }
}
