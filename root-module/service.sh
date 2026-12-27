#!/system/bin/sh
MODDIR=${0%/*}

# Wait for Android boot completion
while [ "$(getprop sys.boot_completed)" != "1" ]; do
    sleep 2
done

# Wait for first user unlock (FBE / Credential-Encrypted storage ready)
tries=0
while [ ! -d "/sdcard/Android" ] && [ "$tries" -lt 180 ]; do
    sleep 2
    tries=$((tries + 1))
done

sleep 3

# Launch single-instance external watchdog detached from init script
setsid /system/bin/sh "$MODDIR/shengji_watchdog.sh" --mode module --replace </dev/null >/dev/null 2>&1 &
