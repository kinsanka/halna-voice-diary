#!/system/bin/sh
MODDIR=${0%/*}
if [ -x "$MODDIR/shengji_watchdog.sh" ]; then
    /system/bin/sh "$MODDIR/shengji_watchdog.sh" --stop >/dev/null 2>&1 || true
fi
rm -f /data/local/tmp/shengji_keepalive.pid 2>/dev/null || true
