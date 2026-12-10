package com.troly.liquid3d

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == "android.intent.action.QUICKBOOT_POWERON" ||
            action == "com.htc.intent.action.QUICKBOOT_POWERON"
        ) {
            val prefs = context.getSharedPreferences(NativeTtsEngine.PREFS_NAME, Context.MODE_PRIVATE)
            val lockscreenEnabled = prefs.getBoolean("lockscreen_assistant", true)
            val hotwordEnabled = if (prefs.contains(AssistantForegroundService.KEY_HOTWORD_ENABLED)) {
                prefs.getBoolean(AssistantForegroundService.KEY_HOTWORD_ENABLED, false)
            } else {
                prefs.getBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, false)
            }
            prefs.edit()
                .putBoolean(AssistantForegroundService.KEY_HOTWORD_ENABLED, hotwordEnabled)
                .putBoolean(AssistantQuickSettingsTileService.KEY_ASSISTANT_TILE_ENABLED, hotwordEnabled)
                .apply()
            AssistantQuickSettingsTileService.refreshTile(context)

            if (lockscreenEnabled || hotwordEnabled) {
                try {
                    val svc = Intent(context, AssistantForegroundService::class.java).apply {
                        if (hotwordEnabled) {
                            this.action = AssistantForegroundService.ACTION_START_HOTWORD
                        }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(svc)
                    } else {
                        context.startService(svc)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}
