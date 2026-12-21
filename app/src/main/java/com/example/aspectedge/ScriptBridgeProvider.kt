package com.example.aspectedge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle

class ScriptBridgeProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.example.aspectedge.scriptbridge"
        val CONTENT_URI: Uri = Uri.parse("content://$AUTHORITY/state")
        const val METHOD_VISIBILITY = "vis"
        const val EXTRA_VISIBLE = "v"
        const val EXTRA_TOKEN = "t"
        const val EXTRA_PKG = "p"
        const val EXTRA_PID = "pid"
        const val EXTRA_SECRET = "sec"
        const val EXTRA_TOKEN_BUNDLE = "tb"
    }

    override fun onCreate(): Boolean {
        context?.let { ScriptController.ensureInitialized(it) }
        return true
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_VISIBILITY) return null
        val ctx = context ?: return null
        val pkg = arg ?: return null
        val ex = extras ?: return null

        // 严格核验调用方 UID 与包名一致
        val callingUid = Binder.getCallingUid()
        val callingPid = Binder.getCallingPid()
        val pkgs = ctx.packageManager.getPackagesForUid(callingUid) ?: return null
        if (pkg !in pkgs) return null

        val visible = ex.getBoolean(EXTRA_VISIBLE, false)
        val token = ex.getBinder(EXTRA_TOKEN)

        val (prefs, _) = RuleConfig.openModulePrefs(ctx)
        // 放行 visible = false，确保刚通过热更新取消勾选脚本时仍能正常清理会话
        if (visible && !RuleConfig.isScriptEnabled(prefs, pkg)) return null

        val identity = Binder.clearCallingIdentity()
        try {
            ScriptController.onAppVisibilityChanged(ctx, pkg, callingPid, visible, token)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        return Bundle.EMPTY
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0
}
