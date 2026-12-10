package com.creeperof.blink.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.creeperof.blink.data.AppSettingsStore

/**
 * Restores Blink background resident guardian, LAN File Share, and Clipboard Sync on device boot
 * (`BOOT_COMPLETED`) or after an in-place APK update (`MY_PACKAGE_REPLACED`).
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action.orEmpty()
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON",
            "com.htc.intent.action.QUICKBOOT_POWERON" -> {
                if (AppSettingsStore(context).bootAutoStart) {
                    BlinkResidentService.restoreSavedBackgroundServices(context, fromBoot = true)
                }
            }
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                BlinkResidentService.restoreSavedBackgroundServices(context, fromBoot = false)
            }
        }
    }
}
