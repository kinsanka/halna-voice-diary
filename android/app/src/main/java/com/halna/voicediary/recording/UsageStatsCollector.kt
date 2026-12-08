package com.halna.voicediary.recording

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import android.provider.Settings
import com.halna.voicediary.data.AppUsageItem
import com.halna.voicediary.data.UsageSnapshot
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Reads per-app foreground usage duration for today (and the last 30 minutes) using
 * Android's official UsageStatsManager.queryEvents API (far more accurate than queryUsageStats).
 */
object UsageStatsCollector {

    private val SHANGHAI = ZoneId.of("Asia/Shanghai")
    private val ISO_FMT = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(SHANGHAI)

    fun hasPermission(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    fun openUsageAccessSettings(context: Context) {
        val intent = Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    internal data class RawUsageEvent(
        val packageName: String,
        val className: String,
        val eventType: Int,
        val timeStamp: Long
    )

    internal data class ComputedAppUsage(
        val packageName: String,
        val totalMs: Long,
        val recentMs: Long,
        val lastUsedMs: Long
    )

    /**
     * Pure event-stream aggregator keyed by `(packageName, className)` so SplashActivity's
     * delayed `ACTIVITY_STOPPED` NEVER wipes out `MainActivity`'s active foreground session,
     * with interval union merging per package to avoid double-counting during transitions.
     */
    internal fun aggregateEvents(
        events: List<RawUsageEvent>,
        startOfDayMs: Long,
        nowMs: Long,
        recentCutoffMs: Long
    ): List<ComputedAppUsage> {
        val activeByKey = HashMap<String, Pair<String, Long>>() // "pkg#cls" -> (pkg, startTs)
        val intervalsByPkg = HashMap<String, MutableList<Pair<Long, Long>>>()

        fun recordInterval(pkg: String, startMs: Long, endMs: Long) {
            if (endMs <= startMs) return
            val clampedStart = maxOf(startMs, startOfDayMs)
            val clampedEnd = minOf(endMs, nowMs)
            if (clampedEnd <= clampedStart) return
            // Guard against corrupt system clock jumps > 12h in a single continuous session
            if (clampedEnd - clampedStart > 12 * 3600_000L) return
            intervalsByPkg.getOrPut(pkg) { mutableListOf() }.add(clampedStart to clampedEnd)
        }

        for (ev in events) {
            val pkg = ev.packageName
            if (pkg.isBlank()) continue
            val ts = ev.timeStamp
            val key = "$pkg#${ev.className}"
            when (ev.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    activeByKey[key] = pkg to ts
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val active = activeByKey.remove(key)
                    if (active != null) {
                        recordInterval(active.first, active.second, ts)
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                UsageEvents.Event.KEYGUARD_SHOWN,
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    val entries = activeByKey.values.toList()
                    activeByKey.clear()
                    for ((p, start) in entries) {
                        recordInterval(p, start, ts)
                    }
                }
            }
        }
        // Flush any currently foregrounded activity up to nowMs
        for ((p, start) in activeByKey.values) {
            recordInterval(p, start, nowMs)
        }

        // Merge overlapping intervals per package (handles split-screen & Activity A->B overlaps)
        val result = ArrayList<ComputedAppUsage>(intervalsByPkg.size)
        for ((pkg, rawList) in intervalsByPkg) {
            if (rawList.isEmpty()) continue
            rawList.sortBy { it.first }
            var totalMs = 0L
            var recentMs = 0L
            var lastUsedMs = 0L
            var curStart = rawList[0].first
            var curEnd = rawList[0].second

            fun flushMerged(s: Long, e: Long) {
                totalMs += (e - s)
                if (e > lastUsedMs) lastUsedMs = e
                val rStart = maxOf(s, recentCutoffMs)
                if (e > rStart) {
                    recentMs += (e - rStart)
                }
            }

            for (i in 1 until rawList.size) {
                val (s, e) = rawList[i]
                if (s <= curEnd) {
                    if (e > curEnd) curEnd = e
                } else {
                    flushMerged(curStart, curEnd)
                    curStart = s
                    curEnd = e
                }
            }
            flushMerged(curStart, curEnd)
            result.add(ComputedAppUsage(pkg, totalMs, recentMs, lastUsedMs))
        }
        return result
    }

    fun collectToday(context: Context, recentWindowMin: Int = 30): UsageSnapshot? {
        if (!hasPermission(context)) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null

        val nowMs = System.currentTimeMillis()
        val today = LocalDate.now(SHANGHAI)
        val startOfDayMs = today.atStartOfDay(SHANGHAI).toInstant().toEpochMilli()
        val recentCutoffMs = nowMs - recentWindowMin * 60_000L

        // Query 2h before midnight so apps already open across 00:00 are clamped & counted cleanly
        val queryStartMs = startOfDayMs - 2 * 3600_000L
        val events = runCatching { usm.queryEvents(queryStartMs, nowMs) }.getOrNull() ?: return null
        val event = UsageEvents.Event()
        val rawEvents = ArrayList<RawUsageEvent>(512)
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            rawEvents.add(
                RawUsageEvent(
                    packageName = pkg,
                    className = event.className.orEmpty(),
                    eventType = event.eventType,
                    timeStamp = event.timeStamp
                )
            )
        }

        val aggregated = aggregateEvents(rawEvents, startOfDayMs, nowMs, recentCutoffMs)

        val pm = context.packageManager
        val ignoredPrefixes = listOf(
            "com.android.systemui",
            "com.android.launcher",
            "com.oppo.launcher",
            "com.oplus.launcher",
            "com.coloros.launcher",
            "com.oneplus.launcher",
            "com.miui.home",
            "com.huawei.android.launcher",
            "com.android.settings.intelligence",
            context.packageName
        )

        val items = aggregated
            .filter { entry ->
                entry.totalMs >= 30_000L &&
                    ignoredPrefixes.none { entry.packageName == it || entry.packageName.startsWith("$it.") }
            }
            .map { entry ->
                val label = resolveLabel(pm, entry.packageName)
                AppUsageItem(
                    packageName = entry.packageName,
                    label = label,
                    totalMinutes = ((entry.totalMs + 30_000L) / 60_000L).toInt().coerceAtLeast(1),
                    recentMinutes = ((entry.recentMs + 30_000L) / 60_000L).toInt(),
                    lastUsedAt = if (entry.lastUsedMs > 0L) ISO_FMT.format(Instant.ofEpochMilli(entry.lastUsedMs)) else ""
                )
            }
            .sortedWith(compareByDescending<AppUsageItem> { it.totalMinutes }.thenByDescending { it.recentMinutes })
            .take(40)

        val totalMin = items.sumOf { it.totalMinutes }
        return UsageSnapshot(
            date = today.toString(),
            totalMinutes = totalMin,
            recentWindowMin = recentWindowMin,
            apps = items,
            updatedAt = ISO_FMT.format(Instant.ofEpochMilli(nowMs))
        )
    }

    private fun resolveLabel(pm: PackageManager, pkg: String): String {
        return runCatching {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0)
            }
            pm.getApplicationLabel(info)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
        }.getOrDefault(pkg)
    }
}
