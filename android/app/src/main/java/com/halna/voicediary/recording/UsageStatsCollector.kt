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

    fun collectToday(context: Context, recentWindowMin: Int = 30): UsageSnapshot? {
        if (!hasPermission(context)) return null
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null

        val nowMs = System.currentTimeMillis()
        val today = LocalDate.now(SHANGHAI)
        val startOfDayMs = today.atStartOfDay(SHANGHAI).toInstant().toEpochMilli()
        val recentCutoffMs = nowMs - recentWindowMin * 60_000L

        val events = runCatching { usm.queryEvents(startOfDayMs, nowMs) }.getOrNull() ?: return null
        val event = UsageEvents.Event()

        val activeSince = HashMap<String, Long>()
        val totalMsByPkg = HashMap<String, Long>()
        val recentMsByPkg = HashMap<String, Long>()
        val lastUsedByPkg = HashMap<String, Long>()

        fun addInterval(pkg: String, startMs: Long, endMs: Long) {
            if (endMs <= startMs) return
            val clampedStart = maxOf(startMs, startOfDayMs)
            val clampedEnd = minOf(endMs, nowMs)
            if (clampedEnd <= clampedStart) return
            val dur = clampedEnd - clampedStart
            // Ignore bogus huge single-session jumps > 6h (e.g. missed background event)
            if (dur > 6 * 3600_000L) return
            totalMsByPkg[pkg] = (totalMsByPkg[pkg] ?: 0L) + dur
            lastUsedByPkg[pkg] = maxOf(lastUsedByPkg[pkg] ?: 0L, clampedEnd)

            val rStart = maxOf(clampedStart, recentCutoffMs)
            if (clampedEnd > rStart) {
                recentMsByPkg[pkg] = (recentMsByPkg[pkg] ?: 0L) + (clampedEnd - rStart)
            }
        }

        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            val pkg = event.packageName ?: continue
            val ts = event.timeStamp
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    activeSince[pkg] = ts
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    val start = activeSince.remove(pkg)
                    if (start != null) {
                        addInterval(pkg, start, ts)
                    }
                }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    // Flush all currently foregrounded apps when screen turns off
                    val entries = activeSince.entries.toList()
                    activeSince.clear()
                    for ((p, start) in entries) {
                        addInterval(p, start, ts)
                    }
                }
            }
        }
        // Flush any currently open foreground app up to nowMs
        for ((pkg, start) in activeSince) {
            addInterval(pkg, start, nowMs)
        }

        val pm = context.packageManager
        val ignoredPrefixes = listOf(
            "com.android.systemui",
            "com.android.launcher",
            "com.oppo.launcher",
            "com.oplus.launcher",
            "com.coloros.launcher",
            "com.oneplus.launcher",
            "com.android.settings.intelligence",
            context.packageName
        )

        val items = totalMsByPkg.entries
            .filter { (pkg, ms) ->
                ms >= 60_000L && ignoredPrefixes.none { pkg == it || pkg.startsWith("$it.") }
            }
            .map { (pkg, ms) ->
                val label = resolveLabel(pm, pkg)
                val recentMs = recentMsByPkg[pkg] ?: 0L
                val lastTs = lastUsedByPkg[pkg] ?: 0L
                AppUsageItem(
                    packageName = pkg,
                    label = label,
                    totalMinutes = ((ms + 30_000L) / 60_000L).toInt().coerceAtLeast(1),
                    recentMinutes = ((recentMs + 30_000L) / 60_000L).toInt(),
                    lastUsedAt = if (lastTs > 0L) ISO_FMT.format(Instant.ofEpochMilli(lastTs)) else ""
                )
            }
            .sortedWith(compareByDescending<AppUsageItem> { it.totalMinutes }.thenByDescending { it.recentMinutes })
            .take(20)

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
