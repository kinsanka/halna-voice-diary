package com.halna.voicediary.recording

import android.content.Context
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
    val shortcutPid: Int? = null,
    val mainOom: String = "",
    val shortcutOom: String = "",
    val recordingGuard: Boolean = false,
    val healA11yCount: Int = 0,
    val healRecCount: Int = 0,
    val whitelistOk: Boolean = false,
    val lastEvent: String = ""
) {
    fun isFresh(nowSec: Long = System.currentTimeMillis() / 1000L): Boolean {
        if (!running || updatedAtSec <= 0L) return false
        return (nowSec - updatedAtSec) in -30L..120L
    }
}

data class RootActionResult(
    val success: Boolean,
    val message: String,
    val status: RootWatchdogStatus = RootWatchdogStatus()
)

/**
 * Root-level external watchdog manager (compatible with Magisk, KernelSU, and APatch).
 *
 * Launches a detached POSIX shell daemon outside the Android app process tree so ColorOS / LMKD /
 * Hans freezer cannot kill the watchdog together with the app. The watchdog:
 * 1) Keeps `com.halna.voicediary` and `:shortcut` at `oom_score_adj=-900` and thaws frozen cgroups.
 * 2) Applies Doze whitelist, AppOps background/audio/wakelock permissions, and `active` standby bucket.
 * 3) Auto-heals `VolumeShortcutAccessibilityService` when disabled or stuck in "无法运行" (dead `:shortcut`).
 * 4) Auto-recovers `RecordingForegroundService` via `am start-foreground-service` if killed mid-recording
 *    (guarded by kernel `boot_id` so reboots or manual stops never trigger unwanted recording).
 */
object RootWatchdogManager {

    const val SCRIPT_VERSION = 1
    const val PACKAGE_NAME = "com.halna.voicediary"
    const val SHORTCUT_PROCESS = "com.halna.voicediary:shortcut"
    const val A11Y_FULL = "com.halna.voicediary/com.halna.voicediary.recording.VolumeShortcutAccessibilityService"
    const val A11Y_SHORT = "com.halna.voicediary/.recording.VolumeShortcutAccessibilityService"
    const val WATCHDOG_DIR_NAME = "root_watchdog"

    private const val SCRIPT_FILE_NAME = "shengji_watchdog.sh"
    private const val ENABLED_FILE_NAME = "enabled"
    private const val RECORDING_GUARD_FILE_NAME = "recording_active"
    private const val STATUS_FILE_NAME = "status.txt"
    private const val LOG_FILE_NAME = "watchdog.log"

    fun watchdogDir(context: Context): File =
        File(context.applicationContext.filesDir, WATCHDOG_DIR_NAME).apply { mkdirs() }

    fun ensureStateFiles(context: Context): File {
        val dir = watchdogDir(context)
        listOf(STATUS_FILE_NAME, LOG_FILE_NAME).forEach { name ->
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
            shortcutPid = map["shortcut_pid"]?.toIntOrNull(),
            mainOom = map["main_oom"].orEmpty(),
            shortcutOom = map["shortcut_oom"].orEmpty(),
            recordingGuard = map["recording_guard"] == "1",
            healA11yCount = map["heal_a11y_count"]?.toIntOrNull() ?: 0,
            healRecCount = map["heal_rec_count"]?.toIntOrNull() ?: 0,
            whitelistOk = map["whitelist_ok"] == "1",
            lastEvent = map["last_event"].orEmpty()
        )
    }

    fun hasRootAccess(): Boolean {
        val res = runSuCommand("id", timeoutSec = 6)
        return res.exitCode == 0 && res.stdout.contains("uid=0")
    }

    fun enableAndStart(context: Context, forceReplace: Boolean = true): RootActionResult {
        val appCtx = context.applicationContext
        val scriptFile = writeScript(appCtx)
        setEnabledFlag(appCtx, true)

        if (!hasRootAccess()) {
            AppDebugLog.w("ROOT_WD", "未获取到 Root 权限（su 拒绝或未安装）")
            return RootActionResult(
                success = false,
                message = "未获取到 Root 权限，请在 Magisk / KernelSU / APatch 中授予「声记」超级用户权限",
                status = readStatus(appCtx)
            )
        }

        val current = readStatus(appCtx)
        if (!forceReplace && current.isFresh() && current.scriptVersion >= SCRIPT_VERSION) {
            return RootActionResult(
                success = true,
                message = "Root 保活守护已在运行（${if (current.mode == "module") "模块模式" else "App 模式"}）",
                status = current
            )
        }

        // If module daemon is already running and fresh, prefer keeping module mode unless forceReplace
        val scriptPath = scriptFile.absolutePath
        val dataDir = watchdogDir(appCtx).absolutePath
        val replaceFlag = if (forceReplace) "--replace" else ""
        val launchCmd = buildString {
            append("chmod 755 ").append(shellQuote(scriptPath)).append(" && ")
            append("( setsid /system/bin/sh ")
                .append(shellQuote(scriptPath))
                .append(" --mode app --data-dir ")
                .append(shellQuote(dataDir))
                .append(" ")
                .append(replaceFlag)
                .append(" </dev/null >/dev/null 2>&1 & )")
        }

        val launchRes = runSuCommand(launchCmd, timeoutSec = 8)
        if (launchRes.exitCode != 0) {
            AppDebugLog.w("ROOT_WD", "启动 Root 守护失败: exit=${launchRes.exitCode}", launchRes.stderr)
            return RootActionResult(
                success = false,
                message = "启动 Root 守护失败（exit=${launchRes.exitCode}）",
                status = readStatus(appCtx)
            )
        }

        // Wait briefly for the first status heartbeat written by the watchdog
        val deadline = System.currentTimeMillis() + 3500L
        var status = readStatus(appCtx)
        while (!status.isFresh() && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(250L) }
            status = readStatus(appCtx)
        }

        AppDebugLog.i(
            "ROOT_WD",
            "Root 强力保活守护已启动",
            "mode=${status.mode}, wdPid=${status.watchdogPid}, mainPid=${status.mainPid}, shortcutPid=${status.shortcutPid}"
        )
        return RootActionResult(
            success = true,
            message = if (status.isFresh()) {
                "Root 强力保活已启动（主进程 OOM ${status.mainOom.ifBlank { "-900" }}）"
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
        val res = runSuCommand(cmd, timeoutSec = 12)
        val status = readStatus(appCtx)
        return if (res.exitCode == 0) {
            AppDebugLog.i("ROOT_WD", "已执行一次 Root 强力加固与无障碍自检", status.lastEvent)
            RootActionResult(
                success = true,
                message = "加固完成：白名单、OOM -900 与无障碍服务已校验",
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
     * (either module or app-launched) is NOT currently alive, silently start it via `su`.
     * Never invokes `su` when the daemon is already alive and healthy!
     */
    fun ensureStartedIfEnabled(context: Context, enabled: Boolean) {
        if (!enabled) return
        val appCtx = context.applicationContext
        ensureStateFiles(appCtx)
        setEnabledFlag(appCtx, true)
        val current = readStatus(appCtx)
        if (current.isFresh() && current.scriptVersion >= SCRIPT_VERSION) {
            return
        }
        enableAndStart(appCtx, forceReplace = current.mode != "module")
    }

    private data class SuResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String
    )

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
     * Embedded POSIX watchdog script (Android /system/bin/sh + toybox compatible).
     * Identical logic to `root-module/shengji_watchdog.sh` for Magisk / KernelSU / APatch.
     */
    val WATCHDOG_SCRIPT: String = """#!/system/bin/sh
# ShengJi (com.halna.voicediary) Root Keep-Alive Watchdog
# Compatible with Magisk / KernelSU / APatch and Android /system/bin/sh (mksh + toybox)

SCRIPT_VERSION=1
PKG="com.halna.voicediary"
SHORTCUT_PROC="com.halna.voicediary:shortcut"
REC_SVC="com.halna.voicediary/.recording.RecordingForegroundService"
A11Y_FULL="com.halna.voicediary/com.halna.voicediary.recording.VolumeShortcutAccessibilityService"
A11Y_SHORT="com.halna.voicediary/.recording.VolumeShortcutAccessibilityService"

MODE="app"
DATA_DIR="/data/data/com.halna.voicediary/files/root_watchdog"
PID_FILE="/data/local/tmp/shengji_keepalive.pid"
REPLACE=0
ONCE=0
STOP_ONLY=0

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
        *)
            shift
            ;;
    esac
done

ENABLED_FILE="${'$'}DATA_DIR/enabled"
GUARD_FILE="${'$'}DATA_DIR/recording_active"
STATUS_FILE="${'$'}DATA_DIR/status.txt"
LOG_FILE="${'$'}DATA_DIR/watchdog.log"

HEAL_A11Y_COUNT=0
HEAL_REC_COUNT=0
WHITELIST_OK=0
LAST_EVENT="watchdog_started"
SHORTCUT_MISS_STREAK=0
REC_SVC_MISS_STREAK=0
LAST_A11Y_HEAL_TS=0
LAST_REC_HEAL_TS=0
LOOP_COUNT=0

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

stop_existing_watchdog() {
    if [ -r "${'$'}PID_FILE" ]; then
        old_pid=$(cat "${'$'}PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "${'$'}old_pid" ] && [ "${'$'}old_pid" != "${'$'}$" ] && is_watchdog_pid_alive "${'$'}old_pid"; then
            kill "${'$'}old_pid" 2>/dev/null || true
            sleep 1
            if is_watchdog_pid_alive "${'$'}old_pid"; then
                kill -9 "${'$'}old_pid" 2>/dev/null || true
            fi
        fi
    fi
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
    shortcut_pid="${'$'}3"
    main_oom="${'$'}4"
    shortcut_oom="${'$'}5"
    rec_guard="${'$'}6"
    reported_pid="${'$'}7"
    [ -n "${'$'}reported_pid" ] || reported_pid="${'$'}$"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")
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
shortcut_pid=${'$'}shortcut_pid
main_oom=${'$'}main_oom
shortcut_oom=${'$'}shortcut_oom
recording_guard=${'$'}rec_guard
heal_a11y_count=${'$'}HEAL_A11Y_COUNT
heal_rec_count=${'$'}HEAL_REC_COUNT
whitelist_ok=${'$'}WHITELIST_OK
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
            # Also check parent uid cgroup freeze file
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

check_and_heal_a11y() {
    shortcut_pid="${'$'}1"
    force_heal="${'$'}2"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")

    cur=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n')
    a11y_on=$(settings get secure accessibility_enabled 2>/dev/null | tr -d '\r\n')

    if ! has_our_a11y "${'$'}cur" || [ "${'$'}a11y_on" != "1" ]; then
        if [ "${'$'}force_heal" = "1" ] || [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 45 ]; then
            clean=$(strip_our_a11y "${'$'}cur")
            if [ -n "${'$'}clean" ]; then
                next="${'$'}clean:${'$'}A11Y_FULL"
            else
                next="${'$'}A11Y_FULL"
            fi
            settings put secure enabled_accessibility_services "${'$'}next" >/dev/null 2>&1 || true
            settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
            LAST_A11Y_HEAL_TS="${'$'}now_ts"
            SHORTCUT_MISS_STREAK=0
            HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
            log_event "[HEAL] 无障碍服务未开启或被系统关闭，已自动恢复"
        fi
        return 0
    fi

    if [ -n "${'$'}shortcut_pid" ]; then
        SHORTCUT_MISS_STREAK=0
        return 0
    fi

    # Service is listed as enabled, but :shortcut process is dead ("无法运行" / crashed state)
    SHORTCUT_MISS_STREAK=$((SHORTCUT_MISS_STREAK + 1))
    if [ "${'$'}force_heal" = "1" ] || { [ "${'$'}SHORTCUT_MISS_STREAK" -ge 2 ] && [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 60 ]; }; then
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
        SHORTCUT_MISS_STREAK=0
        HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
        log_event "[HEAL] 检测到 :shortcut 进程掉线/无法运行，已自动重连无障碍"
    fi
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

check_and_recover_recording() {
    main_pid="${'$'}1"
    rec_guard="${'$'}2"
    if [ "${'$'}rec_guard" != "1" ]; then
        REC_SVC_MISS_STREAK=0
        return 0
    fi

    now_ts=$(date '+%s' 2>/dev/null || echo "0")
    need_recover=0

    if [ -z "${'$'}main_pid" ]; then
        need_recover=1
    else
        # Main process alive; verify RecordingForegroundService is still running
        svc_dump=$(dumpsys activity services "${'$'}REC_SVC" 2>/dev/null)
        case "${'$'}svc_dump" in
            *"app=ProcessRecord"*)
                REC_SVC_MISS_STREAK=0
                ;;
            *)
                REC_SVC_MISS_STREAK=$((REC_SVC_MISS_STREAK + 1))
                if [ "${'$'}REC_SVC_MISS_STREAK" -ge 2 ]; then
                    need_recover=1
                fi
                ;;
        esac
    fi

    if [ "${'$'}need_recover" = "1" ] && [ $((now_ts - LAST_REC_HEAL_TS)) -ge 15 ]; then
        am start-foreground-service -n "${'$'}REC_SVC" -a "com.halna.voicediary.action.RESUME_AFTER_KILL" >/dev/null 2>&1 || true
        LAST_REC_HEAL_TS="${'$'}now_ts"
        REC_SVC_MISS_STREAK=0
        HEAL_REC_COUNT=$((HEAL_REC_COUNT + 1))
        log_event "[RECOVER] 检测到录音中途被杀，已通过 Root 自动拉起续录"
        sleep 2
        new_pid=$(get_proc_pid "${'$'}PKG")
        protect_pid "${'$'}new_pid"
    fi
}

is_screen_on() {
    # Fast check via dumpsys power; default to 1 if uncertain
    pw=$(dumpsys power 2>/dev/null | grep -E "mWakefulness=|Display Power: state=" | head -n 2)
    case "${'$'}pw" in
        *"Awake"*|*"state=ON"*) return 0 ;;
        *"Asleep"*|*"Dozing"*|*"state=OFF"*) return 1 ;;
        *) return 0 ;;
    esac
}

run_cycle() {
    force_heal="${'$'}1"
    reported_running="${'$'}2"
    reported_pid="${'$'}3"
    [ -n "${'$'}reported_running" ] || reported_running="1"
    if [ ! -d "/data/data/${'$'}PKG" ]; then
        return 0
    fi
    if [ "${'$'}LOOP_COUNT" -eq 0 ] || [ $((LOOP_COUNT % 20)) -eq 0 ] || [ "${'$'}force_heal" = "1" ]; then
        apply_system_whitelists
    fi

    main_pid=$(get_proc_pid "${'$'}PKG")
    shortcut_pid=$(get_proc_pid "${'$'}SHORTCUT_PROC")

    protect_pid "${'$'}main_pid"
    protect_pid "${'$'}shortcut_pid"

    rec_guard=$(check_recording_guard)
    check_and_recover_recording "${'$'}main_pid" "${'$'}rec_guard"
    check_and_heal_a11y "${'$'}shortcut_pid" "${'$'}force_heal"

    # Re-read PIDs & OOM after any recovery action
    main_pid=$(get_proc_pid "${'$'}PKG")
    shortcut_pid=$(get_proc_pid "${'$'}SHORTCUT_PROC")
    protect_pid "${'$'}main_pid"
    protect_pid "${'$'}shortcut_pid"
    main_oom=$(read_oom "${'$'}main_pid")
    shortcut_oom=$(read_oom "${'$'}shortcut_pid")

    write_status "${'$'}reported_running" "${'$'}main_pid" "${'$'}shortcut_pid" "${'$'}main_oom" "${'$'}shortcut_oom" "${'$'}rec_guard" "${'$'}reported_pid"
    LOOP_COUNT=$((LOOP_COUNT + 1))
}

if [ "${'$'}STOP_ONLY" = "1" ]; then
    stop_existing_watchdog
    write_status 0 "" "" "" "" 0 ""
    log_event "[STOP] 用户已停止 Root 保活守护"
    exit 0
fi

if [ "${'$'}ONCE" = "1" ]; then
    # Preserve existing daemon metadata if the persistent watchdog is already running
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
                [ -n "${'$'}prev_mode" ] && MODE="${'$'}prev_mode"
                [ -n "${'$'}prev_a11y" ] && HEAL_A11Y_COUNT="${'$'}prev_a11y"
                [ -n "${'$'}prev_rec" ] && HEAL_REC_COUNT="${'$'}prev_rec"
            fi
        fi
    fi
    log_event "[ONCE] 执行单次 Root 强力加固"
    run_cycle 1 "${'$'}live_running" "${'$'}live_pid"
    exit 0
fi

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

trap 'write_status 0 "" "" "" "" 0; rm -f "${'$'}PID_FILE" 2>/dev/null || true; exit 0' TERM INT

log_event "[START] Root 保活守护已启动 (mode=${'$'}MODE, pid=${'$'}$)"

while true; do
    if [ -f "${'$'}ENABLED_FILE" ]; then
        en=$(cat "${'$'}ENABLED_FILE" 2>/dev/null | tr -dc '01')
        if [ "${'$'}en" = "0" ]; then
            if [ "${'$'}MODE" = "module" ]; then
                write_status 0 "" "" "" "" 0
                sleep 60
                continue
            else
                write_status 0 "" "" "" "" 0
                rm -f "${'$'}PID_FILE" 2>/dev/null || true
                log_event "[STOP] 检测到开关已关闭，守护退出"
                exit 0
            fi
        fi
    fi

    run_cycle 0

    rec_guard=$(check_recording_guard)
    if [ "${'$'}rec_guard" = "1" ]; then
        sleep 12
    elif is_screen_on; then
        sleep 20
    else
        sleep 35
    fi
done
"""
}
