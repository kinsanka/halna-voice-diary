#!/system/bin/sh
# ShengJi (com.halna.voicediary) Root Keep-Alive Watchdog v2
# Compatible with Magisk / KernelSU / APatch and Android /system/bin/sh (mksh + toybox)

SCRIPT_VERSION=2
PKG="com.halna.voicediary"
REC_SVC="com.halna.voicediary/.recording.RecordingForegroundService"
KEEP_SVC="com.halna.voicediary/.recording.KeepAliveService"
A11Y_FULL="com.halna.voicediary/com.halna.voicediary.recording.VolumeShortcutAccessibilityService"
A11Y_SHORT="com.halna.voicediary/.recording.VolumeShortcutAccessibilityService"

MODE="app"
DATA_DIR="/data/data/com.halna.voicediary/files/root_watchdog"
PID_FILE="/data/local/tmp/shengji_keepalive.pid"
REPLACE=0
ONCE=0
STOP_ONLY=0

while [ "$#" -gt 0 ]; do
    case "$1" in
        --mode)
            MODE="$2"
            shift 2
            ;;
        --data-dir)
            DATA_DIR="$2"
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

ENABLED_FILE="$DATA_DIR/enabled"
KEEP_ALIVE_FILE="$DATA_DIR/keep_alive_enabled"
GUARD_FILE="$DATA_DIR/recording_active"
A11Y_BOUND_FILE="$DATA_DIR/a11y_bound"
STATUS_FILE="$DATA_DIR/status.txt"
LOG_FILE="$DATA_DIR/watchdog.log"

HEAL_A11Y_COUNT=0
HEAL_REC_COUNT=0
HEAL_REVIVE_COUNT=0
WHITELIST_OK=0
LAST_EVENT="watchdog_started"
REC_SVC_MISS_STREAK=0
LAST_A11Y_HEAL_TS=0
LAST_REC_HEAL_TS=0
LAST_REVIVE_TS=0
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
        [ -w "$cg" ] && echo "$$" > "$cg" 2>/dev/null || true
    done
    [ -w "/proc/$$/oom_score_adj" ] && echo -1000 > "/proc/$$/oom_score_adj" 2>/dev/null || true
}

read_self_cgroup() {
    if [ -r "/proc/$$/cgroup" ]; then
        cg=$(sed -n 's/^0:://p' "/proc/$$/cgroup" 2>/dev/null | head -n 1)
        [ -n "$cg" ] && echo "$cg" || echo "/"
    else
        echo ""
    fi
}

is_watchdog_pid_alive() {
    p="$1"
    [ -n "$p" ] || return 1
    [ -d "/proc/$p" ] || return 1
    [ -r "/proc/$p/cmdline" ] || return 1
    cmd=$(tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null)
    case "$cmd" in
        *shengji_watchdog*) return 0 ;;
        *) return 1 ;;
    esac
}

stop_existing_watchdog() {
    if [ -r "$PID_FILE" ]; then
        old_pid=$(cat "$PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "$old_pid" ] && [ "$old_pid" != "$$" ] && is_watchdog_pid_alive "$old_pid"; then
            kill "$old_pid" 2>/dev/null || true
            sleep 1
            if is_watchdog_pid_alive "$old_pid"; then
                kill -9 "$old_pid" 2>/dev/null || true
            fi
        fi
    fi
    rm -f "$PID_FILE" 2>/dev/null || true
}

ensure_data_dir() {
    [ -d "$DATA_DIR" ] || mkdir -p "$DATA_DIR" 2>/dev/null || true
}

log_event() {
    msg="$1"
    LAST_EVENT="$msg"
    ts=$(date '+%m-%d %H:%M:%S' 2>/dev/null || echo "00-00 00:00:00")
    ensure_data_dir
    if [ -f "$LOG_FILE" ]; then
        printf '[%s] %s\n' "$ts" "$msg" >> "$LOG_FILE" 2>/dev/null || true
        lines=$(wc -l < "$LOG_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "$lines" ] && [ "$lines" -gt 180 ]; then
            tail -n 120 "$LOG_FILE" > "$LOG_FILE.trim" 2>/dev/null && \
                cat "$LOG_FILE.trim" > "$LOG_FILE" 2>/dev/null
            rm -f "$LOG_FILE.trim" 2>/dev/null || true
        fi
    else
        printf '[%s] %s\n' "$ts" "$msg" > "$LOG_FILE" 2>/dev/null || true
        chmod 644 "$LOG_FILE" 2>/dev/null || true
    fi
}

write_status() {
    running="$1"
    main_pid="$2"
    main_oom="$3"
    a11y_bound="$4"
    rec_guard="$5"
    reported_pid="$6"
    [ -n "$reported_pid" ] || reported_pid="$$"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")
    self_cg=$(read_self_cgroup)
    ensure_data_dir
    if [ ! -f "$STATUS_FILE" ]; then
        touch "$STATUS_FILE" 2>/dev/null || true
        chmod 644 "$STATUS_FILE" 2>/dev/null || true
    fi
    # Truncate in-place (>) so app-owned inode & SELinux MCS context stay readable by the app!
    cat <<EOF > "$STATUS_FILE" 2>/dev/null || true
running=$running
mode=$MODE
script_version=$SCRIPT_VERSION
watchdog_pid=$reported_pid
updated_at=$now_ts
main_pid=$main_pid
main_oom=$main_oom
a11y_bound=$a11y_bound
recording_guard=$rec_guard
heal_a11y_count=$HEAL_A11Y_COUNT
heal_rec_count=$HEAL_REC_COUNT
heal_revive_count=$HEAL_REVIVE_COUNT
whitelist_ok=$WHITELIST_OK
wd_cgroup=$self_cg
last_event=$LAST_EVENT
EOF
}

get_proc_pid() {
    target="$1"
    for p in $(pidof "$target" 2>/dev/null); do
        [ -r "/proc/$p/cmdline" ] || continue
        cmd=$(tr '\0' '\n' < "/proc/$p/cmdline" 2>/dev/null | head -n 1)
        if [ "$cmd" = "$target" ]; then
            echo "$p"
            return 0
        fi
    done
    ps -A -o PID,ARGS 2>/dev/null | while read -r pid arg1 rest; do
        if [ "$arg1" = "$target" ] && [ -z "$rest" ]; then
            echo "$pid"
            break
        fi
    done
}

protect_pid() {
    pid="$1"
    [ -n "$pid" ] || return 0
    [ -d "/proc/$pid" ] || return 0

    if [ -w "/proc/$pid/oom_score_adj" ]; then
        cur_oom=$(cat "/proc/$pid/oom_score_adj" 2>/dev/null)
        if [ "$cur_oom" != "-900" ]; then
            echo -900 > "/proc/$pid/oom_score_adj" 2>/dev/null || true
        fi
    fi

    # Unfreeze cgroup v2 if frozen by AOSP cached-app freezer or ColorOS Hans
    if [ -r "/proc/$pid/cgroup" ]; then
        cg_rel=$(sed -n 's/^0:://p' "/proc/$pid/cgroup" 2>/dev/null | head -n 1)
        if [ -n "$cg_rel" ]; then
            freeze_file="/sys/fs/cgroup$cg_rel/cgroup.freeze"
            if [ -f "$freeze_file" ]; then
                fstate=$(cat "$freeze_file" 2>/dev/null)
                if [ "$fstate" = "1" ]; then
                    echo 0 > "$freeze_file" 2>/dev/null || true
                    log_event "[THAW] 解除 PID $pid cgroup 冻结"
                fi
            fi
            parent_cg=$(dirname "$cg_rel" 2>/dev/null)
            if [ -n "$parent_cg" ] && [ "$parent_cg" != "/" ] && [ "$parent_cg" != "." ]; then
                pfreeze="/sys/fs/cgroup$parent_cg/cgroup.freeze"
                if [ -f "$pfreeze" ]; then
                    pfstate=$(cat "$pfreeze" 2>/dev/null)
                    if [ "$pfstate" = "1" ]; then
                        echo 0 > "$pfreeze" 2>/dev/null || true
                        log_event "[THAW] 解除 UID cgroup 冻结"
                    fi
                fi
            fi
        fi
        # Legacy cgroup v1 freezer
        v1_rel=$(sed -n 's/^[0-9]*:freezer://p' "/proc/$pid/cgroup" 2>/dev/null | head -n 1)
        if [ -n "$v1_rel" ]; then
            for base in /sys/fs/cgroup/freezer /dev/freezer; do
                v1_file="$base$v1_rel/freezer.state"
                if [ -f "$v1_file" ]; then
                    v1s=$(cat "$v1_file" 2>/dev/null)
                    if [ "$v1s" = "FROZEN" ] || [ "$v1s" = "FREEZING" ]; then
                        echo THAWED > "$v1_file" 2>/dev/null || true
                        log_event "[THAW] 解除 PID $pid v1 freezer 冻结"
                    fi
                fi
            done
        fi
    fi
}

read_oom() {
    pid="$1"
    if [ -n "$pid" ] && [ -r "/proc/$pid/oom_score_adj" ]; then
        cat "/proc/$pid/oom_score_adj" 2>/dev/null
    else
        echo ""
    fi
}

apply_system_whitelists() {
    ok=0
    if dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1; then
        ok=1
    fi
    cmd appops set "$PKG" RUN_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" START_FOREGROUND allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" WAKE_LOCK allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" RECORD_AUDIO allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" SYSTEM_EXEMPT_FROM_SUSPENSION allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" SYSTEM_EXEMPT_FROM_HIBERNATION allow >/dev/null 2>&1 || true
    cmd appops set "$PKG" SYSTEM_EXEMPT_FROM_POWER_RESTRICTIONS allow >/dev/null 2>&1 || true
    am set-standby-bucket "$PKG" active >/dev/null 2>&1 || true
    cmd activity set-inactive "$PKG" false >/dev/null 2>&1 || true
    WHITELIST_OK="$ok"
}

has_our_a11y() {
    case ":$1:" in
        *":$A11Y_FULL:"*|*":$A11Y_SHORT:"*) return 0 ;;
        *) return 1 ;;
    esac
}

strip_our_a11y() {
    out=""
    old_ifs="$IFS"
    IFS=":"
    for item in $1; do
        [ -z "$item" ] && continue
        [ "$item" = "null" ] && continue
        if [ "$item" = "$A11Y_FULL" ] || [ "$item" = "$A11Y_SHORT" ]; then
            continue
        fi
        if [ -z "$out" ]; then
            out="$item"
        else
            out="$out:$item"
        fi
    done
    IFS="$old_ifs"
    echo "$out"
}

is_a11y_truly_bound() {
    main_pid="$1"
    [ -n "$main_pid" ] || return 1
    [ -r "$A11Y_BOUND_FILE" ] || return 1
    val=$(cat "$A11Y_BOUND_FILE" 2>/dev/null | tr -d '\r\n ')
    if [ "$val" != "1:$main_pid" ]; then
        return 1
    fi
    # Cross-check dumpsys accessibility crashedServices line just in case
    crashed=$(dumpsys accessibility 2>/dev/null | grep -i "crashed" | grep -F "$PKG" | head -n 1)
    if [ -n "$crashed" ]; then
        return 1
    fi
    return 0
}

want_keep_alive_revive() {
    if [ -r "$KEEP_ALIVE_FILE" ]; then
        v=$(cat "$KEEP_ALIVE_FILE" 2>/dev/null | tr -dc '01')
        [ "$v" = "0" ] && return 1
    fi
    return 0
}

check_recording_guard() {
    if [ ! -f "$GUARD_FILE" ]; then
        echo "0"
        return 0
    fi
    cur_boot=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r\n ')
    saved_boot=$(cat "$GUARD_FILE" 2>/dev/null | tr -d '\r\n ')
    if [ -n "$cur_boot" ] && [ -n "$saved_boot" ] && [ "$cur_boot" != "$saved_boot" ]; then
        rm -f "$GUARD_FILE" 2>/dev/null || true
        log_event "[GUARD] 清理上次重启遗留的录音状态标记"
        echo "0"
        return 0
    fi
    echo "1"
}

revive_process_if_needed() {
    main_pid="$1"
    rec_guard="$2"
    force_heal="$3"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")

    # 1) Recording mid-session kill recovery (highest priority!)
    if [ "$rec_guard" = "1" ]; then
        need_rec=0
        if [ -z "$main_pid" ]; then
            need_rec=1
        else
            svc_dump=$(dumpsys activity services "$REC_SVC" 2>/dev/null)
            case "$svc_dump" in
                *"app=ProcessRecord"*)
                    REC_SVC_MISS_STREAK=0
                    ;;
                *)
                    REC_SVC_MISS_STREAK=$((REC_SVC_MISS_STREAK + 1))
                    if [ "$force_heal" = "1" ] || [ "$REC_SVC_MISS_STREAK" -ge 2 ]; then
                        need_rec=1
                    fi
                    ;;
            esac
        fi
        if [ "$need_rec" = "1" ] && { [ "$force_heal" = "1" ] || [ $((now_ts - LAST_REC_HEAL_TS)) -ge 10 ]; }; then
            am start-foreground-service -n "$REC_SVC" -a "com.halna.voicediary.action.RESUME_AFTER_KILL" >/dev/null 2>&1 || true
            LAST_REC_HEAL_TS="$now_ts"
            REC_SVC_MISS_STREAK=0
            HEAL_REC_COUNT=$((HEAL_REC_COUNT + 1))
            log_event "[RECOVER] 检测到录音中途被杀，已通过 Root 自动拉起续录"
            sleep 2
            new_pid=$(get_proc_pid "$PKG")
            protect_pid "$new_pid"
            return 0
        fi
    else
        REC_SVC_MISS_STREAK=0
    fi

    # 2) Standby process auto-revival (like LiTiaoTiao coming right back after being killed!)
    if [ -z "$main_pid" ] && want_keep_alive_revive; then
        if [ "$force_heal" = "1" ] || [ $((now_ts - LAST_REVIVE_TS)) -ge 12 ]; then
            # Root start-foreground-service also clears FLAG_STOPPED after a force-stop!
            am start-foreground-service -n "$KEEP_SVC" -a "com.halna.voicediary.keepalive.START" >/dev/null 2>&1 || true
            LAST_REVIVE_TS="$now_ts"
            HEAL_REVIVE_COUNT=$((HEAL_REVIVE_COUNT + 1))
            log_event "[REVIVE] 检测到声记被杀，已通过 Root 自动拉活后台"
            sleep 2
            new_pid=$(get_proc_pid "$PKG")
            protect_pid "$new_pid"
        fi
    fi
}

check_and_heal_a11y() {
    main_pid="$1"
    force_heal="$2"
    now_ts=$(date '+%s' 2>/dev/null || echo "0")

    cur=$(settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r\n')
    a11y_on=$(settings get secure accessibility_enabled 2>/dev/null | tr -d '\r\n')

    if ! has_our_a11y "$cur" || [ "$a11y_on" != "1" ]; then
        if [ "$force_heal" = "1" ] || [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 20 ]; then
            clean=$(strip_our_a11y "$cur")
            if [ -n "$clean" ]; then
                next="$clean:$A11Y_FULL"
            else
                next="$A11Y_FULL"
            fi
            settings put secure enabled_accessibility_services "$next" >/dev/null 2>&1 || true
            settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
            LAST_A11Y_HEAL_TS="$now_ts"
            HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
            log_event "[HEAL] 无障碍服务被系统关闭，已自动重新启用"
            sleep 2
        fi
        return 0
    fi

    # Already enabled in settings — verify it is ACTUALLY bound inside the live main process!
    if is_a11y_truly_bound "$main_pid"; then
        return 0
    fi

    # Brief 2s grace wait in case process literally just revived and onServiceConnected is in flight
    if [ "$force_heal" != "1" ]; then
        sleep 2
        main_pid=$(get_proc_pid "$PKG")
        if is_a11y_truly_bound "$main_pid"; then
            return 0
        fi
    fi

    if [ "$force_heal" = "1" ] || [ $((now_ts - LAST_A11Y_HEAL_TS)) -ge 20 ]; then
        # Make sure app is un-stopped before toggling accessibility, otherwise AMS refuses to bind
        if [ -z "$main_pid" ]; then
            am start-foreground-service -n "$KEEP_SVC" -a "com.halna.voicediary.keepalive.START" >/dev/null 2>&1 || true
            sleep 1
        fi
        # Toggle ONLY our service off then back on (strictly preserving LiTiaoTiao / GKD / others!)
        without=$(strip_our_a11y "$cur")
        settings put secure enabled_accessibility_services "$without" >/dev/null 2>&1 || true
        sleep 1
        if [ -n "$without" ]; then
            restored="$without:$A11Y_FULL"
        else
            restored="$A11Y_FULL"
        fi
        settings put secure enabled_accessibility_services "$restored" >/dev/null 2>&1 || true
        settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
        LAST_A11Y_HEAL_TS="$now_ts"
        HEAL_A11Y_COUNT=$((HEAL_A11Y_COUNT + 1))
        sleep 2
        main_pid=$(get_proc_pid "$PKG")
        protect_pid "$main_pid"
        if is_a11y_truly_bound "$main_pid"; then
            log_event "[HEAL] 检测到无障碍卡死/未绑定，已自动重连恢复正常"
        else
            log_event "[HEAL] 已触发无障碍重连（等待系统回调绑定）"
        fi
    fi
}

is_screen_on() {
    pw=$(dumpsys power 2>/dev/null | grep -E "mWakefulness=|Display Power: state=" | head -n 2)
    case "$pw" in
        *"Awake"*|*"state=ON"*) return 0 ;;
        *"Asleep"*|*"Dozing"*|*"state=OFF"*) return 1 ;;
        *) return 0 ;;
    esac
}

run_cycle() {
    force_heal="$1"
    reported_running="$2"
    reported_pid="$3"
    [ -n "$reported_running" ] || reported_running="1"
    if [ ! -d "/data/data/$PKG" ]; then
        return 0
    fi
    if [ "$LOOP_COUNT" -eq 0 ] || [ $((LOOP_COUNT % 30)) -eq 0 ] || [ "$force_heal" = "1" ]; then
        apply_system_whitelists
    fi

    main_pid=$(get_proc_pid "$PKG")
    protect_pid "$main_pid"

    rec_guard=$(check_recording_guard)
    revive_process_if_needed "$main_pid" "$rec_guard" "$force_heal"

    main_pid=$(get_proc_pid "$PKG")
    protect_pid "$main_pid"

    check_and_heal_a11y "$main_pid" "$force_heal"

    # Re-read final state after any revival / a11y heal
    main_pid=$(get_proc_pid "$PKG")
    protect_pid "$main_pid"
    main_oom=$(read_oom "$main_pid")
    if is_a11y_truly_bound "$main_pid"; then
        a11y_ok=1
    else
        a11y_ok=0
    fi

    write_status "$reported_running" "$main_pid" "$main_oom" "$a11y_ok" "$rec_guard" "$reported_pid"
    LOOP_COUNT=$((LOOP_COUNT + 1))
}

if [ "$STOP_ONLY" = "1" ]; then
    stop_existing_watchdog
    write_status 0 "" "" 0 0 ""
    log_event "[STOP] 用户已停止 Root 保活守护"
    exit 0
fi

if [ "$ONCE" = "1" ]; then
    live_running=0
    live_pid=""
    if [ -r "$PID_FILE" ]; then
        existing=$(cat "$PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "$existing" ] && is_watchdog_pid_alive "$existing"; then
            live_running=1
            live_pid="$existing"
            if [ -r "$STATUS_FILE" ]; then
                prev_mode=$(sed -n 's/^mode=//p' "$STATUS_FILE" 2>/dev/null | head -n 1)
                prev_a11y=$(sed -n 's/^heal_a11y_count=//p' "$STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                prev_rec=$(sed -n 's/^heal_rec_count=//p' "$STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                prev_rev=$(sed -n 's/^heal_revive_count=//p' "$STATUS_FILE" 2>/dev/null | tr -dc '0-9')
                [ -n "$prev_mode" ] && MODE="$prev_mode"
                [ -n "$prev_a11y" ] && HEAL_A11Y_COUNT="$prev_a11y"
                [ -n "$prev_rec" ] && HEAL_REC_COUNT="$prev_rec"
                [ -n "$prev_rev" ] && HEAL_REVIVE_COUNT="$prev_rev"
            fi
        fi
    fi
    log_event "[ONCE] 执行单次 Root 强力加固与无障碍重连"
    run_cycle 1 "$live_running" "$live_pid"
    exit 0
fi

# Escape app cgroup FIRST before writing PID / entering loop!
escape_app_cgroup

# Single-instance guard
if [ "$REPLACE" = "1" ]; then
    stop_existing_watchdog
elif [ -r "$PID_FILE" ]; then
    existing=$(cat "$PID_FILE" 2>/dev/null | tr -dc '0-9')
    if [ -n "$existing" ] && is_watchdog_pid_alive "$existing"; then
        exit 0
    fi
fi

echo "$$" > "$PID_FILE" 2>/dev/null || true
chmod 644 "$PID_FILE" 2>/dev/null || true

trap 'write_status 0 "" "" 0 0 ""; rm -f "$PID_FILE" 2>/dev/null || true; exit 0' TERM INT

log_event "[START] Root 保活守护 v$SCRIPT_VERSION 已启动 (mode=$MODE, pid=$$, cg=$(read_self_cgroup))"

while true; do
    if [ -f "$ENABLED_FILE" ]; then
        en=$(cat "$ENABLED_FILE" 2>/dev/null | tr -dc '01')
        if [ "$en" = "0" ]; then
            if [ "$MODE" = "module" ]; then
                write_status 0 "" "" 0 0 ""
                sleep 60
                continue
            else
                write_status 0 "" "" 0 0 ""
                rm -f "$PID_FILE" 2>/dev/null || true
                log_event "[STOP] 检测到开关已关闭，守护退出"
                exit 0
            fi
        fi
    fi

    run_cycle 0

    rec_guard=$(check_recording_guard)
    if [ "$rec_guard" = "1" ]; then
        sleep 5
    elif is_screen_on; then
        sleep 8
    else
        sleep 25
    fi
done
