package com.tvcam.overlay.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.tvcam.overlay.data.ConfigStore
import com.tvcam.overlay.overlay.OverlayService

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED || action == "android.intent.action.QUICKBOOT_POWERON") {
            val config = ConfigStore(context).get()
            if (config.autoStartOnBoot) {
                OverlayService.start(context, fromBoot = true)
            }
        }
    }
}
