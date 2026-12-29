package com.halna.voicediary.recording

import android.content.Context
import android.os.Process as AndroidProcess
import com.halna.voicediary.data.AppDebugLog
import java.io.File
import java.util.concurrent.TimeUnit

data class RootWatchdogStatus(
    val running: Boolean = false,
    val mode: String = "",
    val scriptVersion: Int = 0,
    val watchdogPid: Int? = null,
    val updatedAtSec: Long = 0L,
    val mainPid: Int? = null,
    val mainOom: String = "",
    val a11yBound: Boolean = false,
    val recordingGuard: Boolean = false,
    val healA11yCount: Int = 0,
    val healRecCount: Int = 0,
    val healReviveCount: Int = 0,
    val whitelistOk: Boolean = false,
    val wdCgroup: String = "",
    val keymonAlive: Boolean = false,
    val keymonDevs: String = "",
    val keymonTriggerCount: Int = 0,
    val lastEvent: String = ""
) {
    fun isFresh(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (!running || updatedAtSec <= 0L) return false
        return (nowSec - updatedAtSec) in -30L..90L
    }
}

data class RootActionResult(
    val success: Boolean,
    val message: String,
    val status: RootWatchdogStatus = RootWatchdogStatus()
)

data class HealthSourceWakeResult(
    val attempted: Boolean = false,
    val woke: Boolean = false,
    val packages: List<String> = emptyList(),
    val thawedCount: Int = 0,
    val jobsTriggered: Int = 0,
    val detail: String = ""
)

/**
 * Root-level external watchdog manager (compatible with Magisk, KernelSU, and APatch).
 *
 * v2 architecture (designed to beat aggressive ColorOS / Oplus Hans / force-stop killing):
 * 1) Escapes the app's cgroup (`/sys/fs/cgroup/uid_<uid>/`) into the root cgroup `/` and sets
 *    its own `oom_score_adj=-1000`, so killing or force-stopping the app NEVER kills the watchdog.
 * 2) Protects the unified single-process `com.halna.voicediary` (main + accessibility, same as
 *    LiTiaoTiao) with `oom_score_adj=-900`, cgroup thaw, Doze whitelist, and AppOps exemptions.
 * 3) Auto-revives `RecordingForegroundService` (mid-recording) OR `KeepAliveService` (standby)
 *    via root `am start-foreground-service` within seconds after being killed, clearing FLAG_STOPPED.
 * 4) Tracks real accessibility binding (`a11y_bound` = `1:<pid>`) + `dumpsys accessibility` so if
 *    AccessibilityService ever gets stuck / crashed ("无法运行") after app revival, it immediately
 *    rebinds ONLY `com.halna.voicediary` while strictly preserving LiTiaoTiao / GKD / other services.
 */
object RootWatchdogManager {

    const val SCRIPT_VERSION = 4
    const val PACKAGE_NAME = "com.halna.voicediary"
    const val A11Y_FULL = "com.halna.voicediary/com.halna.voicediary.recording.VolumeShortcutAccessibilityService"
    const val A11Y_SHORT = "com.halna.voicediary/.recording.VolumeShortcutAccessibilityService"
    const val WATCHDOG_DIR_NAME = "root_watchdog"

    private const val SCRIPT_FILE_NAME = "shengji_watchdog.sh"
    private const val ENABLED_FILE_NAME = "enabled"
    private const val KEEP_ALIVE_FILE_NAME = "keep_alive_enabled"
    private const val FOOTPRINTS_FILE_NAME = "footprints_enabled"
    private const val RECORDING_GUARD_FILE_NAME = "recording_active"
    private const val A11Y_BOUND_FILE_NAME = "a11y_bound"
    private const val LAST_TOGGLE_FILE_NAME = "last_toggle_ts"
    private const val KEYMON_DEVS_FILE_NAME = "keymon_devs"
    private const val KEYMON_COUNT_FILE_NAME = "keymon_count"
    private const val STATUS_FILE_NAME = "status.txt"
    private const val LOG_FILE_NAME = "watchdog.log"

    private val launchLock = Any()

    fun watchdogDir(context: Context): File =
        File(context.applicationContext.filesDir, WATCHDOG_DIR_NAME).apply { mkdirs() }

    fun ensureStateFiles(context: Context): File {
        val dir = watchdogDir(context)
        listOf(
            STATUS_FILE_NAME,
            LOG_FILE_NAME,
            A11Y_BOUND_FILE_NAME,
            LAST_TOGGLE_FILE_NAME,
            KEYMON_DEVS_FILE_NAME,
            KEYMON_COUNT_FILE_NAME
        ).forEach { name ->
            val f = File(dir, name)
            if (!f.exists()) {
                runCatching { f.createNewFile() }
            }
        }
        return dir
    }

    fun writeScript(context: Context): File {
        val dir = ensureStateFiles(context)
        val scriptFile = File(dir, SCRIPT_FILE_NAME)
        scriptFile.writeText(WATCHDOG_SCRIPT, Charsets.UTF_8)
        runCatching { scriptFile.setExecutable(true, false) }
        runCatching { scriptFile.setReadable(true, false) }
        return scriptFile
    }

    fun setEnabledFlag(context: Context, enabled: Boolean) {
        val dir = ensureStateFiles(context)
        runCatching {
            File(dir, ENABLED_FILE_NAME).writeText(if (enabled) "1\n" else "0\n", Charsets.UTF_8)
        }
    }

    fun setKeepAliveFlag(context: Context, keepAliveEnabled: Boolean) {
        val dir = ensureStateFiles(context)
        runCatching {
            File(dir, KEEP_ALIVE_FILE_NAME).writeText(if (keepAliveEnabled) "1\n" else "0\n", Charsets.UTF_8)
        }
    }

    fun setFootprintsFlag(context: Context, footprintsEnabled: Boolean) {
        val dir = ensureStateFiles(context)
        runCatching {
            File(dir, FOOTPRINTS_FILE_NAME).writeText(if (footprintsEnabled) "1\n" else "0\n", Charsets.UTF_8)
        }
    }

    fun markAccessibilityBound(context: Context, bound: Boolean, pid: Int = AndroidProcess.myPid()) {
        val dir = ensureStateFiles(context)
        runCatching {
            val content = if (bound) "1:$pid\n" else "0\n"
            File(dir, A11Y_BOUND_FILE_NAME).writeText(content, Charsets.UTF_8)
        }
    }

    fun markShortcutHandled(context: Context, nowSec: Long = System.currentTimeMillis() / 1000L) {
        val dir = ensureStateFiles(context)
        runCatching {
            File(dir, LAST_TOGGLE_FILE_NAME).writeText("$nowSec\n", Charsets.UTF_8)
        }
    }

    fun markRecordingActive(context: Context) {
        val dir = ensureStateFiles(context)
        val bootId = readKernelBootId()
        runCatching {
            File(dir, RECORDING_GUARD_FILE_NAME).writeText("$bootId\n", Charsets.UTF_8)
        }
    }

    fun clearRecordingActive(context: Context) {
        val dir = watchdogDir(context)
        runCatching {
            File(dir, RECORDING_GUARD_FILE_NAME).delete()
        }
    }

    fun readKernelBootId(): String =
        runCatching { File("/proc/sys/kernel/random/boot_id").readText(Charsets.UTF_8).trim() }
            .getOrDefault("unknown")
            .ifBlank { "unknown" }

    fun readStatus(context: Context): RootWatchdogStatus {
        val statusFile = File(watchdogDir(context), STATUS_FILE_NAME)
        val raw = runCatching {
            if (statusFile.exists()) statusFile.readText(Charsets.UTF_8) else ""
        }.getOrDefault("")
        return parseStatusText(raw)
    }

    fun readLogTail(context: Context, maxLines: Int = 60): String {
        val logFile = File(watchdogDir(context), LOG_FILE_NAME)
        if (!logFile.exists()) return ""
        return runCatching {
            logFile.readLines(Charsets.UTF_8)
                .takeLast(maxLines)
                .joinToString("\n")
                .trim()
        }.getOrDefault("")
    }

    fun parseStatusText(raw: String): RootWatchdogStatus {
        if (raw.isBlank()) return RootWatchdogStatus()
        val map = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                val key = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                map[key] = value
            }
        }
        return RootWatchdogStatus(
            running = map["running"] == "1",
            mode = map["mode"].orEmpty(),
            scriptVersion = map["script_version"]?.toIntOrNull() ?: 0,
            watchdogPid = map["watchdog_pid"]?.toIntOrNull(),
            updatedAtSec = map["updated_at"]?.toLongOrNull() ?: 0L,
            mainPid = map["main_pid"]?.toIntOrNull(),
            mainOom = map["main_oom"].orEmpty(),
            a11yBound = map["a11y_bound"] == "1",
            recordingGuard = map["recording_guard"] == "1",
            healA11yCount = map["heal_a11y_count"]?.toIntOrNull() ?: 0,
            healRecCount = map["heal_rec_count"]?.toIntOrNull() ?: 0,
            healReviveCount = map["heal_revive_count"]?.toIntOrNull() ?: 0,
            whitelistOk = map["whitelist_ok"] == "1",
            wdCgroup = map["wd_cgroup"].orEmpty(),
            keymonAlive = map["keymon_alive"] == "1",
            keymonDevs = map["keymon_devs"].orEmpty(),
            keymonTriggerCount = map["keymon_trigger_count"]?.toIntOrNull() ?: 0,
            lastEvent = map["last_event"].orEmpty()
        )
    }

    fun hasRootAccess(): Boolean {
        val res = runSuCommand("id", timeoutSec = 6)
        return res.exitCode == 0 && res.stdout.contains("uid=0")
    }

    fun enableAndStart(context: Context, forceReplace: Boolean = true): RootActionResult = synchronized(launchLock) {
        val appCtx = context.applicationContext
        val scriptFile = writeScript(appCtx)
        setEnabledFlag(appCtx, true)

        if (!hasRootAccess()) {
            AppDebugLog.w("ROOT_WD", "未获取到 Root 权限（su 拒绝或未安装）")
            return@synchronized RootActionResult(
                success = false,
                message = "未获取到 Root 权限，请在 Magisk / KernelSU / APatch 中授予「声记」超级用户权限",
                status = readStatus(appCtx)
            )
        }

        val current = readStatus(appCtx)
        if (!forceReplace && current.isFresh() && current.scriptVersion >= SCRIPT_VERSION) {
            return@synchronized RootActionResult(
                success = true,
                message = "Root 保活守护已在运行（${if (current.mode == "module") "模块模式" else "独立进程模式"}）",
                status = current
            )
        }

        val scriptPath = scriptFile.absolutePath
        val dataDir = watchdogDir(appCtx).absolutePath
        val replaceFlag = if (forceReplace) "--replace" else ""
        val launchCmd = buildString {
            append("chmod 755 ").append(shellQuote(scriptPath)).append(" && ")
            // Double-fork + setsid so PPID becomes 1 (init); script itself escapes app cgroup immediately
            append("( ( setsid /system/bin/sh ")
                .append(shellQuote(scriptPath))
                .append(" --mode app --data-dir ")
                .append(shellQuote(dataDir))
                .append(" ")
                .append(replaceFlag)
                .append(" </dev/null >/dev/null 2>&1 & ) & )")
        }

        val launchRes = runSuCommand(launchCmd, timeoutSec = 8)
        if (launchRes.exitCode != 0) {
            AppDebugLog.w("ROOT_WD", "启动 Root 守护失败: exit=${launchRes.exitCode}", launchRes.stderr)
            return@synchronized RootActionResult(
                success = false,
                message = "启动 Root 守护失败（exit=${launchRes.exitCode}）",
                status = readStatus(appCtx)
            )
        }

        // Wait briefly for the first status heartbeat written by the watchdog
        val deadline = System.currentTimeMillis() + 4500L
        var status = readStatus(appCtx)
        while ((!status.isFresh() || status.scriptVersion < SCRIPT_VERSION) && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(250L) }
            status = readStatus(appCtx)
        }

        AppDebugLog.i(
            "ROOT_WD",
            "Root 强力保活守护 v$SCRIPT_VERSION 已启动",
            "mode=${status.mode}, wdPid=${status.watchdogPid}, cg=${status.wdCgroup}, mainPid=${status.mainPid}, a11yBound=${status.a11yBound}"
        )
        return@synchronized RootActionResult(
            success = true,
            message = if (status.isFresh()) {
                "Root 强力保活已启动（OOM ${status.mainOom.ifBlank { "-900" }} · 无障碍${if (status.a11yBound) "已绑定" else "重连中"}）"
            } else {
                "Root 守护启动命令已执行，请稍候点击刷新查看状态"
            },
            status = status
        )
    }

    fun disableAndStop(context: Context): RootActionResult {
        val appCtx = context.applicationContext
        setEnabledFlag(appCtx, false)
        val scriptFile = writeScript(appCtx)
        val dataDir = watchdogDir(appCtx).absolutePath
        val stopCmd = "/system/bin/sh ${shellQuote(scriptFile.absolutePath)} --stop --data-dir ${shellQuote(dataDir)}"
        runSuCommand(stopCmd, timeoutSec = 6)
        AppDebugLog.i("ROOT_WD", "Root 强力保活守护已关闭")
        return RootActionResult(
            success = true,
            message = "Root 保活守护已停止",
            status = readStatus(appCtx)
        )
    }

    fun runOneShotHeal(context: Context): RootActionResult {
        val appCtx = context.applicationContext
        val scriptFile = writeScript(appCtx)
        if (!hasRootAccess()) {
            return RootActionResult(
                success = false,
                message = "未获取到 Root 权限，无法执行强力加固",
                status = readStatus(appCtx)
            )
        }
        val dataDir = watchdogDir(appCtx).absolutePath
        val cmd = "chmod 755 ${shellQuote(scriptFile.absolutePath)} && " +
            "/system/bin/sh ${shellQuote(scriptFile.absolutePath)} --once --data-dir ${shellQuote(dataDir)}"
        val res = runSuCommand(cmd, timeoutSec = 14)
        val status = readStatus(appCtx)
        return if (res.exitCode == 0) {
            AppDebugLog.i("ROOT_WD", "已执行一次 Root 强力加固与无障碍自检", status.lastEvent)
            RootActionResult(
                success = true,
                message = "加固完成：OOM ${status.mainOom.ifBlank { "-900" }} · 无障碍${if (status.a11yBound) "已正常绑定" else "已触发重连"}",
                status = status
            )
        } else {
            AppDebugLog.w("ROOT_WD", "单次 Root 加固失败: exit=${res.exitCode}", res.stderr)
            RootActionResult(
                success = false,
                message = "加固执行失败（exit=${res.exitCode}）",
                status = status
            )
        }
    }

    /**
     * Non-intrusive startup check: if the user enabled Root Keep-Alive and the external watchdog
     * is NOT currently alive or is running an older script version, silently start/upgrade it via `su`.
     * Never invokes `su` when the daemon is already alive and up-to-date!
     */
    fun ensureStartedIfEnabled(context: Context, enabled: Boolean) {
        if (!enabled) return
        val appCtx = context.applicationContext
        synchronized(launchLock) {
            ensureStateFiles(appCtx)
            setEnabledFlag(appCtx, true)
            val current = readStatus(appCtx)
            if (current.isFresh() && current.scriptVersion >= SCRIPT_VERSION) {
                return
            }
            enableAndStart(appCtx, forceReplace = true)
        }
    }

    private data class SuResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

    private val VALID_PKG_REGEX = Regex("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$")

    @Volatile
    private var lastHealthWakeElapsedMs: Long = 0L

    /**
     * Silently unfreezes the upstream health app (e.g. OPPO Health `com.heytap.health` and any
     * detected Health Connect writer package), grants a brief Doze temp-whitelist, and kicks
     * pending JobScheduler sync jobs via Root — without ever launching an Activity or waking UI.
     */
    fun wakeHealthSourceSilently(
        context: Context,
        originPackage: String = "",
        cooldownMs: Long = 300_000L
    ): HealthSourceWakeResult {
        val nowElapsed = android.os.SystemClock.elapsedRealtime()
        val prev = lastHealthWakeElapsedMs
        if (prev > 0L && nowElapsed - prev < cooldownMs) {
            return HealthSourceWakeResult(
                attempted = false,
                woke = false,
                detail = "cooldown"
            )
        }

        val candidates = buildList {
            val cleanedOrigin = originPackage.trim()
            if (cleanedOrigin.isNotEmpty() && VALID_PKG_REGEX.matches(cleanedOrigin)) {
                add(cleanedOrigin)
            }
            val saved = HealthDataCollector.lastKnownOriginPackage(context).trim()
            if (saved.isNotEmpty() && VALID_PKG_REGEX.matches(saved) && saved !in this) {
                add(saved)
            }
            if (HealthDataCollector.DEFAULT_HEALTH_SOURCE_PACKAGE !in this) {
                add(HealthDataCollector.DEFAULT_HEALTH_SOURCE_PACKAGE)
            }
        }
        if (candidates.isEmpty()) return HealthSourceWakeResult(attempted = false)

        lastHealthWakeElapsedMs = nowElapsed
        val cmd = buildSilentHealthWakeCommand(candidates)
        val res = runSuCommand(cmd, timeoutSec = 7)
        if (res.exitCode != 0) {
            AppDebugLog.w("LIFE", "Root 静默唤醒健康源失败 (exit=${res.exitCode})", res.stderr)
            return HealthSourceWakeResult(
                attempted = true,
                woke = false,
                packages = candidates,
                detail = "su_exit_${res.exitCode}"
            )
        }

        val parsed = parseHealthWakeOutput(res.stdout, candidates)
        AppDebugLog.i(
            "LIFE",
            "Root 静默唤醒健康源 (${parsed.packages.joinToString(",")})",
            "thawed=${parsed.thawedCount}, jobs=${parsed.jobsTriggered}, ${parsed.detail}"
        )
        return parsed
    }

    internal fun buildSilentHealthWakeCommand(packages: List<String>): String {
        val safePkgs = packages.filter { VALID_PKG_REGEX.matches(it) }
        val pkgList = safePkgs.joinToString(" ")
        return """
            PKGS="$pkgList"
            THAWED=0
            JOBS_RUN=0
            ALIVE_PKGS=""
            JOB_IDS=""
            FOUND_PKGS=""
            JOB_DUMP=$(dumpsys jobscheduler 2>/dev/null || true)

            for pkg in ${'$'}PKGS; do
                pm path "${'$'}pkg" >/dev/null 2>&1 || continue
                if [ -z "${'$'}FOUND_PKGS" ]; then FOUND_PKGS="${'$'}pkg"; else FOUND_PKGS="${'$'}FOUND_PKGS,${'$'}pkg"; fi

                # 1) Check live PIDs & thaw cgroup v2 freezer if frozen by ColorOS Hans
                pids=$(pidof "${'$'}pkg" 2>/dev/null || true)
                if [ -n "${'$'}pids" ]; then
                    if [ -z "${'$'}ALIVE_PKGS" ]; then ALIVE_PKGS="${'$'}pkg"; else ALIVE_PKGS="${'$'}ALIVE_PKGS,${'$'}pkg"; fi
                fi
                for pid in ${'$'}pids; do
                    [ -r "/proc/${'$'}pid/cgroup" ] || continue
                    cg_rel=$(sed -n 's/^0:://p' "/proc/${'$'}pid/cgroup" 2>/dev/null | head -n 1)
                    if [ -n "${'$'}cg_rel" ]; then
                        ff="/sys/fs/cgroup${'$'}cg_rel/cgroup.freeze"
                        if [ -f "${'$'}ff" ] && [ "$(cat "${'$'}ff" 2>/dev/null)" = "1" ]; then
                            echo 0 > "${'$'}ff" 2>/dev/null && THAWED=$((THAWED + 1)) || true
                        fi
                        parent_cg=$(dirname "${'$'}cg_rel" 2>/dev/null)
                        if [ -n "${'$'}parent_cg" ] && [ "${'$'}parent_cg" != "/" ] && [ "${'$'}parent_cg" != "." ]; then
                            pff="/sys/fs/cgroup${'$'}parent_cg/cgroup.freeze"
                            if [ -f "${'$'}pff" ] && [ "$(cat "${'$'}pff" 2>/dev/null)" = "1" ]; then
                                echo 0 > "${'$'}pff" 2>/dev/null && THAWED=$((THAWED + 1)) || true
                            fi
                        fi
                    fi
                done

                # 2) Whitelist & lift standby / Doze restriction so background sync can write Health Connect
                dumpsys deviceidle whitelist +"${'$'}pkg" >/dev/null 2>&1 || true
                cmd appops set "${'$'}pkg" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
                cmd appops set "${'$'}pkg" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
                am set-standby-bucket "${'$'}pkg" active >/dev/null 2>&1 || true
                cmd activity set-inactive "${'$'}pkg" false >/dev/null 2>&1 || true
                dumpsys deviceidle tempwhitelist -d 30000 "${'$'}pkg" >/dev/null 2>&1 || true

                # 3) Kick pending positive-ID JobScheduler jobs for this package (up to 4, prioritizing sync/work jobs)
                pref_ids=""
                other_ids=""
                echo "${'$'}JOB_DUMP" | grep -F "JOB #" | grep -F "${'$'}pkg/" | while IFS= read -r line; do
                    rest="${'$'}{line#*JOB #}"
                    id_part="${'$'}{rest#*/}"
                    jid="${'$'}{id_part%%:*}"
                    case "${'$'}jid" in
                        ""|*[!0-9]*) continue ;;
                    esac
                    case "${'$'}line" in
                        *SystemJobService*|*sync*|*Sync*|*health*|*Health*|*connect*|*Connect*|*watch*|*Watch*|*ble*|*Ble*|*upload*|*Upload*)
                            echo "P ${'$'}jid"
                            ;;
                        *)
                            echo "O ${'$'}jid"
                            ;;
                    esac
                done > /data/local/tmp/shengji_hwake_jobs.tmp 2>/dev/null || true

                ran_for_pkg=0
                for tag in P O; do
                    [ "${'$'}ran_for_pkg" -ge 4 ] && break
                    while read -r kind jid; do
                        [ "${'$'}kind" = "${'$'}tag" ] || continue
                        [ "${'$'}ran_for_pkg" -ge 4 ] && break
                        case " ${'$'}JOB_IDS " in
                            *" ${'$'}pkg:${'$'}jid "*) continue ;;
                        esac
                        if cmd jobscheduler run -f -u 0 "${'$'}pkg" "${'$'}jid" >/dev/null 2>&1 || cmd jobscheduler run -f "${'$'}pkg" "${'$'}jid" >/dev/null 2>&1; then
                            JOBS_RUN=$((JOBS_RUN + 1))
                            ran_for_pkg=$((ran_for_pkg + 1))
                            JOB_IDS="${'$'}JOB_IDS ${'$'}pkg:${'$'}jid"
                        fi
                    done < /data/local/tmp/shengji_hwake_jobs.tmp
                done
                rm -f /data/local/tmp/shengji_hwake_jobs.tmp 2>/dev/null || true
            done
            echo "FOUND_PKGS=${'$'}FOUND_PKGS"
            echo "ALIVE_PKGS=${'$'}ALIVE_PKGS"
            echo "THAWED=${'$'}THAWED"
            echo "JOBS_RUN=${'$'}JOBS_RUN"
            echo "JOB_IDS=${'$'}JOB_IDS"
        """.trimIndent()
    }

    internal fun parseHealthWakeOutput(stdout: String, fallbackPackages: List<String>): HealthSourceWakeResult {
        val map = mutableMapOf<String, String>()
        stdout.lineSequence().forEach { line ->
            val idx = line.indexOf('=')
            if (idx > 0) {
                map[line.substring(0, idx).trim()] = line.substring(idx + 1).trim()
            }
        }
        val found = map["FOUND_PKGS"].orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val alive = map["ALIVE_PKGS"].orEmpty().trim()
        val thawed = map["THAWED"]?.toIntOrNull() ?: 0
        val jobs = map["JOBS_RUN"]?.toIntOrNull() ?: 0
        val jobIds = map["JOB_IDS"].orEmpty()
        val woke = found.isNotEmpty() && (thawed > 0 || jobs > 0)
        val aliveTag = if (alive.isNotEmpty()) "alive=$alive" else "alive=none"
        val jobTag = if (jobIds.isNotBlank()) "ids=$jobIds" else "no_pending_jobs"
        return HealthSourceWakeResult(
            attempted = true,
            woke = woke,
            packages = found.ifEmpty { fallbackPackages },
            thawedCount = thawed,
            jobsTriggered = jobs,
            detail = "$aliveTag, $jobTag"
        )
    }

    private fun runSuCommand(command: String, timeoutSec: Long): SuResult {
        var proc: Process? = null
        return try {
            proc = ProcessBuilder("su", "-c", command).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outThread = Thread {
                runCatching {
                    proc.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        outBuf.append(r.readText())
                    }
                }
            }
            val errThread = Thread {
                runCatching {
                    proc.errorStream.bufferedReader(Charsets.UTF_8).use { r ->
                        errBuf.append(r.readText())
                    }
                }
            }
            outThread.start()
            errThread.start()
            val finished = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                proc.destroyForcibly()
                return SuResult(-2, outBuf.toString(), "timeout after ${timeoutSec}s")
            }
            outThread.join(1000)
            errThread.join(1000)
            SuResult(proc.exitValue(), outBuf.toString().trim(), errBuf.toString().trim())
        } catch (e: Exception) {
            SuResult(-1, "", e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { proc?.destroy() }
        }
    }

    private fun shellQuote(s: String): String = "'${s.replace("'", "'\"'\"'")}'"

    /**
     * Embedded POSIX watchdog script v4 (Android /system/bin/sh + toybox compatible).
     * Identical logic to `root-module/shengji_watchdog.sh` for Magisk / KernelSU / APatch.
     */
    val WATCHDOG_SCRIPT: String = """#!/system/bin/sh
# ShengJi (com.halna.voicediary) Root Keep-Alive Watchdog v4
# Compatible with Magisk / KernelSU / APatch and Android /system/bin/sh (mksh + toybox)

SCRIPT_VERSION=4
SELF_SCRIPT="${'$'}0"
PKG="com.halna.voicediary"
REC_SVC="com.halna.voicediary/.recording.RecordingForegroundService"
KEEP_SVC="com.halna.voicediary/.recording.KeepAliveService"
FOOTPRINT_SVC="com.halna.voicediary/.recording.FootprintService"
A11Y_FULL="com.halna.voicediary/com.halna.voicediary.recording.VolumeShortcutAccessibilityService"
A11Y_SHORT="com.halna.voicediary/.recording.VolumeShortcutAccessibilityService"

MODE="app"
DATA_DIR="/data/data/com.halna.voicediary/files/root_watchdog"
PID_FILE="/data/local/tmp/shengji_keepalive.pid"
KEYMON_PID_FILE="/data/local/tmp/shengji_keymon.pid"
KEYMON_CHILDREN_FILE="/data/local/tmp/shengji_keymon_children.pid"
REPLACE=0
ONCE=0
STOP_ONLY=0
KEYMON_ONLY=0

while [ "${'$'}#" -gt 0 ]; do
    case "${'$'}1" in
        --mode)
            MODE="${'$'}2"
            shift 2
            ;;
        --data-dir)
            DATA_DIR="${'$'}2"
            shift 2
            ;;
        --replace)
            REPLACE=1
            shift
            ;;
        --once)
            ONCE=1
            shift
            ;;
        --stop)
            STOP_ONLY=1
            shift
            ;;
        --keymon)
            KEYMON_ONLY=1
            shift
            ;;
        *)
            shift
            ;;
    esac
done

ENABLED_FILE="${'$'}DATA_DIR/enabled"
KEEP_ALIVE_FILE="${'$'}DATA_DIR/keep_alive_enabled"
FOOTPRINTS_FILE="${'$'}DATA_DIR/footprints_enabled"
GUARD_FILE="${'$'}DATA_DIR/recording_active"
A11Y_BOUND_FILE="${'$'}DATA_DIR/a11y_bound"
LAST_TOGGLE_FILE="${'$'}DATA_DIR/last_toggle_ts"
KEYMON_DEVS_FILE="${'$'}DATA_DIR/keymon_devs"
KEYMON_COUNT_FILE="${'$'}DATA_DIR/keymon_count"
STATUS_FILE="${'$'}DATA_DIR/status.txt"
LOG_FILE="${'$'}DATA_DIR/watchdog.log"

HEAL_A11Y_COUNT=0
HEAL_REC_COUNT=0
HEAL_REVIVE_COUNT=0
WHITELIST_OK=0
LAST_EVENT="watchdog_started"
REC_SVC_MISS_STREAK=0
LAST_A11Y_HEAL_TS=0
LAST_REC_HEAL_TS=0
LAST_REVIVE_TS=0
LAST_FP_HEAL_TS=0
LAST_KEYMON_START_TS=0
LOOP_COUNT=0

escape_app_cgroup() {
    # CRITICAL on KernelSU / APatch / Android 12-17 cgroup v2:
    # Migrate this watchdog OUT of /sys/fs/cgroup/uid_<app_uid>/pid_<pid>/ into root cgroup
    # so `am force-stop` or ColorOS `killProcessGroup` NEVER kills the watchdog with the app!
    for cg in \
        /sys/fs/cgroup/cgroup.procs \
        /acct/cgroup.procs \
        /dev/cpuctl/cgroup.procs \
        /dev/cpuset/cgroup.procs \
        /dev/stune/cgroup.procs \
        /dev/blkio/cgroup.procs \
        /dev/memcg/cgroup.procs \
        /dev/freezer/cgroup.procs \
        /sys/fs/cgroup/freezer/cgroup.procs
    do
        [ -w "${'$'}cg" ] && echo "${'$'}$" > "${'$'}cg" 2>/dev/null || true
    done
    [ -w "/proc/${'$'}$/oom_score_adj" ] && echo -1000 > "/proc/${'$'}$/oom_score_adj" 2>/dev/null || true
}

read_self_cgroup() {
    if [ -r "/proc/${'$'}$/cgroup" ]; then
        cg=$(sed -n 's/^0:://p' "/proc/${'$'}$/cgroup" 2>/dev/null | head -n 1)
        [ -n "${'$'}cg" ] && echo "${'$'}cg" || echo "/"
    else
        echo ""
    fi
}

is_watchdog_pid_alive() {
    p="${'$'}1"
    [ -n "${'$'}p" ] || return 1
    [ -d "/proc/${'$'}p" ] || return 1
    [ -r "/proc/${'$'}p/cmdline" ] || return 1
    cmd=$(tr '\0' ' ' < "/proc/${'$'}p/cmdline" 2>/dev/null)
    case "${'$'}cmd" in
        *shengji_watchdog*) return 0 ;;
        *) return 1 ;;
    esac
}

is_keymon_pid_alive() {
    p="${'$'}1"
    [ -n "${'$'}p" ] || return 1
    [ -d "/proc/${'$'}p" ] || return 1
    [ -r "/proc/${'$'}p/cmdline" ] || return 1
    cmd=$(tr '\0' ' ' < "/proc/${'$'}p/cmdline" 2>/dev/null)
    case "${'$'}cmd" in
        *shengji_watchdog*--keymon*) return 0 ;;
        *) return 1 ;;
    esac
}

stop_existing_keymon() {
    if [ -r "${'$'}KEYMON_CHILDREN_FILE" ]; then
        for cp in $(cat "${'$'}KEYMON_CHILDREN_FILE" 2>/dev/null); do
            cp=$(echo "${'$'}cp" | tr -dc '0-9')
            [ -n "${'$'}cp" ] && kill "${'$'}cp" 2>/dev/null || true
        done
    fi
    if [ -r "${'$'}KEYMON_PID_FILE" ]; then
        old_kp=$(cat "${'$'}KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}old_kp" ] && [ "${'$'}old_kp" != "${'$'}${'$'}" ] && is_keymon_pid_alive "${'$'}old_kp"; then
            kill "${'$'}old_kp" 2>/dev/null || true
            sleep 1
            if is_keymon_pid_alive "${'$'}old_kp"; then
                kill -9 "${'$'}old_kp" 2>/dev/null || true
            fi
        fi
    fi
    rm -f "${'$'}KEYMON_PID_FILE" "${'$'}KEYMON_CHILDREN_FILE" 2>/dev/null || true
}

stop_existing_watchdog() {
    stop_existing_keymon
    if [ -r "${'$'}PID_FILE" ]; then
        old_pid=$(cat "${'$'}PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}old_pid" ] && [ "${'$'}old_pid" != "${'$'}${'$'}" ] && is_watchdog_pid_alive "${'$'}old_pid"; then
            kill "${'$'}old_pid" 2>/dev/null || true
            sleep 1
            if is_watchdog_pid_alive "${'$'}old_pid"; then
                kill -9 "${'$'}old_pid" 2>/dev/null || true
            fi
        fi
    fi
    # Sweep any stale/duplicate daemon instances left by concurrent launches
    for pdir in /proc/[0-9]*; do
        pid="${'$'}{pdir#/proc/}"
        [ "${'$'}pid" = "${'$'}${'$'}" ] && continue
        [ -r "${'$'}pdir/cmdline" ] || continue
        cmd=$(tr '\0' ' ' < "${'$'}pdir/cmdline" 2>/dev/null)
        case "${'$'}cmd" in
            *shengji_watchdog*--once*|*shengji_watchdog*--stop*) continue ;;
            *shengji_watchdog*)
                kill "${'$'}pid" 2>/dev/null || true
                ;;
        esac
    done
    rm -f "${'$'}PID_FILE" 2>/dev/null || true
}

ensure_data_dir() {
    [ -d "${'$'}DATA_DIR" ] || mkdir -p "${'$'}DATA_DIR" 2>/dev/null || true
}

log_event() {
    msg="${'$'}1"
    LAST_EVENT="${'$'}msg"
    ts=$(date '+%m-%d %H:%M:%S' 2>/dev/null || echo "00-00 00:00:00")
    ensure_data_dir
    if [ -f "${'$'}LOG_FILE" ]; then
        printf '[%s] %s\n' "${'$'}ts" "${'$'}msg" >> "${'$'}LOG_FILE" 2>/dev/null || true
        lines=$(wc -l < "${'$'}LOG_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}lines" ] && [ "${'$'}lines" -gt 180 ]; then
            tail -n 120 "${'$'}LOG_FILE" > "${'$'}LOG_FILE.trim" 2>/dev/null && \
                cat "${'$'}LOG_FILE.trim" > "${'$'}LOG_FILE" 2>/dev/null
            rm -f "${'$'}LOG_FILE.trim" 2>/dev/null || true
        fi
    else
        printf '[%s] %s\n' "${'$'}ts" "${'$'}msg" > "${'$'}LOG_FILE" 2>/dev/null || true
        chmod 644 "${'$'}LOG_FILE" 2>/dev/null || true
    fi
}

write_status() {
    running="${'$'}1"
    main_pid="${'$'}2"
    main_oom="${'$'}3"
    a11y_bound="${'$'}4"
    rec_guard="${'$'}5"
    reported_pid="${'$'}6"
    [ -n "${'$'}reported_pid" ] || reported_pid="${'$'}$"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")
    self_cg=$(read_self_cgroup)
    km_alive=0
    if [ -r "${'$'}KEYMON_PID_FILE" ]; then
        kp=$(cat "${'$'}KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if is_keymon_pid_alive "${'$'}kp"; then
            km_alive=1
        fi
    fi
    km_devs=""
    [ -r "${'$'}KEYMON_DEVS_FILE" ] && km_devs=$(cat "${'$'}KEYMON_DEVS_FILE" 2>/dev/null | tr -d '\r\n')
    km_cnt=$(cat "${'$'}KEYMON_COUNT_FILE" 2>/dev/null | tr -dc '0-9')
    [ -n "${'$'}km_cnt" ] || km_cnt=0
    ensure_data_dir
    if [ ! -f "${'$'}STATUS_FILE" ]; then
        touch "${'$'}STATUS_FILE" 2>/dev/null || true
        chmod 644 "${'$'}STATUS_FILE" 2>/dev/null || true
    fi
    # Truncate in-place (>) so app-owned inode & SELinux MCS context stay readable by the app!
    cat <<EOF > "${'$'}STATUS_FILE" 2>/dev/null || true
running=${'$'}running
mode=${'$'}MODE
script_version=${'$'}SCRIPT_VERSION
watchdog_pid=${'$'}reported_pid
updated_at=${'$'}now_ts
main_pid=${'$'}main_pid
main_oom=${'$'}main_oom
a11y_bound=${'$'}a11y_bound
recording_guard=${'$'}rec_guard
heal_a11y_count=${'$'}HEAL_A11Y_COUNT
heal_rec_count=${'$'}HEAL_REC_COUNT
heal_revive_count=${'$'}HEAL_REVIVE_COUNT
whitelist_ok=${'$'}WHITELIST_OK
wd_cgroup=${'$'}self_cg
keymon_alive=${'$'}km_alive
keymon_devs=${'$'}km_devs
keymon_trigger_count=${'$'}km_cnt
last_event=${'$'}LAST_EVENT
EOF
}

get_proc_pid() {
    target="${'$'}1"
    for p in $(pidof "${'$'}target" 2>/dev/null); do
        [ -r "/proc/${'$'}p/cmdline" ] || continue
        cmd=$(tr '\0' '\n' < "/proc/${'$'}p/cmdline" 2>/dev/null | head -n 1)
        if [ "${'$'}cmd" = "${'$'}target" ]; then
            echo "${'$'}p"
            return 0
        fi
    done
    ps -A -o PID,ARGS 2>/dev/null | while read -r pid arg1 rest; do
        if [ "${'$'}arg1" = "${'$'}target" ] && [ -z "${'$'}rest" ]; then
            echo "${'$'}pid"
            break
        fi
    done
}

protect_pid() {
    pid="${'$'}1"
    [ -n "${'$'}pid" ] || return 0
    [ -d "/proc/${'$'}pid" ] || return 0

    if [ -w "/proc/${'$'}pid/oom_score_adj" ]; then
        cur_oom=$(cat "/proc/${'$'}pid/oom_score_adj" 2>/dev/null)
        if [ "${'$'}cur_oom" != "-900" ]; then
            echo -900 > "/proc/${'$'}pid/oom_score_adj" 2>/dev/null || true
        fi
    fi

    # Unfreeze cgroup v2 if frozen by AOSP cached-app freezer or ColorOS Hans
    if [ -r "/proc/${'$'}pid/cgroup" ]; then
        cg_rel=$(sed -n 's/^0:://p' "/proc/${'$'}pid/cgroup" 2>/dev/null | head -n 1)
        if [ -n "${'$'}cg_rel" ]; then
            freeze_file="/sys/fs/cgroup${'$'}cg_rel/cgroup.freeze"
            if [ -f "${'$'}freeze_file" ]; then
                fstate=$(cat "${'$'}freeze_file" 2>/dev/null)
                if [ "${'$'}fstate" = "1" ]; then
                    echo 0 > "${'$'}freeze_file" 2>/dev/null || true
                    log_event "[THAW] 解除 PID ${'$'}pid cgroup 冻结"
                fi
            fi
            parent_cg=$(dirname "${'$'}cg_rel" 2>/dev/null)
            if [ -n "${'$'}parent_cg" ] && [ "${'$'}parent_cg" != "/" ] && [ "${'$'}parent_cg" != "." ]; then
                pfreeze="/sys/fs/cgroup${'$'}parent_cg/cgroup.freeze"
                if [ -f "${'$'}pfreeze" ]; then
                    pfstate=$(cat "${'$'}pfreeze" 2>/dev/null)
                    if [ "${'$'}pfstate" = "1" ]; then
                        echo 0 > "${'$'}pfreeze" 2>/dev/null || true
                        log_event "[THAW] 解除 UID cgroup 冻结"
                    fi
                fi
            fi
        fi
        # Legacy cgroup v1 freezer
        v1_rel=$(sed -n 's/^[0-9]*:freezer://p' "/proc/${'$'}pid/cgroup" 2>/dev/null | head -n 1)
        if [ -n "${'$'}v1_rel" ]; then
            for base in /sys/fs/cgroup/freezer /dev/freezer; do
                v1_file="${'$'}base${'$'}v1_rel/freezer.state"
                if [ -f "${'$'}v1_file" ]; then
                    v1s=$(cat "${'$'}v1_file" 2>/dev/null)
                    if [ "${'$'}v1s" = "FROZEN" ] || [ "${'$'}v1s" = "FREEZING" ]; then
                        echo THAWED > "${'$'}v1_file" 2>/dev/null || true
                        log_event "[THAW] 解除 PID ${'$'}pid v1 freezer 冻结"
                    fi
                fi
            done
        fi
    fi
}

read_oom() {
    pid="${'$'}1"
    if [ -n "${'$'}pid" ] && [ -r "/proc/${'$'}pid/oom_score_adj" ]; then
        cat "/proc/${'$'}pid/oom_score_adj" 2>/dev/null
    else
        echo ""
    fi
}

apply_system_whitelists() {
    ok=0
    if dumpsys deviceidle whitelist +"${'$'}PKG" >/dev/null 2>&1; then
        ok=1
    fi
    cmd appops set "${'$'}PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" RECORD_AUDIO allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" SYSTEM_EXEMPT_FROM_SUSPENSION allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" SYSTEM_EXEMPT_FROM_HIBERNATION allow >/dev/null 2>&1 || true
    cmd appops set "${'$'}PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow >/dev/null 2>&1 || true
    am set-standby-bucket "${'$'}PKG" active >/dev/null 2>&1 || true
    cmd activity set-inactive "${'$'}PKG" false >/dev/null 2>&1 || true
    WHITELIST_OK="${'$'}ok"
}

has_our_a11y() {
    case ":${'$'}1:" in
        *":${'$'}A11Y_FULL:"*|*":${'$'}A11Y_SHORT:"*) return 0 ;;
        *) return 1 ;;
    esac
}

strip_our_a11y() {
    out=""
    old_ifs="${'$'}IFS"
    IFS=":"
    for item in ${'$'}1; do
        [ -z "${'$'}item" ] && continue
        [ "${'$'}item" = "null" ] && continue
        if [ "${'$'}item" = "${'$'}A11Y_FULL" ] || [ "${'$'}item" = "${'$'}A11Y_SHORT" ]; then
            continue
        fi
        if [ -z "${'$'}out" ]; then
            out="${'$'}item"
        else
            out="${'$'}out:${'$'}item"
        fi
    done
    IFS="${'$'}old_ifs"
    echo "${'$'}out"
}

is_a11y_truly_bound() {
    main_pid="${'$'}1"
    [ -n "${'$'}main_pid" ] || return 1
    [ -r "${'$'}A11Y_BOUND_FILE" ] || return 1
    val=$(cat "${'$'}A11Y_BOUND_FILE" 2>/dev/null | tr -d '\r\n ')
    if [ "${'$'}val" != "1:${'$'}main_pid" ]; then
        return 1
    fi
    # Cross-check dumpsys accessibility crashedServices line just in case
    crashed=$(dumpsys accessibility 2>/dev/null | grep -i "crashed" | grep -F "${'$'}PKG" | head -n 1)
    if [ -n "${'$'}crashed" ]; then
        return 1
    fi
    return 0
}

want_keep_alive_revive() {
    if [ -r "${'$'}KEEP_ALIVE_FILE" ]; then
        v=$(cat "${'$'}KEEP_ALIVE_FILE" 2>/dev/null | tr -dc '01')
        [ "${'$'}v" = "0" ] && return 1
    fi
    return 0
}

want_footprints_revive() {
    if [ -r "${'$'}FOOTPRINTS_FILE" ]; then
        v=$(cat "${'$'}FOOTPRINTS_FILE" 2>/dev/null | tr -dc '01')
        [ "${'$'}v" = "1" ] && return 0
    fi
    return 1
}

check_recording_guard() {
    if [ ! -f "${'$'}GUARD_FILE" ]; then
        echo "0"
        return 0
    fi
    cur_boot=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r\n ')
    saved_boot=$(cat "${'$'}GUARD_FILE" 2>/dev/null | tr -d '\r\n ')
    if [ -n "${'$'}cur_boot" ] && [ -n "${'$'}saved_boot" ] && [ "${'$'}cur_boot" != "${'$'}saved_boot" ]; then
        rm -f "${'$'}GUARD_FILE" 2>/dev/null || true
        log_event "[GUARD] 清理上次重启遗留的录音状态标记"
        echo "0"
        return 0
    fi
    echo "1"
}

revive_process_if_needed() {
    main_pid="${'$'}1"
    rec_guard="${'$'}2"
    force_heal="${'$'}3"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")

    # 1) Recording mid-session kill recovery (highest priority!)
    if [ "${'$'}rec_guard" = "1" ]; then
        need_rec=0
        if [ -z "${'$'}main_pid" ]; then
            need_rec=1
        else
            svc_dump=$(dumpsys activity services "${'$'}REC_SVC" 2>/dev/null)
            case "${'$'}svc_dump" in
                *"app=ProcessRecord"*)
                    REC_SVC_MISS_STREAK=0
                    ;;
                *)
                    REC_SVC_MISS_STREAK=$((REC_SVC_MISS_STREAK + 1))
                    if [ "${'$'}force_heal" = "1" ] || [ "${'$'}REC_SVC_MISS_STREAK" -ge 2 ]; then
                        need_rec=1
                    fi
                    ;;
            esac
        fi
        if [ "${'$'}need_rec" = "1" ] && { [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_REC_HEAL_TS)) -ge 10 ]; }; then
            am start-foreground-service -n "${'$'}REC_SVC" -a "com.halna.voicediary.action.RESUME_AFTER_KILL" >/dev/null 2>&1 || true
            LAST_REC_HEAL_TS="${'$'}now_ts"
            REC_SVC_MISS_STREAK=0
            HEAL_REC_COUNT=$((HEAL_REC_COUNT + 1))
            log_event "[RECOVER] 检测到录音中途被杀，已通过 Root 自动拉起续录"
            sleep 2
            new_pid=$(get_proc_pid "${'$'}PKG")
            protect_pid "${'$'}new_pid"
            return 0
        fi
    else
        REC_SVC_MISS_STREAK=0
    fi

    # 2) Standby process auto-revival (like LiTiaoTiao coming right back after being killed!)
    if [ -z "${'$'}main_pid" ] && want_keep_alive_revive; then
        if [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_REVIVE_TS)) -ge 12 ]; then
            # Root start-foreground-service also clears FLAG_STOPPED after a force-stop!
            am start-foreground-service -n "${'$'}KEEP_SVC" -a "com.halna.voicediary.keepalive.START" >/dev/null 2>&1 || true
            LAST_REVIVE_TS="${'$'}now_ts"
            HEAL_REVIVE_COUNT=$((HEAL_REVIVE_COUNT + 1))
            log_event "[REVIVE] 检测到声记被杀，已通过 Root 自动拉活后台"
            sleep 2
            new_pid=$(get_proc_pid "${'$'}PKG")
            protect_pid "${'$'}new_pid"
        fi
    fi

    # 3) Automatic footprint service auto-revival (uid=0 bypasses Android 15+ background location FGS restriction!)
    if want_footprints_revive; then
        if [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_FP_HEAL_TS)) -ge 30 ]; then
            fp_dump=$(dumpsys activity services "${'$'}FOOTPRINT_SVC" 2>/dev/null)
            case "${'$'}fp_dump" in
                *"app=ProcessRecord"*)
                    ;;
                *)
                    am start-foreground-service -n "${'$'}FOOTPRINT_SVC" -a "footprints.start" >/dev/null 2>&1 || true
                    LAST_FP_HEAL_TS="${'$'}now_ts"
                    log_event "[FOOTPRINT] 检测到自动足迹中断，已通过 Root 自动恢复"
                    sleep 1
                    new_pid=$(get_proc_pid "${'$'}PKG")
                    protect_pid "${'$'}new_pid"
                    ;;
            esac
        fi
    fi
}

check_and_heal_a11y() {
    main_pid="${'$'}1"
    force_heal="${'$'}2"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")

    cur=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n')
    a11y_on=$(settings get secure accessibility_enabled 2>/dev/null | tr -d '\r\n')

    if ! has_our_a11y "${'$'}cur" || [ "${'$'}a11y_on" != "1" ]; then
        if [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 20 ]; then
            clean=$(strip_our_a11y "${'$'}cur")
            if [ -n "${'$'}clean" ]; then
                next="${'$'}clean:${'$'}A11Y_FULL"
            else
                next="${'$'}A11Y_FULL"
            fi
            settings put secure enabled_accessibility_services "${'$'}next" >/dev/null 2>&1 || true
            settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
            LAST_A11Y_HEAL_TS="${'$'}now_ts"
            HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
            log_event "[HEAL] 无障碍服务被系统关闭，已自动重新启用"
            sleep 2
        fi
        return 0
    fi

    # Already enabled in settings — verify it is ACTUALLY bound inside the live main process!
    if is_a11y_truly_bound "${'$'}main_pid"; then
        return 0
    fi

    # Brief 2s grace wait in case process literally just revived and onServiceConnected is in flight
    if [ "${'$'}force_heal" != "1" ]; then
        sleep 2
        main_pid=$(get_proc_pid "${'$'}PKG")
        if is_a11y_truly_bound "${'$'}main_pid"; then
            return 0
        fi
    fi

    if [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 20 ]; then
        # Make sure app is un-stopped before toggling accessibility, otherwise AMS refuses to bind
        if [ -z "${'$'}main_pid" ]; then
            am start-foreground-service -n "${'$'}KEEP_SVC" -a "com.halna.voicediary.keepalive.START" >/dev/null 2>&1 || true
            sleep 1
        fi
        # Toggle ONLY our service off then back on (strictly preserving LiTiaoTiao / GKD / others!)
        without=$(strip_our_a11y "${'$'}cur")
        settings put secure enabled_accessibility_services "${'$'}without" >/dev/null 2>&1 || true
        sleep 1
        if [ -n "${'$'}without" ]; then
            restored="${'$'}without:${'$'}A11Y_FULL"
        else
            restored="${'$'}A11Y_FULL"
        fi
        settings put secure enabled_accessibility_services "${'$'}restored" >/dev/null 2>&1 || true
        settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
        LAST_A11Y_HEAL_TS="${'$'}now_ts"
        HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
        sleep 2
        main_pid=$(get_proc_pid "${'$'}PKG")
        protect_pid "${'$'}main_pid"
        if is_a11y_truly_bound "${'$'}main_pid"; then
            log_event "[HEAL] 检测到无障碍卡死/未绑定，已自动重连恢复正常"
        else
            log_event "[HEAL] 已触发无障碍重连（等待系统回调绑定）"
        fi
    fi
}

is_screen_on() {
    pw=$(dumpsys power 2>/dev/null | grep -E "mWakefulness=|Display Power: state=" | head -n 2)
    case "${'$'}pw" in
        *"Asleep"*|*"Dozing"*|*"state=OFF"*|*"state=DOZE"*) return 1 ;;
        *"Awake"*|*"state=ON"*) return 0 ;;
        *) return 0 ;;
    esac
}

parse_volume_key_devices() {
    # Reads `getevent -p` output on stdin; prints matching /dev/input/event* paths (up to 4).
    # Excludes touchscreens (ABS_MT_POSITION_X/Y 0035/0036) & noisy virtual/sensor devices.
    strict="${'$'}1"
    cur_dev=""
    cur_name=""
    cur_sec=""
    has_vol=0
    has_mt=0
    count=0

    while IFS= read -r line; do
        case "${'$'}line" in
            "add device "*)
                if [ -n "${'$'}cur_dev" ] && [ "${'$'}has_vol" = "1" ] && [ "${'$'}has_mt" = "0" ]; then
                    skip=0
                    if [ "${'$'}strict" != "0" ]; then
                        case "${'$'}cur_name" in
                            *touch*|*TOUCH*|*Touch*|*finger*|*Finger*|*sensor*|*Sensor*|*uinput*|*virtual*) skip=1 ;;
                        esac
                    fi
                    if [ "${'$'}skip" = "0" ] && [ "${'$'}count" -lt 4 ]; then
                        echo "${'$'}cur_dev"
                        count=$((count + 1))
                    fi
                fi
                cur_dev="${'$'}{line#*: }"
                cur_dev="${'$'}{cur_dev%% *}"
                cur_name=""
                cur_sec=""
                has_vol=0
                has_mt=0
                ;;
            *"name:"*)
                cur_name="${'$'}line"
                ;;
            *"KEY (0001):"*)
                cur_sec="KEY"
                case " ${'$'}line " in
                    *" 0072 "*|*" 0072* "*|*" 0073 "*|*" 0073* "*) has_vol=1 ;;
                esac
                ;;
            *"ABS (0003):"*)
                cur_sec="ABS"
                case " ${'$'}line " in
                    *" 0035 "*|*" 0036 "*) has_mt=1 ;;
                esac
                ;;
            *"events:"*|*"input props:"*|*"REL ("*|*"MSC ("*|*"SW ("*|*"LED ("*|*"SND ("*|*"REP ("*|*"FF ("*)
                cur_sec=""
                ;;
            *)
                if [ "${'$'}cur_sec" = "KEY" ]; then
                    case " ${'$'}line " in
                        *" 0072 "*|*" 0072* "*|*" 0073 "*|*" 0073* "*) has_vol=1 ;;
                    esac
                elif [ "${'$'}cur_sec" = "ABS" ]; then
                    case " ${'$'}line " in
                        *" 0035 "*|*" 0036 "*) has_mt=1 ;;
                    esac
                fi
                ;;
        esac
    done

    if [ -n "${'$'}cur_dev" ] && [ "${'$'}has_vol" = "1" ] && [ "${'$'}has_mt" = "0" ]; then
        skip=0
        if [ "${'$'}strict" != "0" ]; then
            case "${'$'}cur_name" in
                *touch*|*TOUCH*|*Touch*|*finger*|*Finger*|*sensor*|*Sensor*|*uinput*|*virtual*) skip=1 ;;
            esac
        fi
        if [ "${'$'}skip" = "0" ] && [ "${'$'}count" -lt 4 ]; then
            echo "${'$'}cur_dev"
        fi
    fi
}

discover_volume_key_devices() {
    dump=$(getevent -p 2>/dev/null)
    [ -n "${'$'}dump" ] || return 0
    devs=$(printf '%s\n' "${'$'}dump" | parse_volume_key_devices 1)
    if [ -z "${'$'}devs" ]; then
        devs=$(printf '%s\n' "${'$'}dump" | parse_volume_key_devices 0)
    fi
    printf '%s\n' "${'$'}devs"
}

trigger_volume_combo() {
    if [ -f "${'$'}ENABLED_FILE" ]; then
        en=$(cat "${'$'}ENABLED_FILE" 2>/dev/null | tr -dc '01')
        [ "${'$'}en" = "0" ] && return 0
    fi

    now_epoch=$(date '+%s' 2>/dev/null || echo "0")
    main_pid=$(get_proc_pid "${'$'}PKG")

    if is_screen_on && is_a11y_truly_bound "${'$'}main_pid"; then
        # Screen is ON and AccessibilityService is bound: let it handle & consume the key first.
        # If it did not handle within 0.35s (e.g. lockscreen / OEM shield), fall back to Root trigger.
        sleep 0.35 2>/dev/null || sleep 1
        after_ts=$(cat "${'$'}LAST_TOGGLE_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}after_ts" ] && [ "${'$'}now_epoch" -gt 0 ]; then
            gap=$((after_ts - now_epoch))
            if [ "${'$'}gap" -ge -2 ] && [ "${'$'}gap" -le 2 ]; then
                return 0
            fi
        fi
        reason="亮屏兜底"
    else
        reason="息屏直达"
    fi

    # Immediately unfreeze app cgroup so ColorOS Hans cannot delay or drop the service start!
    main_pid=$(get_proc_pid "${'$'}PKG")
    protect_pid "${'$'}main_pid"

    cnt=$(cat "${'$'}KEYMON_COUNT_FILE" 2>/dev/null | tr -dc '0-9')
    [ -n "${'$'}cnt" ] || cnt=0
    if [ ! -f "${'$'}KEYMON_COUNT_FILE" ]; then
        touch "${'$'}KEYMON_COUNT_FILE" 2>/dev/null || true
        chmod 644 "${'$'}KEYMON_COUNT_FILE" 2>/dev/null || true
    fi
    echo "$((cnt + 1))" > "${'$'}KEYMON_COUNT_FILE" 2>/dev/null || true

    am start-foreground-service \
        -n "${'$'}REC_SVC" \
        -a "com.halna.voicediary.action.TOGGLE" \
        --ez extra_vibrate true \
        --es extra_trigger_source "root_keymon" >/dev/null 2>&1 || true

    log_event "[KEYMON] 音量组合键触发录音切换 (${'$'}reason)"
}

consume_keymon_stream() {
    up_held=0
    down_held=0
    up_sec=0
    up_ms=0
    down_sec=0
    down_ms=0
    last_trig_sec=0
    last_trig_ms=0

    while IFS= read -r line; do
        # Fast path: ignore everything except EV_KEY(0001) VOL_UP(0073)/VOL_DOWN(0072) DOWN(1)/UP(0)
        case "${'$'}line" in
            *" 0001 0073 00000001") key="up"; act="down" ;;
            *" 0001 0073 00000000") key="up"; act="up" ;;
            *" 0001 0072 00000001") key="down"; act="down" ;;
            *" 0001 0072 00000000") key="down"; act="up" ;;
            *) continue ;;
        esac

        if [ "${'$'}act" = "up" ]; then
            if [ "${'$'}key" = "up" ]; then up_held=0; else down_held=0; fi
            continue
        fi

        # Parse kernel timestamp "[   12345.678901]" purely in shell (zero forks, 32-bit overflow safe)
        ts_part="${'$'}{line%%]*}"
        ts_part="${'$'}{ts_part#\[}"
        ts_part="${'$'}{ts_part##* }"
        sec="${'$'}{ts_part%%.*}"
        usec="${'$'}{ts_part#*.}"
        ms="${'$'}{usec%???}"
        ms="${'$'}{ms#0}"
        ms="${'$'}{ms#0}"
        [ -n "${'$'}ms" ] || ms=0
        [ -n "${'$'}sec" ] || sec=0

        if [ "${'$'}key" = "up" ]; then
            up_held=1
            up_sec="${'$'}sec"
            up_ms="${'$'}ms"
            other_held="${'$'}down_held"
            other_sec="${'$'}down_sec"
            other_ms="${'$'}down_ms"
        else
            down_held=1
            down_sec="${'$'}sec"
            down_ms="${'$'}ms"
            other_held="${'$'}up_held"
            other_sec="${'$'}up_sec"
            other_ms="${'$'}up_ms"
        fi

        [ "${'$'}other_held" = "1" ] || continue

        # Both keys must be pressed within 600ms (computed without sec*1000 32-bit overflow)
        dsec=$((sec - other_sec))
        if [ "${'$'}dsec" -lt -1 ] || [ "${'$'}dsec" -gt 1 ]; then
            continue
        fi
        diff_ms=$((dsec * 1000 + ms - other_ms))
        [ "${'$'}diff_ms" -lt 0 ] && diff_ms=$((-diff_ms))
        [ "${'$'}diff_ms" -le 600 ] || continue

        # Cooldown 1000ms since last combo trigger
        if [ "${'$'}last_trig_sec" -gt 0 ]; then
            tsec=$((sec - last_trig_sec))
            if [ "${'$'}tsec" -ge -1 ] && [ "${'$'}tsec" -le 1 ]; then
                tdiff=$((tsec * 1000 + ms - last_trig_ms))
                [ "${'$'}tdiff" -lt 0 ] && tdiff=$((-tdiff))
                [ "${'$'}tdiff" -ge 1000 ] || continue
            fi
        fi

        last_trig_sec="${'$'}sec"
        last_trig_ms="${'$'}ms"
        up_held=0
        down_held=0

        trigger_volume_combo &
    done
}

run_keymon_loop() {
    escape_app_cgroup
    stop_existing_keymon
    echo "${'$'}${'$'}" > "${'$'}KEYMON_PID_FILE" 2>/dev/null || true
    chmod 644 "${'$'}KEYMON_PID_FILE" 2>/dev/null || true

    devs=$(discover_volume_key_devices)
    if [ -z "${'$'}devs" ]; then
        log_event "[KEYMON] 未发现物理音量键设备，跳过息屏监听"
        rm -f "${'$'}KEYMON_PID_FILE" 2>/dev/null || true
        exit 0
    fi

    dev_names=""
    for d in ${'$'}devs; do
        b="${'$'}{d##*/}"
        if [ -z "${'$'}dev_names" ]; then dev_names="${'$'}b"; else dev_names="${'$'}dev_names,${'$'}b"; fi
    done
    if [ ! -f "${'$'}KEYMON_DEVS_FILE" ]; then
        touch "${'$'}KEYMON_DEVS_FILE" 2>/dev/null || true
        chmod 644 "${'$'}KEYMON_DEVS_FILE" 2>/dev/null || true
    fi
    echo "${'$'}dev_names" > "${'$'}KEYMON_DEVS_FILE" 2>/dev/null || true
    log_event "[KEYMON] 息屏音量键监听已启动 (${'$'}dev_names)"

    fifo="/data/local/tmp/shengji_keymon_${'$'}${'$'}.fifo"
    rm -f "${'$'}fifo" 2>/dev/null || true
    if mkfifo "${'$'}fifo" 2>/dev/null || mknod "${'$'}fifo" p 2>/dev/null; then
        exec 3<>"${'$'}fifo"
        child_pids=""
        for d in ${'$'}devs; do
            getevent -t "${'$'}d" >&3 2>/dev/null &
            child_pids="${'$'}child_pids ${'$'}!"
        done
        echo "${'$'}child_pids" > "${'$'}KEYMON_CHILDREN_FILE" 2>/dev/null || true
        trap 'for cp in ${'$'}child_pids; do kill "${'$'}cp" 2>/dev/null || true; done; rm -f "${'$'}fifo" "${'$'}KEYMON_PID_FILE" "${'$'}KEYMON_CHILDREN_FILE" 2>/dev/null || true; exit 0' TERM INT EXIT
        consume_keymon_stream <&3
    else
        trap 'rm -f "${'$'}KEYMON_PID_FILE" "${'$'}KEYMON_CHILDREN_FILE" 2>/dev/null || true; exit 0' TERM INT EXIT
        (
            for d in ${'$'}devs; do
                getevent -t "${'$'}d" 2>/dev/null &
            done
            wait
        ) | consume_keymon_stream
    fi
}

ensure_keymon_running() {
    if [ -r "${'$'}KEYMON_PID_FILE" ]; then
        kp=$(cat "${'$'}KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if is_keymon_pid_alive "${'$'}kp"; then
            return 0
        fi
    fi
    now_ts=$(date '+%s' 2>/dev/null || echo "0")
    if [ $((now_ts - LAST_KEYMON_START_TS)) -lt 15 ]; then
        return 0
    fi
    LAST_KEYMON_START_TS="${'$'}now_ts"
    if [ -r "${'$'}SELF_SCRIPT" ]; then
        setsid /system/bin/sh "${'$'}SELF_SCRIPT" --keymon --data-dir "${'$'}DATA_DIR" </dev/null >/dev/null 2>&1 &
    fi
}

run_cycle() {
    force_heal="${'$'}1"
    reported_running="${'$'}2"
    reported_pid="${'$'}3"
    [ -n "${'$'}reported_running" ] || reported_running="1"
    if [ ! -d "/data/data/${'$'}PKG" ]; then
        return 0
    fi
    if [ "${'$'}LOOP_COUNT" -eq 0 ] || [ $((LOOP_COUNT % 30)) -eq 0 ] || [ "${'$'}force_heal" = "1" ]; then
        apply_system_whitelists
    fi

    if [ "${'$'}reported_running" = "1" ]; then
        ensure_keymon_running
    fi

    main_pid=$(get_proc_pid "${'$'}PKG")
    protect_pid "${'$'}main_pid"

    rec_guard=$(check_recording_guard)
    revive_process_if_needed "${'$'}main_pid" "${'$'}rec_guard" "${'$'}force_heal"

    main_pid=$(get_proc_pid "${'$'}PKG")
    protect_pid "${'$'}main_pid"

    check_and_heal_a11y "${'$'}main_pid" "${'$'}force_heal"

    # Re-read final state after any revival / a11y heal
    main_pid=$(get_proc_pid "${'$'}PKG")
    protect_pid "${'$'}main_pid"
    main_oom=$(read_oom "${'$'}main_pid")
    if is_a11y_truly_bound "${'$'}main_pid"; then
        a11y_ok=1
    else
        a11y_ok=0
    fi

    write_status "${'$'}reported_running" "${'$'}main_pid" "${'$'}main_oom" "${'$'}a11y_ok" "${'$'}rec_guard" "${'$'}reported_pid"
    LOOP_COUNT=$((LOOP_COUNT + 1))
}

if [ "${'$'}KEYMON_ONLY" = "1" ]; then
    run_keymon_loop
    exit 0
fi

if [ "${'$'}STOP_ONLY" = "1" ]; then
    stop_existing_watchdog
    write_status 0 "" "" 0 0 ""
    log_event "[STOP] 用户已停止 Root 保活守护"
    exit 0
fi

if [ "${'$'}ONCE" = "1" ]; then
    live_running=0
    live_pid=""
    if [ -r "${'$'}PID_FILE" ]; then
        existing=$(cat "${'$'}PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}existing" ] && is_watchdog_pid_alive "${'$'}existing"; then
            live_running=1
            live_pid="${'$'}existing"
            if [ -r "${'$'}STATUS_FILE" ]; then
                prev_mode=$(sed -n 's/^mode=//p' "${'$'}STATUS_FILE" 2>/dev/null | head -n 1)
                prev_a11y=$(sed -n 's/^heal_a11y_count=//p' "${'$'}STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                prev_rec=$(sed -n 's/^heal_rec_count=//p' "${'$'}STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                prev_rev=$(sed -n 's/^heal_revive_count=//p' "${'$'}STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                [ -n "${'$'}prev_mode" ] && MODE="${'$'}prev_mode"
                [ -n "${'$'}prev_a11y" ] && HEAL_A11Y_COUNT="${'$'}prev_a11y"
                [ -n "${'$'}prev_rec" ] && HEAL_REC_COUNT="${'$'}prev_rec"
                [ -n "${'$'}prev_rev" ] && HEAL_REVIVE_COUNT="${'$'}prev_rev"
            fi
        fi
    fi
    log_event "[ONCE] 执行单次 Root 强力加固与无障碍重连"
    run_cycle 1 "${'$'}live_running" "${'$'}live_pid"
    exit 0
fi

# Escape app cgroup FIRST before writing PID / entering loop!
escape_app_cgroup

# Single-instance guard
if [ "${'$'}REPLACE" = "1" ]; then
    stop_existing_watchdog
elif [ -r "${'$'}PID_FILE" ]; then
    existing=$(cat "${'$'}PID_FILE" 2>/dev/null | tr -dc '0-9')
    if [ -n "${'$'}existing" ] && is_watchdog_pid_alive "${'$'}existing"; then
        exit 0
    fi
fi

echo "${'$'}$" > "${'$'}PID_FILE" 2>/dev/null || true
chmod 644 "${'$'}PID_FILE" 2>/dev/null || true

trap 'stop_existing_keymon; write_status 0 "" "" 0 0 ""; rm -f "${'$'}PID_FILE" 2>/dev/null || true; exit 0' TERM INT

log_event "[START] Root 保活守护 v${'$'}SCRIPT_VERSION 已启动 (mode=${'$'}MODE, pid=${'$'}$, cg=$(read_self_cgroup))"
ensure_keymon_running

while true; do
    if [ -f "${'$'}ENABLED_FILE" ]; then
        en=$(cat "${'$'}ENABLED_FILE" 2>/dev/null | tr -dc '01')
        if [ "${'$'}en" = "0" ]; then
            stop_existing_keymon
            if [ "${'$'}MODE" = "module" ]; then
                write_status 0 "" "" 0 0 ""
                sleep 60
                continue
            else
                write_status 0 "" "" 0 0 ""
                rm -f "${'$'}PID_FILE" 2>/dev/null || true
                log_event "[STOP] 检测到开关已关闭，守护退出"
                exit 0
            fi
        fi
    fi

    run_cycle 0

    rec_guard=$(check_recording_guard)
    if [ "${'$'}rec_guard" = "1" ]; then
        sleep 5
    elif is_screen_on; then
        sleep 8
    else
        sleep 25
    fi
done
"""
}
