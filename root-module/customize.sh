#!/system/bin/sh
ui_print "========================================"
ui_print "  声记 Root 强力保活守护 (v1.3.24)"
ui_print "  兼容 Magisk / KernelSU / APatch"
ui_print "========================================"
ui_print "- 锁定主进程与 :shortcut 无障碍 OOM -900"
ui_print "- 自动解除 ColorOS 墓碑冻结 & 维护系统白名单"
ui_print "- 录音中途被杀自动续录 · 无障碍掉线自动重连"
ui_print "- 严格保留李跳跳等其他已启用的无障碍服务"

set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/service.sh" 0 0 0755
set_perm "$MODPATH/uninstall.sh" 0 0 0755
set_perm "$MODPATH/shengji_watchdog.sh" 0 0 0755

ui_print "- 安装完成，重启后将自动在后台静默接管守护"
