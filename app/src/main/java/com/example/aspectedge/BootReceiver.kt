package com.example.aspectedge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        val (prefs, _) = RuleConfig.openModulePrefs(context)
        RuleConfig.ensureSecret(prefs)
        RuleConfig.renewAllBridgeVisibilities(context, prefs)

        // 检查异常重启/死机是否遗留了备份与刷新率锁，有则自动还原
        val pending = goAsync()
        ScriptController.cleanupResidueIfNeeded(context) {
            try {
                pending.finish()
            } catch (_: Throwable) {
            }
        }
    }
}
