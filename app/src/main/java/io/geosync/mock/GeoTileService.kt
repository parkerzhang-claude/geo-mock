package io.geosync.mock

import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: one tap start / stop, like a VPN toggle. */
class GeoTileService : TileService() {
    override fun onStartListening() = refresh()

    override fun onClick() {
        if (SyncRepo.state.value.running) {
            MockSyncService.stop(this)
        } else {
            try {
                MockSyncService.start(this)
            } catch (e: ForegroundServiceStartNotAllowedException) {
                // Background FGS start refused: go through an invisible activity (visible-activity exemption).
                GLog.e("tile start refused, using trampoline", e)
                val pi = PendingIntent.getActivity(this, 0, Intent(this, StartActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
                if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(pi) else legacyCollapse()
            }
        }
        refresh()
    }

    // Only called when SDK_INT < 34, where the Intent overload still works (lint cannot see the guard).
    @Suppress("DEPRECATION")
    @android.annotation.SuppressLint("StartActivityAndCollapseDeprecated")
    private fun legacyCollapse() =
        startActivityAndCollapse(Intent(this, StartActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    private fun refresh() {
        val tile = qsTile ?: return
        val st = SyncRepo.state.value
        tile.state = if (st.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Geo Mock"
        tile.subtitle = when (st.phase) {
            Phase.UNCONFIGURED -> "未配置地址"
            Phase.LIVE -> "已开启"
            Phase.CONNECTING -> "连接中"
            Phase.STALE -> "数据中断"
            Phase.ERROR -> "重试中"
            Phase.STOPPED -> "已关闭"
        }
        tile.updateTile()
    }
}
