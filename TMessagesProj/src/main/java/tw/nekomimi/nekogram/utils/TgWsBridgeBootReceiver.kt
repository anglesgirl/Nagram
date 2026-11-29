package tw.nekomimi.nekogram.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts the built-in WS bridge after a device reboot, if the toggle is on.
 * (RECEIVE_BOOT_COMPLETED is already declared in the manifest.)
 */
class TgWsBridgeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) {
            return
        }
        try {
            if (TgWsBridge.isEnabled()) {
                Log.i("TgWsBridgeBoot", "Boot completed, bridge toggle is on, starting service")
                TgWsBridgeService.start(context)
            }
        } catch (e: Throwable) {
            Log.w("TgWsBridgeBoot", "Boot restart failed", e)
        }
    }
}
