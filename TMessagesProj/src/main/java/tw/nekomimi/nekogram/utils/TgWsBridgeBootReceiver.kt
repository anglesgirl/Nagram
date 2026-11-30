package tw.nekomimi.nekogram.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restarts the built-in WS bridge after a device reboot or an app update,
 * if the toggle is on. (RECEIVE_BOOT_COMPLETED is already declared in the
 * manifest. MY_PACKAGE_REPLACED needs no permission; the receiver is
 * not exported, which is required for that broadcast.)
 */
class TgWsBridgeBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            return
        }
        try {
            if (TgWsBridge.isEnabled()) {
                Log.i("TgWsBridgeBoot", "$action, bridge toggle is on, starting service")
                TgWsBridgeService.start(context)
            }
        } catch (e: Throwable) {
            Log.w("TgWsBridgeBoot", "Bridge restart failed", e)
        }
    }
}
