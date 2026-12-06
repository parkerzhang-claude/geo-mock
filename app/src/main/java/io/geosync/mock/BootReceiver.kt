package io.geosync.mock

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 0.2.3 (Claude 2026-12-04): resume sync after reboot / app update if the user left it running.
 * specialUse FGS may be started from BOOT_COMPLETED (Android 15 restricts only dataSync/camera/media/phone/mic types).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (ConfigRepo.wantRunning(ctx) && !SyncRepo.state.value.running) MockSyncService.start(ctx)
            } catch (e: Exception) {
                GLog.e("boot auto-start failed", e)
            } finally {
                pending.finish()
            }
        }
    }
}
