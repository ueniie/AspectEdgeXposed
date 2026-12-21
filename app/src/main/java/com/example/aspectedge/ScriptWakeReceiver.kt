package com.example.aspectedge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 显式回退通道：当目标应用被强行停止或设备重启导致 grantUriPermission 被系统撤销时，
 * HookEntry 自动改走此通道唤醒本模块，立即恢复 URI 包可见性授权并直接转交状态机。
 */
class ScriptWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        if (context == null || intent?.action != RuleConfig.ACTION_VISIBILITY_FALLBACK) return

        val (prefs, _) = RuleConfig.openModulePrefs(context)
        val expectedSecret = RuleConfig.readSecret(prefs)
        val incomingSecret = intent.getStringExtra(ScriptBridgeProvider.EXTRA_SECRET) ?: ""
        if (expectedSecret.isEmpty() || incomingSecret != expectedSecret) return

        val pkg = intent.getStringExtra(ScriptBridgeProvider.EXTRA_PKG) ?: return
        val pid = intent.getIntExtra(ScriptBridgeProvider.EXTRA_PID, -1)
        if (pid <= 0) return

        val visible = intent.getBooleanExtra(ScriptBridgeProvider.EXTRA_VISIBLE, false)
        if (visible && !RuleConfig.isScriptEnabled(prefs, pkg)) return

        // 先为调用方恢复 ContentProvider 包可见性，使后续上报直接走高速 Binder Provider 通道
        if (RuleConfig.isScriptEnabled(prefs, pkg)) {
            RuleConfig.grantBridgeVisibility(context, pkg)
        }

        val token = intent.getBundleExtra(ScriptBridgeProvider.EXTRA_TOKEN_BUNDLE)
            ?.getBinder(ScriptBridgeProvider.EXTRA_TOKEN)

        ScriptController.onAppVisibilityChanged(context, pkg, pid, visible, token)
    }
}
