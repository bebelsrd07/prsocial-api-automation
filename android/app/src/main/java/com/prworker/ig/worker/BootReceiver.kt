package com.prworker.ig.worker

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.prworker.ig.AppCore

/** Redemarrage apres reboot du telephone, uniquement si l'utilisateur l'a active. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            AppCore.init(context)
            if (AppCore.store.autoStartOnBoot && AppCore.store.getToken().isNotBlank()) {
                AppCore.engine.start()
                WorkerService.start(context)
            }
        } catch (e: Exception) {
            // Ne jamais faire planter le boot pour l'app.
        }
    }
}
