package com.halna.voicediary.recording

import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings Tile in Android's notification shade for 1-tap recording toggle from anywhere.
 */
class QuickRecordTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = applicationContext as? com.halna.voicediary.VoiceDiaryApp
        if (app?.hasRepository() == true && app.repository.prefs.keepAliveEnabled) {
            KeepAliveService.start(applicationContext)
        }
        RecordingForegroundService.toggle(applicationContext, vibrate = true)
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val recording = RecordingStateHolder.state.value.isRecording
        tile.state = if (recording) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "声记"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (recording) "正在加密录音" else "点击开始录音"
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, QuickRecordTileService::class.java)
                )
            }
        }
    }
}
