package com.halna.voicediary.data

/** Serialized by the repository mutex. Only an explicit event can initiate collection. */
internal class RefreshPolicy {
    private var lastCompletion: Long? = null

    fun shouldCollect(nowMs: Long, manual: Boolean): Boolean =
        manual || lastCompletion?.let { nowMs - it >= 60_000L } != false

    fun complete(nowMs: Long, usage: Boolean, location: Boolean, health: Boolean): String {
        lastCompletion = nowMs
        return when {
            usage && location && health -> "uploaded"
            usage || location || health -> "partial"
            else -> "unavailable"
        }
    }
}
