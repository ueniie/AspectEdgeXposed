package com.example.aspectedge

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import java.security.SecureRandom
import java.util.regex.Pattern

data class AppRule(
    val layoutEnabled: Boolean,
    val scriptEnabled: Boolean,
    val width: Int,
    val height: Int,
    val offsetX: Int,
    val offsetY: Int,
    val alignStep: Int,         // 1, 2, 4, 8
    val orientMode: Int,        // 0=全部, 1=仅横屏, 2=仅竖屏
    val surfaceScalePct: Int,   // 0=关闭, 50..100=SurfaceHolder.setFixedSize 缩放百分比
    val actFilterMode: Int,     // 0=全部, 1=黑名单正则, 2=白名单正则
    val actRegex: String,
    val flags: Int
) {
    val autoMatchOrientation: Boolean get() = (flags and RuleConfig.FLAG_AUTO_ORIENT) != 0
    val cropWindowInsets: Boolean get() = (flags and RuleConfig.FLAG_CROP_INSETS) != 0
    val imeShiftUp: Boolean get() = (flags and RuleConfig.FLAG_IME_SHIFT) != 0
    val fixSysBarIcons: Boolean get() = (flags and RuleConfig.FLAG_FIX_SYSBAR_ICONS) != 0
    val touchBlockers: Boolean get() = (flags and RuleConfig.FLAG_TOUCH_BLOCKERS) != 0
    val spoofDisplayMetrics: Boolean get() = (flags and RuleConfig.FLAG_SPOOF_METRICS) != 0
    val gestureExclusion: Boolean get() = (flags and RuleConfig.FLAG_GESTURE_EXCLUSION) != 0
    val hotReload: Boolean get() = (flags and RuleConfig.FLAG_HOT_RELOAD) != 0

    val hasValidLayout: Boolean get() = layoutEnabled && width > 0 && height > 0
    val anyEnabled: Boolean get() = hasValidLayout || scriptEnabled

    private val compiledPattern: Pattern? by lazy {
        if (actFilterMode == RuleConfig.ACT_FILTER_ALL || actRegex.isBlank()) {
            null
        } else {
            try {
                Pattern.compile(actRegex)
            } catch (_: Throwable) {
                null
            }
        }
    }

    fun matchesActivity(className: String): Boolean {
        val p = compiledPattern ?: return true
        val hit = p.matcher(className).find()
        return when (actFilterMode) {
            RuleConfig.ACT_FILTER_BLACKLIST -> !hit
            RuleConfig.ACT_FILTER_WHITELIST -> hit
            else -> true
        }
    }
}

object RuleConfig {
    const val MODULE_PKG = "com.example.aspectedge"
    const val PREFS_NAME = "aspect_edge_v2"
    const val ACTION_HOT_RELOAD = "com.example.aspectedge.ACTION_HOT_RELOAD"
    const val ACTION_VISIBILITY_FALLBACK = "com.example.aspectedge.ACTION_VISIBILITY_FALLBACK"

    const val ORIENT_ALL = 0
    const val ORIENT_LANDSCAPE_ONLY = 1
    const val ORIENT_PORTRAIT_ONLY = 2

    const val ACT_FILTER_ALL = 0
    const val ACT_FILTER_BLACKLIST = 1
    const val ACT_FILTER_WHITELIST = 2

    const val FLAG_AUTO_ORIENT = 1 shl 0
    const val FLAG_CROP_INSETS = 1 shl 1
    const val FLAG_IME_SHIFT = 1 shl 2
    const val FLAG_FIX_SYSBAR_ICONS = 1 shl 3
    const val FLAG_TOUCH_BLOCKERS = 1 shl 4
    const val FLAG_SPOOF_METRICS = 1 shl 5
    const val FLAG_GESTURE_EXCLUSION = 1 shl 6
    const val FLAG_HOT_RELOAD = 1 shl 7

    const val DEFAULT_FLAGS =
        FLAG_AUTO_ORIENT or
            FLAG_CROP_INSETS or
            FLAG_IME_SHIFT or
            FLAG_FIX_SYSBAR_ICONS or
            FLAG_TOUCH_BLOCKERS

    const val DEFAULT_WIDTH = 1600
    const val DEFAULT_HEIGHT = 900
    const val DEFAULT_ALIGN = 2

    private const val K_SECRET = "__ae_ipc_secret"
    private const val K_LAYOUT = "e_"
    private const val K_SCRIPT = "s_"
    private const val K_W = "w_"
    private const val K_H = "h_"
    private const val K_OX = "ox_"
    private const val K_OY = "oy_"
    private const val K_ALIGN = "al_"
    private const val K_OM = "om_"
    private const val K_SF = "sf_"
    private const val K_AM = "am_"
    private const val K_AR = "ar_"
    private const val K_FL = "fl_"

    fun ensureSecret(prefs: SharedPreferences): String {
        val existing = prefs.getString(K_SECRET, null)
        if (!existing.isNullOrEmpty() && existing.length >= 32) return existing
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            sb.append(Character.forDigit(v ushr 4, 16))
            sb.append(Character.forDigit(v and 0x0F, 16))
        }
        val secret = sb.toString()
        prefs.edit().putString(K_SECRET, secret).commit()
        return secret
    }

    fun readSecret(prefs: SharedPreferences): String {
        return prefs.getString(K_SECRET, "") ?: ""
    }

    fun isAnyEnabled(prefs: SharedPreferences, pkg: String): Boolean {
        return prefs.getBoolean(K_LAYOUT + pkg, false) || prefs.getBoolean(K_SCRIPT + pkg, false)
    }

    fun isScriptEnabled(prefs: SharedPreferences, pkg: String): Boolean {
        return prefs.getBoolean(K_SCRIPT + pkg, false)
    }

    fun read(prefs: SharedPreferences, pkg: String): AppRule {
        val layoutEnabled = prefs.getBoolean(K_LAYOUT + pkg, false)
        val scriptEnabled = prefs.getBoolean(K_SCRIPT + pkg, false)
        if (!layoutEnabled && !scriptEnabled) {
            return defaultDisabledRule()
        }
        return readRawForUi(prefs, pkg)
    }

    fun readRawForUi(prefs: SharedPreferences, pkg: String): AppRule {
        val align = prefs.getInt(K_ALIGN + pkg, DEFAULT_ALIGN)
        val safeAlign = when (align) {
            1, 2, 4, 8 -> align
            else -> DEFAULT_ALIGN
        }
        val sf = prefs.getInt(K_SF + pkg, 0)
        val safeSf = if (sf in 50..100) sf else 0
        return AppRule(
            layoutEnabled = prefs.getBoolean(K_LAYOUT + pkg, false),
            scriptEnabled = prefs.getBoolean(K_SCRIPT + pkg, false),
            width = prefs.getInt(K_W + pkg, DEFAULT_WIDTH).coerceAtLeast(1),
            height = prefs.getInt(K_H + pkg, DEFAULT_HEIGHT).coerceAtLeast(1),
            offsetX = prefs.getInt(K_OX + pkg, 0),
            offsetY = prefs.getInt(K_OY + pkg, 0),
            alignStep = safeAlign,
            orientMode = prefs.getInt(K_OM + pkg, ORIENT_ALL).coerceIn(0, 2),
            surfaceScalePct = safeSf,
            actFilterMode = prefs.getInt(K_AM + pkg, ACT_FILTER_ALL).coerceIn(0, 2),
            actRegex = prefs.getString(K_AR + pkg, "") ?: "",
            flags = prefs.getInt(K_FL + pkg, DEFAULT_FLAGS)
        )
    }

    fun save(prefs: SharedPreferences, pkg: String, rule: AppRule): Boolean {
        ensureSecret(prefs)
        return prefs.edit()
            .putBoolean(K_LAYOUT + pkg, rule.layoutEnabled)
            .putBoolean(K_SCRIPT + pkg, rule.scriptEnabled)
            .putInt(K_W + pkg, rule.width)
            .putInt(K_H + pkg, rule.height)
            .putInt(K_OX + pkg, rule.offsetX)
            .putInt(K_OY + pkg, rule.offsetY)
            .putInt(K_ALIGN + pkg, rule.alignStep)
            .putInt(K_OM + pkg, rule.orientMode)
            .putInt(K_SF + pkg, rule.surfaceScalePct)
            .putInt(K_AM + pkg, rule.actFilterMode)
            .putString(K_AR + pkg, rule.actRegex)
            .putInt(K_FL + pkg, rule.flags)
            .commit()
    }

    fun getAllScriptPackages(prefs: SharedPreferences): Set<String> {
        val out = HashSet<String>()
        for ((k, v) in prefs.all) {
            if (k.startsWith(K_SCRIPT) && v == true) {
                out.add(k.substring(K_SCRIPT.length))
            }
        }
        return out
    }

    fun grantBridgeVisibility(context: Context, pkg: String) {
        try {
            context.grantUriPermission(
                pkg,
                ScriptBridgeProvider.CONTENT_URI,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: Throwable) {
        }
    }

    fun renewAllBridgeVisibilities(context: Context, prefs: SharedPreferences) {
        val uri: Uri = ScriptBridgeProvider.CONTENT_URI
        for (pkg in getAllScriptPackages(prefs)) {
            try {
                context.grantUriPermission(pkg, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {
            }
        }
    }

    fun toHotReloadIntent(pkg: String, rule: AppRule, secret: String): Intent {
        return Intent(ACTION_HOT_RELOAD).apply {
            setPackage(pkg)
            putExtra("sec", secret)
            putExtra("e", rule.layoutEnabled)
            putExtra("s", rule.scriptEnabled)
            putExtra("w", rule.width)
            putExtra("h", rule.height)
            putExtra("ox", rule.offsetX)
            putExtra("oy", rule.offsetY)
            putExtra("al", rule.alignStep)
            putExtra("om", rule.orientMode)
            putExtra("sf", rule.surfaceScalePct)
            putExtra("am", rule.actFilterMode)
            putExtra("ar", rule.actRegex)
            putExtra("fl", rule.flags)
        }
    }

    fun fromHotReloadIntent(intent: Intent, expectedSecret: String): AppRule? {
        if (intent.action != ACTION_HOT_RELOAD) return null
        if (expectedSecret.isEmpty() || intent.getStringExtra("sec") != expectedSecret) return null
        val align = intent.getIntExtra("al", DEFAULT_ALIGN)
        val sf = intent.getIntExtra("sf", 0)
        return AppRule(
            layoutEnabled = intent.getBooleanExtra("e", false),
            scriptEnabled = intent.getBooleanExtra("s", false),
            width = intent.getIntExtra("w", DEFAULT_WIDTH).coerceAtLeast(1),
            height = intent.getIntExtra("h", DEFAULT_HEIGHT).coerceAtLeast(1),
            offsetX = intent.getIntExtra("ox", 0),
            offsetY = intent.getIntExtra("oy", 0),
            alignStep = if (align in intArrayOf(1, 2, 4, 8)) align else DEFAULT_ALIGN,
            orientMode = intent.getIntExtra("om", ORIENT_ALL).coerceIn(0, 2),
            surfaceScalePct = if (sf in 50..100) sf else 0,
            actFilterMode = intent.getIntExtra("am", ACT_FILTER_ALL).coerceIn(0, 2),
            actRegex = intent.getStringExtra("ar") ?: "",
            flags = intent.getIntExtra("fl", DEFAULT_FLAGS)
        )
    }

    @Suppress("DEPRECATION")
    fun openModulePrefs(context: Context): Pair<SharedPreferences, Boolean> {
        return try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE) to true
        } catch (_: SecurityException) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) to false
        }
    }

    private fun defaultDisabledRule() = AppRule(
        layoutEnabled = false,
        scriptEnabled = false,
        width = DEFAULT_WIDTH,
        height = DEFAULT_HEIGHT,
        offsetX = 0,
        offsetY = 0,
        alignStep = DEFAULT_ALIGN,
        orientMode = ORIENT_ALL,
        surfaceScalePct = 0,
        actFilterMode = ACT_FILTER_ALL,
        actRegex = "",
        flags = DEFAULT_FLAGS
    )
}
