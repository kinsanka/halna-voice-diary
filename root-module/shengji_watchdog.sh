#!/system/bin/sh
# ShengJi (com.halna.voicediary) Root Keep-Alive Watchdog v4
# Compatible with Magisk / KernelSU / APatch and Android /system/bin/sh (mksh + toybox)

SCRIPT_VERSION=4
SELF_SCRIPT="$0"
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
        --keymon)
            KEYMON_ONLY=1
            shift
            ;;
        *)
            shift
            ;;
    esac
done

ENABLED_FILE="$DATA_DIR/enabled"
KEEP_ALIVE_FILE="$DATA_DIR/keep_alive_enabled"
FOOTPRINTS_FILE="$DATA_DIR/footprints_enabled"
GUARD_FILE="$DATA_DIR/recording_active"
A11Y_BOUND_FILE="$DATA_DIR/a11y_bound"
LAST_TOGGLE_FILE="$DATA_DIR/last_toggle_ts"
KEYMON_DEVS_FILE="$DATA_DIR/keymon_devs"
KEYMON_COUNT_FILE="$DATA_DIR/keymon_count"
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

is_keymon_pid_alive() {
    p="$1"
    [ -n "$p" ] || return 1
    [ -d "/proc/$p" ] || return 1
    [ -r "/proc/$p/cmdline" ] || return 1
    cmd=$(tr '\0' ' ' < "/proc/$p/cmdline" 2>/dev/null)
    case "$cmd" in
        *shengji_watchdog*--keymon*) return 0 ;;
        *) return 1 ;;
    esac
}

stop_existing_keymon() {
    if [ -r "$KEYMON_CHILDREN_FILE" ]; then
        for cp in $(cat "$KEYMON_CHILDREN_FILE" 2>/dev/null); do
            cp=$(echo "$cp" | tr -dc '0-9')
            [ -n "$cp" ] && kill "$cp" 2>/dev/null || true
        done
    fi
    if [ -r "$KEYMON_PID_FILE" ]; then
        old_kp=$(cat "$KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "$old_kp" ] && [ "$old_kp" != "$$" ] && is_keymon_pid_alive "$old_kp"; then
            kill "$old_kp" 2>/dev/null || true
            sleep 1
            if is_keymon_pid_alive "$old_kp"; then
                kill -9 "$old_kp" 2>/dev/null || true
            fi
        fi
    fi
    rm -f "$KEYMON_PID_FILE" "$KEYMON_CHILDREN_FILE" 2>/dev/null || true
}

stop_existing_watchdog() {
    stop_existing_keymon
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
    # Sweep any stale/duplicate daemon instances left by concurrent launches
    for pdir in /proc/[0-9]*; do
        pid="${pdir#/proc/}"
        [ "$pid" = "$$" ] && continue
        [ -r "$pdir/cmdline" ] || continue
        cmd=$(tr '\0' ' ' < "$pdir/cmdline" 2>/dev/null)
        case "$cmd" in
            *shengji_watchdog*--once*|*shengji_watchdog*--stop*) continue ;;
            *shengji_watchdog*)
                kill "$pid" 2>/dev/null || true
                ;;
        esac
    done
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
    km_alive=0
    if [ -r "$KEYMON_PID_FILE" ]; then
        kp=$(cat "$KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if is_keymon_pid_alive "$kp"; then
            km_alive=1
        fi
    fi
    km_devs=""
    [ -r "$KEYMON_DEVS_FILE" ] && km_devs=$(cat "$KEYMON_DEVS_FILE" 2>/dev/null | tr -d '\r\n')
    km_cnt=$(cat "$KEYMON_COUNT_FILE" 2>/dev/null | tr -dc '0-9')
    [ -n "$km_cnt" ] || km_cnt=0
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
keymon_alive=$km_alive
keymon_devs=$km_devs
keymon_trigger_count=$km_cnt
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

want_footprints_revive() {
    if [ -r "$FOOTPRINTS_FILE" ]; then
        v=$(cat "$FOOTPRINTS_FILE" 2>/dev/null | tr -dc '01')
        [ "$v" = "1" ] && return 0
    fi
    return 1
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

    # 3) Automatic footprint service auto-revival (uid=0 bypasses Android 15+ background location FGS restriction!)
    if want_footprints_revive; then
        if [ "$force_heal" = "1" ] || [ $((now_ts - LAST_FP_HEAL_TS)) -ge 30 ]; then
            fp_dump=$(dumpsys activity services "$FOOTPRINT_SVC" 2>/dev/null)
            case "$fp_dump" in
                *"app=ProcessRecord"*)
                    ;;
                *)
                    am start-foreground-service -n "$FOOTPRINT_SVC" -a "footprints.start" >/dev/null 2>&1 || true
                    LAST_FP_HEAL_TS="$now_ts"
                    log_event "[FOOTPRINT] 检测到自动足迹中断，已通过 Root 自动恢复"
                    sleep 1
                    new_pid=$(get_proc_pid "$PKG")
                    protect_pid "$new_pid"
                    ;;
            esac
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
        *"Asleep"*|*"Dozing"*|*"state=OFF"*|*"state=DOZE"*) return 1 ;;
        *"Awake"*|*"state=ON"*) return 0 ;;
        *) return 0 ;;
    esac
}

parse_volume_key_devices() {
    # Reads `getevent -p` output on stdin; prints matching /dev/input/event* paths (up to 4).
    # Excludes touchscreens (ABS_MT_POSITION_X/Y 0035/0036) & noisy virtual/sensor devices.
    strict="$1"
    cur_dev=""
    cur_name=""
    cur_sec=""
    has_vol=0
    has_mt=0
    count=0

    while IFS= read -r line; do
        case "$line" in
            "add device "*)
                if [ -n "$cur_dev" ] && [ "$has_vol" = "1" ] && [ "$has_mt" = "0" ]; then
                    skip=0
                    if [ "$strict" != "0" ]; then
                        case "$cur_name" in
                            *touch*|*TOUCH*|*Touch*|*finger*|*Finger*|*sensor*|*Sensor*|*uinput*|*virtual*) skip=1 ;;
                        esac
                    fi
                    if [ "$skip" = "0" ] && [ "$count" -lt 4 ]; then
                        echo "$cur_dev"
                        count=$((count + 1))
                    fi
                fi
                cur_dev="${line#*: }"
                cur_dev="${cur_dev%% *}"
                cur_name=""
                cur_sec=""
                has_vol=0
                has_mt=0
                ;;
            *"name:"*)
                cur_name="$line"
                ;;
            *"KEY (0001):"*)
                cur_sec="KEY"
                case " $line " in
                    *" 0072 "*|*" 0072* "*|*" 0073 "*|*" 0073* "*) has_vol=1 ;;
                esac
                ;;
            *"ABS (0003):"*)
                cur_sec="ABS"
                case " $line " in
                    *" 0035 "*|*" 0036 "*) has_mt=1 ;;
                esac
                ;;
            *"events:"*|*"input props:"*|*"REL ("*|*"MSC ("*|*"SW ("*|*"LED ("*|*"SND ("*|*"REP ("*|*"FF ("*)
                cur_sec=""
                ;;
            *)
                if [ "$cur_sec" = "KEY" ]; then
                    case " $line " in
                        *" 0072 "*|*" 0072* "*|*" 0073 "*|*" 0073* "*) has_vol=1 ;;
                    esac
                elif [ "$cur_sec" = "ABS" ]; then
                    case " $line " in
                        *" 0035 "*|*" 0036 "*) has_mt=1 ;;
                    esac
                fi
                ;;
        esac
    done

    if [ -n "$cur_dev" ] && [ "$has_vol" = "1" ] && [ "$has_mt" = "0" ]; then
        skip=0
        if [ "$strict" != "0" ]; then
            case "$cur_name" in
                *touch*|*TOUCH*|*Touch*|*finger*|*Finger*|*sensor*|*Sensor*|*uinput*|*virtual*) skip=1 ;;
            esac
        fi
        if [ "$skip" = "0" ] && [ "$count" -lt 4 ]; then
            echo "$cur_dev"
        fi
    fi
}

discover_volume_key_devices() {
    dump=$(getevent -p 2>/dev/null)
    [ -n "$dump" ] || return 0
    devs=$(printf '%s\n' "$dump" | parse_volume_key_devices 1)
    if [ -z "$devs" ]; then
        devs=$(printf '%s\n' "$dump" | parse_volume_key_devices 0)
    fi
    printf '%s\n' "$devs"
}

trigger_volume_combo() {
    if [ -f "$ENABLED_FILE" ]; then
        en=$(cat "$ENABLED_FILE" 2>/dev/null | tr -dc '01')
        [ "$en" = "0" ] && return 0
    fi

    now_epoch=$(date '+%s' 2>/dev/null || echo "0")
    main_pid=$(get_proc_pid "$PKG")

    if is_screen_on && is_a11y_truly_bound "$main_pid"; then
        # Screen is ON and AccessibilityService is bound: let it handle & consume the key first.
        # If it did not handle within 0.35s (e.g. lockscreen / OEM shield), fall back to Root trigger.
        sleep 0.35 2>/dev/null || sleep 1
        after_ts=$(cat "$LAST_TOGGLE_FILE" 2>/dev/null | tr -dc '0-9')
        if [ -n "$after_ts" ] && [ "$now_epoch" -gt 0 ]; then
            gap=$((after_ts - now_epoch))
            if [ "$gap" -ge -2 ] && [ "$gap" -le 2 ]; then
                return 0
            fi
        fi
        reason="亮屏兜底"
    else
        reason="息屏直达"
    fi

    # Immediately unfreeze app cgroup so ColorOS Hans cannot delay or drop the service start!
    main_pid=$(get_proc_pid "$PKG")
    protect_pid "$main_pid"

    cnt=$(cat "$KEYMON_COUNT_FILE" 2>/dev/null | tr -dc '0-9')
    [ -n "$cnt" ] || cnt=0
    if [ ! -f "$KEYMON_COUNT_FILE" ]; then
        touch "$KEYMON_COUNT_FILE" 2>/dev/null || true
        chmod 644 "$KEYMON_COUNT_FILE" 2>/dev/null || true
    fi
    echo "$((cnt + 1))" > "$KEYMON_COUNT_FILE" 2>/dev/null || true

    am start-foreground-service \
        -n "$REC_SVC" \
        -a "com.halna.voicediary.action.TOGGLE" \
        --ez extra_vibrate true \
        --es extra_trigger_source "root_keymon" >/dev/null 2>&1 || true

    log_event "[KEYMON] 音量组合键触发录音切换 ($reason)"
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
        case "$line" in
            *" 0001 0073 00000001") key="up"; act="down" ;;
            *" 0001 0073 00000000") key="up"; act="up" ;;
            *" 0001 0072 00000001") key="down"; act="down" ;;
            *" 0001 0072 00000000") key="down"; act="up" ;;
            *) continue ;;
        esac

        if [ "$act" = "up" ]; then
            if [ "$key" = "up" ]; then up_held=0; else down_held=0; fi
            continue
        fi

        # Parse kernel timestamp "[   12345.678901]" purely in shell (zero forks, 32-bit overflow safe)
        ts_part="${line%%]*}"
        ts_part="${ts_part#\[}"
        ts_part="${ts_part##* }"
        sec="${ts_part%%.*}"
        usec="${ts_part#*.}"
        ms="${usec%???}"
        ms="${ms#0}"
        ms="${ms#0}"
        [ -n "$ms" ] || ms=0
        [ -n "$sec" ] || sec=0

        if [ "$key" = "up" ]; then
            up_held=1
            up_sec="$sec"
            up_ms="$ms"
            other_held="$down_held"
            other_sec="$down_sec"
            other_ms="$down_ms"
        else
            down_held=1
            down_sec="$sec"
            down_ms="$ms"
            other_held="$up_held"
            other_sec="$up_sec"
            other_ms="$up_ms"
        fi

        [ "$other_held" = "1" ] || continue

        # Both keys must be pressed within 600ms (computed without sec*1000 32-bit overflow)
        dsec=$((sec - other_sec))
        if [ "$dsec" -lt -1 ] || [ "$dsec" -gt 1 ]; then
            continue
        fi
        diff_ms=$((dsec * 1000 + ms - other_ms))
        [ "$diff_ms" -lt 0 ] && diff_ms=$((-diff_ms))
        [ "$diff_ms" -le 600 ] || continue

        # Cooldown 1000ms since last combo trigger
        if [ "$last_trig_sec" -gt 0 ]; then
            tsec=$((sec - last_trig_sec))
            if [ "$tsec" -ge -1 ] && [ "$tsec" -le 1 ]; then
                tdiff=$((tsec * 1000 + ms - last_trig_ms))
                [ "$tdiff" -lt 0 ] && tdiff=$((-tdiff))
                [ "$tdiff" -ge 1000 ] || continue
            fi
        fi

        last_trig_sec="$sec"
        last_trig_ms="$ms"
        up_held=0
        down_held=0

        trigger_volume_combo &
    done
}

run_keymon_loop() {
    escape_app_cgroup
    stop_existing_keymon
    echo "$$" > "$KEYMON_PID_FILE" 2>/dev/null || true
    chmod 644 "$KEYMON_PID_FILE" 2>/dev/null || true

    devs=$(discover_volume_key_devices)
    if [ -z "$devs" ]; then
        log_event "[KEYMON] 未发现物理音量键设备，跳过息屏监听"
        rm -f "$KEYMON_PID_FILE" 2>/dev/null || true
        exit 0
    fi

    dev_names=""
    for d in $devs; do
        b="${d##*/}"
        if [ -z "$dev_names" ]; then dev_names="$b"; else dev_names="$dev_names,$b"; fi
    done
    if [ ! -f "$KEYMON_DEVS_FILE" ]; then
        touch "$KEYMON_DEVS_FILE" 2>/dev/null || true
        chmod 644 "$KEYMON_DEVS_FILE" 2>/dev/null || true
    fi
    echo "$dev_names" > "$KEYMON_DEVS_FILE" 2>/dev/null || true
    log_event "[KEYMON] 息屏音量键监听已启动 ($dev_names)"

    fifo="/data/local/tmp/shengji_keymon_$$.fifo"
    rm -f "$fifo" 2>/dev/null || true
    if mkfifo "$fifo" 2>/dev/null || mknod "$fifo" p 2>/dev/null; then
        exec 3<>"$fifo"
        child_pids=""
        for d in $devs; do
            getevent -t "$d" >&3 2>/dev/null &
            child_pids="$child_pids $!"
        done
        echo "$child_pids" > "$KEYMON_CHILDREN_FILE" 2>/dev/null || true
        trap 'for cp in $child_pids; do kill "$cp" 2>/dev/null || true; done; rm -f "$fifo" "$KEYMON_PID_FILE" "$KEYMON_CHILDREN_FILE" 2>/dev/null || true; exit 0' TERM INT EXIT
        consume_keymon_stream <&3
    else
        trap 'rm -f "$KEYMON_PID_FILE" "$KEYMON_CHILDREN_FILE" 2>/dev/null || true; exit 0' TERM INT EXIT
        (
            for d in $devs; do
                getevent -t "$d" 2>/dev/null &
            done
            wait
        ) | consume_keymon_stream
    fi
}

ensure_keymon_running() {
    if [ -r "$KEYMON_PID_FILE" ]; then
        kp=$(cat "$KEYMON_PID_FILE" 2>/dev/null | tr -dc '0-9')
        if is_keymon_pid_alive "$kp"; then
            return 0
        fi
    fi
    now_ts=$(date '+%s' 2>/dev/null || echo "0")
    if [ $((now_ts - LAST_KEYMON_START_TS)) -lt 15 ]; then
        return 0
    fi
    LAST_KEYMON_START_TS="$now_ts"
    if [ -r "$SELF_SCRIPT" ]; then
        setsid /system/bin/sh "$SELF_SCRIPT" --keymon --data-dir "$DATA_DIR" </dev/null >/dev/null 2>&1 &
    fi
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

    if [ "$reported_running" = "1" ]; then
        ensure_keymon_running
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

if [ "$KEYMON_ONLY" = "1" ]; then
    run_keymon_loop
    exit 0
fi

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

trap 'stop_existing_keymon; write_status 0 "" "" 0 0 ""; rm -f "$PID_FILE" 2>/dev/null || true; exit 0' TERM INT

log_event "[START] Root 保活守护 v$SCRIPT_VERSION 已启动 (mode=$MODE, pid=$$, cg=$(read_self_cgroup))"
ensure_keymon_running

while true; do
    if [ -f "$ENABLED_FILE" ]; then
        en=$(cat "$ENABLED_FILE" 2>/dev/null | tr -dc '01')
        if [ "$en" = "0" ]; then
            stop_existing_keymon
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
