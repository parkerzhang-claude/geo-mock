package io.geosync.mock

import android.app.Activity
import android.os.Bundle

/** Invisible trampoline used by the tile when Android refuses a background foreground-service start. */
class StartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        MockSyncService.start(this)
        finish()
    }
}
