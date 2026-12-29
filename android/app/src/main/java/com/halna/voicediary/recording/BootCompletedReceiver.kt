package com.halna.voicediary.recording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.halna.voicediary.VoiceDiaryApp

/**
 * Restores background keep-alive resident service, refreshes the Quick Settings tile,
 * and retries any pending encrypted uploads after device reboot or app update.
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        val app = context.applicationContext as? VoiceDiaryApp ?: return
        if (app.hasRepository()) {
            val prefs = app.repository.prefs
            val appCtx = context.applicationContext
            RootWatchdogManager.setKeepAliveFlag(appCtx, prefs.keepAliveEnabled)
            RootWatchdogManager.setFootprintsFlag(appCtx, prefs.automaticFootprints.value)
            if (prefs.keepAliveEnabled) {
                KeepAliveService.start(appCtx)
            }
            if (prefs.automaticFootprints.value) {
                FootprintService.restoreIfNeeded(appCtx)
            }
            app.repository.triggerSync()
            if (prefs.rootKeepAliveEnabled) {
                val pending = goAsync()
                Thread({
                    try {
                        RootWatchdogManager.ensureStartedIfEnabled(appCtx, true)
                    } finally {
                        runCatching { pending.finish() }
                    }
                }, "vd-root-boot").start()
            }
        }
        QuickRecordTileService.requestSync(context.applicationContext)
    }
}
