package com.example.aspectedge

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowMetrics
import android.widget.FrameLayout
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class HookEntry : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "[AspectEdge]"
        private const val FIGHT_WINDOW_MS = 1500L
        private const val FIGHT_MAX_COUNT = 8

        private val NON_UI_PROCESS_SUFFIXES = arrayOf(
            ":sandboxed_process",
            ":privileged_process",
            ":webview_service",
            ":push",
            ":pushservice",
            ":xg_vip_service",
            ":channel",
            ":daemon",
            ":download",
            ":report",
            ":crash",
            ":bugly",
            ":metric",
            ":ims"
        )
    }

    /** 极简零绘制黑边占位 View：不创建 ListenerInfo，零绘制，直接消费黑边触控以维持多指分离 */
    private class TouchBlockerView(context: Context) : View(context) {
        init {
            setWillNotDraw(true)
            background = null
            isFocusable = false
            isFocusableInTouchMode = false
            isSaveEnabled = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
        }

        override fun dispatchTouchEvent(event: MotionEvent): Boolean = true
        override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean = true
    }

    /** 内部对 View / Activity 全部采用 WeakReference，杜绝 WeakHashMap 值强引用键导致的内存泄漏 */
    private class DecorState(
        val activityRef: WeakReference<Activity>,
        val decorViewRef: WeakReference<ViewGroup>,
        val containerRef: WeakReference<View>,
        val originalBackground: Drawable?,
        val origWidth: Int,
        val origHeight: Int,
        val origGravity: Int,
        val origLeftMargin: Int,
        val origTopMargin: Int,
        val origRightMargin: Int,
        val origBottomMargin: Int,
        val origSplittingEnabled: Boolean
    ) {
        var isActive: Boolean = false
        var lastDw: Int = -1
        var lastDh: Int = -1
        var lastRealW: Int = -1
        var lastRealH: Int = -1
        var lastRotation: Int = -1
        var lastImeActive: Boolean = false
        var lastImeInsetBottom: Int = -1
        var lastRuleRef: AppRule? = null

        val appliedRect = Rect()
        var expectedLpW: Int = -1
        var expectedLpH: Int = -1
        var expectedLeft: Int = 0
        var expectedTop: Int = 0
        var expectedRight: Int = 0
        var expectedBottom: Int = 0

        var insetLeft: Int = 0
        var insetTop: Int = 0
        var insetRight: Int = 0
        var insetBottom: Int = 0

        // 0=top, 1=bottom, 2=left, 3=right
        val blockerRefs = arrayOfNulls<WeakReference<TouchBlockerView>>(4)

        var preDrawInstalled: Boolean = false
        var preDrawListener: ViewTreeObserver.OnPreDrawListener? = null
        var cancelledFirstPreDraw: Boolean = false

        var sysBarSaved: Boolean = false
        var origSysBarAppearance: Int = 0
        var origSysUiVis: Int = 0
        var sysBarModified: Boolean = false
        var gestureExclusionApplied: Boolean = false

        var fightWindowStartMs: Long = 0L
        var fightCount: Int = 0
        var circuitBroken: Boolean = false
        var pendingReapply: Boolean = false
    }

    private class SurfaceScaleState {
        var fixedW: Int = 0
        var fixedH: Int = 0
    }

    @Volatile
    private var targetPkg: String = ""

    @Volatile
    private var ipcSecret: String = ""

    @Volatile
    private var currentRule: AppRule? = null

    @Volatile
    private var realLongSide: Int = 0

    @Volatile
    private var realShortSide: Int = 0

    private val bypassSpoof = ThreadLocal<Boolean>()
    private val inInternalSurfaceScale = ThreadLocal<Boolean>()

    private val hookedMethods = Collections.newSetFromMap(ConcurrentHashMap<Method, Boolean>())
    private val decorStates = Collections.synchronizedMap(WeakHashMap<View, DecorState>())
    private val containerStates = Collections.synchronizedMap(WeakHashMap<View, DecorState>())
    private val surfaceStates = Collections.synchronizedMap(WeakHashMap<SurfaceView, SurfaceScaleState>())
    private val holderToSurfaceView =
        Collections.synchronizedMap(WeakHashMap<SurfaceHolder, WeakReference<SurfaceView>>())
    private val trackedActivities = Collections.synchronizedMap(WeakHashMap<Activity, Boolean>())
    private val translucentClassCache = ConcurrentHashMap<Class<*>, Boolean>()

    // 可见性状态机（严格按进程内 started Activity 集合翻转上报）
    private val visLock = Any()
    private val visibleActivities = WeakHashMap<Activity, Boolean>()
    private var lastReportedVisible: Boolean = false
    private val processToken = Binder()
    private val reportExecutor by lazy {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "AspectEdge-VisReport").apply { isDaemon = true }
        }
    }

    @Volatile
    private var hotReloadRegistered: Boolean = false

    @Volatile
    private var appContextRef: Context? = null

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (!lpparam.isFirstApplication) return
        val pkg = lpparam.packageName
        if (pkg == RuleConfig.MODULE_PKG) return
        if (isNonUiProcess(lpparam.processName)) return

        // 启动时只读取一次扁平配置，零 JSON 解析、运行期零 prefs.reload()
        val rule: AppRule
        val secret: String
        try {
            val prefs = XSharedPreferences(RuleConfig.MODULE_PKG, RuleConfig.PREFS_NAME)
            rule = RuleConfig.read(prefs, pkg)
            secret = RuleConfig.readSecret(prefs)
        } catch (_: Throwable) {
            return
        }
        if (!rule.anyEnabled) return

        targetPkg = pkg
        ipcSecret = secret
        currentRule = rule

        val needLayout = rule.hasValidLayout || rule.hotReload
        val needVis = rule.scriptEnabled || rule.hotReload

        // 统一挂载 Activity 生命周期，确保 onStart / onDestroy 不会重复 Hook 丢失回调
        hookActivityUnifiedLifecycle(enableLayout = needLayout, enableVis = needVis)

        if (needLayout) {
            if (rule.spoofDisplayMetrics) {
                hookDisplayAndWindowMetrics(lpparam.classLoader)
            }
            if (rule.surfaceScalePct in 50..100 || rule.hotReload) {
                hookSurfaceViewScaling()
            }
        }
    }

    private fun isNonUiProcess(processName: String?): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && Process.isIsolated()) {
            return true
        }
        if (processName.isNullOrEmpty()) return false
        val colonIdx = processName.indexOf(':')
        if (colonIdx < 0) return false
        val suffix = processName.substring(colonIdx).lowercase()
        for (s in NON_UI_PROCESS_SUFFIXES) {
            if (suffix.startsWith(s)) return true
        }
        return false
    }

    // =========================================================================
    // 1. 统一 Activity 生命周期（布局 + 首帧防闪烁 + 可见性上报 + 销毁清理）
    // =========================================================================

    private fun hookActivityUnifiedLifecycle(enableLayout: Boolean, enableVis: Boolean) {
        val actCls = Activity::class.java

        if (enableLayout) {
            // onPostCreate: setContentView 通常已完成且在首帧提交之前，尽早设黑底并挂载 OnPreDraw
            hook1(actCls, "onPostCreate", Bundle::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    onActivityReadyForLayout(activity, isEarly = true)
                }
            })

            hook0(actCls, "onPostResume", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    onActivityReadyForLayout(activity, isEarly = false)
                }
            })

            hook1(actCls, "onConfigurationChanged", Configuration::class.java, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    val decorView = activity.window?.decorView ?: return
                    val state = decorStates[decorView] ?: return
                    state.circuitBroken = false
                    state.fightCount = 0
                    decorView.post { evaluateAndApply(activity, state, force = true) }
                }
            })
        }

        // 单一 onStart Hook：同时承接布局兜底与可见性上报，彻底避免重复 Hook 被忽略
        hook0(actCls, "onStart", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (appContextRef == null) {
                    appContextRef = activity.applicationContext
                }
                if (enableLayout) {
                    onActivityReadyForLayout(activity, isEarly = false)
                }
                if (enableVis) {
                    updateActivityVisibility(activity, visible = true)
                }
            }
        })

        if (enableVis) {
            hook0(actCls, "onStop", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.thisObject as? Activity ?: return
                    updateActivityVisibility(activity, visible = false)
                }
            })
        }

        // 统一 onDestroy：同步处理可见性退出与状态表清理
        hook0(actCls, "onDestroy", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity ?: return
                if (enableVis) {
                    updateActivityVisibility(activity, visible = false)
                }
                if (enableLayout) {
                    cleanupDestroyedActivity(activity)
                }
            }
        })
    }

    private fun cleanupDestroyedActivity(activity: Activity) {
        trackedActivities.remove(activity)
        val decorView = activity.window?.decorView ?: return
        val state = decorStates.remove(decorView) ?: return
        removePreDrawListener(state)
        state.containerRef.get()?.let { containerStates.remove(it) }
    }

    private fun onActivityReadyForLayout(activity: Activity, isEarly: Boolean) {
        val rule = currentRule ?: return
        trackedActivities[activity] = java.lang.Boolean.TRUE
        if (appContextRef == null) {
            appContextRef = activity.applicationContext
        }
        if (rule.hotReload && !hotReloadRegistered) {
            registerHotReloadReceiver(activity.applicationContext)
        }
        if (!rule.hasValidLayout) {
            val existing = activity.window?.decorView?.let { decorStates[it] }
            if (existing != null && existing.isActive) {
                restoreDecorState(activity, existing)
            }
            return
        }

        val state = ensureDecorAttached(activity, rule) ?: return
        val decorView = state.decorViewRef.get() ?: return
        if (isEarly) {
            if (shouldBeActiveForActivity(activity, rule)) {
                setDecorBlackIfNeeded(decorView)
                installFirstFramePreDraw(activity, state)
            }
        } else {
            evaluateAndApply(activity, state, force = false)
        }
    }

    private fun ensureDecorAttached(activity: Activity, rule: AppRule): DecorState? {
        val window = activity.window ?: return null
        val decorView = window.decorView as? ViewGroup ?: return null

        decorStates[decorView]?.let { return it }

        if (window.isFloating || isTranslucentActivity(activity)) return null

        val contentView = window.findViewById<View>(android.R.id.content) ?: return null
        var container: View = contentView
        while (container.parent is View && container.parent !== decorView) {
            container = container.parent as View
        }
        if (container.parent !== decorView) return null

        val origLp = container.layoutParams as? FrameLayout.LayoutParams ?: return null
        val state = DecorState(
            activityRef = WeakReference(activity),
            decorViewRef = WeakReference(decorView),
            containerRef = WeakReference(container),
            originalBackground = decorView.background,
            origWidth = origLp.width,
            origHeight = origLp.height,
            origGravity = origLp.gravity,
            origLeftMargin = origLp.leftMargin,
            origTopMargin = origLp.topMargin,
            origRightMargin = origLp.rightMargin,
            origBottomMargin = origLp.bottomMargin,
            origSplittingEnabled = decorView.isMotionEventSplittingEnabled
        )

        decorStates[decorView] = state
        containerStates[container] = state

        // 只要启用了 Insets 裁剪、软键盘上移或热更新，就挂载 dispatchApplyWindowInsets
        if (rule.cropWindowInsets || rule.imeShiftUp || rule.hotReload) {
            hookContainerWindowInsets(container)
        }

        // 监听 DecorView 尺寸及 180 度旋转变化（零无谓对象分配；Edge-to-Edge IME 交由 Insets Hook 触发）
        decorView.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            val act = state.activityRef.get() ?: return@addOnLayoutChangeListener
            val sizeChanged = (r - l != or - ol) || (b - t != ob - ot)
            val rot = getDisplayRotation(act)
            val rotChanged = rot != state.lastRotation
            if (sizeChanged || rotChanged) {
                if (rotChanged) {
                    state.circuitBroken = false
                    state.fightCount = 0
                }
                scheduleEvaluate(act, state, force = false)
            }
        }

        // 监听 container 的 LayoutParams 是否被目标应用篡改，避免 adjustResize 裁剪高度误触发熔断
        container.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (!state.isActive || state.circuitBroken || state.expectedLpW <= 0) {
                return@addOnLayoutChangeListener
            }
            val lp = v.layoutParams as? FrameLayout.LayoutParams ?: return@addOnLayoutChangeListener
            val targetGravity = Gravity.TOP or Gravity.START
            val tampered = lp.width != state.expectedLpW ||
                lp.height != state.expectedLpH ||
                lp.leftMargin != state.expectedLeft ||
                lp.topMargin != state.expectedTop ||
                lp.rightMargin != state.expectedRight ||
                lp.bottomMargin != state.expectedBottom ||
                lp.gravity != targetGravity

            if (tampered) {
                val now = SystemClock.uptimeMillis()
                if (now - state.fightWindowStartMs > FIGHT_WINDOW_MS) {
                    state.fightWindowStartMs = now
                    state.fightCount = 1
                } else {
                    state.fightCount++
                }
                if (state.fightCount > FIGHT_MAX_COUNT) {
                    state.circuitBroken = true
                    XposedBridge.log("$TAG 检测到 $targetPkg 持续重置主容器布局，已触发熔断保护停止对抗")
                    return@addOnLayoutChangeListener
                }
                val act = state.activityRef.get() ?: return@addOnLayoutChangeListener
                scheduleEvaluate(act, state, force = true)
            }
        }

        return state
    }

    private fun installFirstFramePreDraw(activity: Activity, state: DecorState) {
        if (state.preDrawInstalled) return
        val dv = state.decorViewRef.get() ?: return
        val vto = dv.viewTreeObserver
        if (!vto.isAlive) return
        state.preDrawInstalled = true
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val curDv = state.decorViewRef.get() ?: return true
                if (curDv.width <= 0 || curDv.height <= 0) return true
                removePreDrawListener(state)
                val mutated = evaluateAndApply(activity, state, force = true)
                if (mutated && !state.cancelledFirstPreDraw) {
                    state.cancelledFirstPreDraw = true
                    return false
                }
                return true
            }
        }
        state.preDrawListener = listener
        vto.addOnPreDrawListener(listener)
    }

    private fun removePreDrawListener(state: DecorState) {
        val listener = state.preDrawListener ?: return
        state.preDrawListener = null
        val vto = state.decorViewRef.get()?.viewTreeObserver ?: return
        if (vto.isAlive) {
            vto.removeOnPreDrawListener(listener)
        }
    }

    private fun scheduleEvaluate(activity: Activity, state: DecorState, force: Boolean) {
        if (state.pendingReapply && !force) return
        val dv = state.decorViewRef.get() ?: return
        state.pendingReapply = true
        dv.post {
            state.pendingReapply = false
            evaluateAndApply(activity, state, force)
        }
    }

    /** 返回是否实际修改了 container 的 LayoutParams（供首帧 OnPreDraw 决策） */
    private fun evaluateAndApply(activity: Activity, state: DecorState, force: Boolean): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false
        val decorView = state.decorViewRef.get() ?: return false
        val container = state.containerRef.get() ?: return false

        val rule = currentRule
        if (rule == null || !shouldBeActiveForActivity(activity, rule)) {
            if (state.isActive) {
                restoreDecorState(activity, state)
                refreshSurfaceScalesForDecor(decorView)
            }
            return false
        }

        val dw = decorView.width
        val dh = decorView.height
        if (dw <= 0 || dh <= 0) return false

        val (realW, realH) = getRealScreenSize(activity)
        if (realW <= 0 || realH <= 0) return false
        updateRealScreenCache(realW, realH)

        val rotation = getDisplayRotation(activity)
        val imeInsetBottom = detectImeBottom(decorView, realH)
        val imeActive = imeInsetBottom > 0 || (realH - dh > (realH * 0.15f).toInt())

        // 方向过滤采用真实物理屏幕方向，防止软键盘压缩高度导致误判
        val isRealLandscape = realW > realH
        val orientOk = when (rule.orientMode) {
            RuleConfig.ORIENT_LANDSCAPE_ONLY -> isRealLandscape
            RuleConfig.ORIENT_PORTRAIT_ONLY -> !isRealLandscape
            else -> true
        }
        if (!orientOk) {
            if (state.isActive) {
                restoreDecorState(activity, state)
                refreshSurfaceScalesForDecor(decorView)
            }
            return false
        }

        // 极廉价防御：防止 Unity/UE 等引擎在 onResume 清空窗口背景破坏黑边
        if (state.isActive) {
            setDecorBlackIfNeeded(decorView)
            if (rule.touchBlockers && !decorView.isMotionEventSplittingEnabled) {
                decorView.isMotionEventSplittingEnabled = true
            }
        }

        // 幂等短路：参数未变化时直接返回
        if (!force &&
            state.isActive &&
            state.lastDw == dw &&
            state.lastDh == dh &&
            state.lastRealW == realW &&
            state.lastRealH == realH &&
            state.lastRotation == rotation &&
            state.lastImeActive == imeActive &&
            state.lastImeInsetBottom == imeInsetBottom &&
            state.lastRuleRef === rule
        ) {
            return false
        }

        // 非键盘态以 (dw, dh) 为上界防止溢出非沉浸窗口；键盘弹出时直接冻结上一次生效的宽高
        val targetW: Int
        val targetH: Int
        if (imeActive &&
            state.isActive &&
            state.appliedRect.width() > 0 &&
            state.appliedRect.height() > 0 &&
            state.lastRotation == rotation &&
            state.lastRuleRef === rule
        ) {
            targetW = state.appliedRect.width()
            targetH = state.appliedRect.height()
        } else {
            val boundW = if (imeActive) realW else dw
            val boundH = if (imeActive) realH else dh
            val sizePair = computeTargetSize(boundW, boundH, isRealLandscape, rule) ?: run {
                if (state.isActive) {
                    restoreDecorState(activity, state)
                    refreshSurfaceScalesForDecor(decorView)
                }
                return false
            }
            targetW = sizePair.first
            targetH = sizePair.second
        }

        if (!imeActive && targetW == dw && targetH == dh && rule.offsetX == 0 && rule.offsetY == 0) {
            if (state.isActive) {
                restoreDecorState(activity, state)
                refreshSurfaceScalesForDecor(decorView)
            }
            return false
        }

        val maxLeft = (dw - targetW).coerceAtLeast(0)
        val refHeightForCenter = if (imeActive) realH else dh
        val maxTopNormal = (refHeightForCenter - targetH).coerceAtLeast(0)
        val baseLeft = (dw - targetW) / 2
        val baseTop = (refHeightForCenter - targetH) / 2

        val left = (baseLeft + rule.offsetX).coerceIn(0, maxLeft)
        var top = (baseTop + rule.offsetY).coerceIn(0, maxTopNormal)

        // 软键盘弹出时可选上移避让，同时保持容器宽高冻结不变
        if (imeActive && rule.imeShiftUp) {
            val availBottom = if (dh < realH) {
                dh
            } else {
                (dh - imeInsetBottom).coerceAtLeast(0)
            }
            if (top + targetH > availBottom) {
                top = (availBottom - targetH).coerceAtLeast(0)
            }
        } else if (dh < refHeightForCenter) {
            top = top.coerceAtMost((dh - targetH).coerceAtLeast(0))
        }

        val rightMargin = (dw - (left + targetW)).coerceAtLeast(0)
        val bottomMargin = (dh - (top + targetH)).coerceAtLeast(0)

        setDecorBlackIfNeeded(decorView)
        if (rule.touchBlockers && !decorView.isMotionEventSplittingEnabled) {
            decorView.isMotionEventSplittingEnabled = true
        }

        var lpMutated = false
        val lp = container.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            val targetGravity = Gravity.TOP or Gravity.START
            val changed = lp.width != targetW ||
                lp.height != targetH ||
                lp.leftMargin != left ||
                lp.topMargin != top ||
                lp.rightMargin != rightMargin ||
                lp.bottomMargin != bottomMargin ||
                lp.gravity != targetGravity
            if (changed) {
                lp.width = targetW
                lp.height = targetH
                lp.leftMargin = left
                lp.topMargin = top
                lp.rightMargin = rightMargin
                lp.bottomMargin = bottomMargin
                lp.gravity = targetGravity
                container.layoutParams = lp
                lpMutated = true
            }
        }

        val insetsChanged = state.insetLeft != left ||
            state.insetTop != top ||
            state.insetRight != rightMargin ||
            state.insetBottom != bottomMargin

        state.appliedRect.set(left, top, left + targetW, top + targetH)
        state.expectedLpW = targetW
        state.expectedLpH = targetH
        state.expectedLeft = left
        state.expectedTop = top
        state.expectedRight = rightMargin
        state.expectedBottom = bottomMargin
        state.insetLeft = left
        state.insetTop = top
        state.insetRight = rightMargin
        state.insetBottom = bottomMargin
        state.lastDw = dw
        state.lastDh = dh
        state.lastRealW = realW
        state.lastRealH = realH
        state.lastRotation = rotation
        state.lastImeActive = imeActive
        state.lastImeInsetBottom = imeInsetBottom
        state.lastRuleRef = rule
        state.isActive = true

        updateTouchBlockers(decorView, container, state, dw, dh, rule.touchBlockers)
        updateSystemBarIcons(activity, decorView, state, top > 0, bottomMargin > 0, rule.fixSysBarIcons)
        updateGestureExclusion(decorView, state, dw, dh, left, rightMargin, rule.gestureExclusion)

        if (rule.cropWindowInsets && insetsChanged) {
            decorView.requestApplyInsets()
        }

        if (rule.surfaceScalePct in 50..100) {
            refreshSurfaceScalesForDecor(decorView)
        }
        return lpMutated
    }

    private fun restoreDecorState(activity: Activity, state: DecorState) {
        removePreDrawListener(state)
        state.isActive = false
        state.appliedRect.setEmpty()
        state.expectedLpW = -1
        state.expectedLpH = -1
        state.insetLeft = 0
        state.insetTop = 0
        state.insetRight = 0
        state.insetBottom = 0
        state.lastRuleRef = null

        val decorView = state.decorViewRef.get() ?: return
        removeAllTouchBlockers(decorView, state)

        if (decorView.background !== state.originalBackground) {
            decorView.background = state.originalBackground
        }
        decorView.isMotionEventSplittingEnabled = state.origSplittingEnabled

        val container = state.containerRef.get()
        val lp = container?.layoutParams as? FrameLayout.LayoutParams
        if (lp != null) {
            lp.width = state.origWidth
            lp.height = state.origHeight
            lp.gravity = state.origGravity
            lp.leftMargin = state.origLeftMargin
            lp.topMargin = state.origTopMargin
            lp.rightMargin = state.origRightMargin
            lp.bottomMargin = state.origBottomMargin
            container.layoutParams = lp
        }

        restoreSystemBarIcons(activity, decorView, state)
        clearGestureExclusion(decorView, state)
        decorView.requestApplyInsets()
    }

    private fun shouldBeActiveForActivity(activity: Activity, rule: AppRule): Boolean {
        if (!rule.hasValidLayout) return false
        val window = activity.window ?: return false
        if (window.isFloating) return false
        if (activity.isInMultiWindowMode || activity.isInPictureInPictureMode) return false
        if (isTranslucentActivity(activity)) return false
        return rule.matchesActivity(activity.javaClass.name)
    }

    private fun isTranslucentActivity(activity: Activity): Boolean {
        val cls = activity.javaClass
        translucentClassCache[cls]?.let { return it }
        val result = try {
            val ta = activity.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
            try {
                ta.getBoolean(0, false)
            } finally {
                ta.recycle()
            }
        } catch (_: Throwable) {
            false
        }
        translucentClassCache[cls] = result
        return result
    }

    private fun setDecorBlackIfNeeded(decorView: View) {
        val bg = decorView.background
        if (bg is ColorDrawable && bg.color == Color.BLACK) return
        decorView.setBackgroundColor(Color.BLACK)
    }

    // =========================================================================
    // 2. 四边零绘制占位 View（精准切分，零重叠、零缝隙、零宽不挂载）
    // =========================================================================

    private fun updateTouchBlockers(
        decorView: ViewGroup,
        container: View,
        state: DecorState,
        dw: Int,
        dh: Int,
        enabled: Boolean
    ) {
        if (!enabled) {
            removeAllTouchBlockers(decorView, state)
            return
        }
        val r = state.appliedRect
        val topH = r.top.coerceIn(0, dh)
        val clampedBottom = r.bottom.coerceIn(topH, dh)
        val bottomH = (dh - clampedBottom).coerceAtLeast(0)
        val midH = (clampedBottom - topH).coerceAtLeast(0)
        val leftW = r.left.coerceIn(0, dw)
        val clampedRight = r.right.coerceIn(leftW, dw)
        val rightW = (dw - clampedRight).coerceAtLeast(0)

        syncBlocker(decorView, container, state, 0, 0, 0, dw, topH)
        syncBlocker(decorView, container, state, 1, 0, clampedBottom, dw, bottomH)
        syncBlocker(decorView, container, state, 2, 0, topH, leftW, midH)
        syncBlocker(decorView, container, state, 3, clampedRight, topH, rightW, midH)
    }

    private fun syncBlocker(
        decorView: ViewGroup,
        container: View,
        state: DecorState,
        slot: Int,
        left: Int,
        top: Int,
        w: Int,
        h: Int
    ) {
        var view = state.blockerRefs[slot]?.get()
        if (w <= 0 || h <= 0) {
            if (view != null && view.parent === decorView) {
                decorView.removeView(view)
            }
            return
        }
        if (view == null) {
            view = TouchBlockerView(decorView.context)
            state.blockerRefs[slot] = WeakReference(view)
        }
        val gravity = Gravity.TOP or Gravity.START
        if (view.parent !== decorView) {
            (view.parent as? ViewGroup)?.removeView(view)
            val lp = FrameLayout.LayoutParams(w, h, gravity).apply {
                leftMargin = left
                topMargin = top
            }
            val containerIdx = decorView.indexOfChild(container)
            val insertIdx = if (containerIdx >= 0) {
                (containerIdx + 1).coerceAtMost(decorView.childCount)
            } else {
                decorView.childCount
            }
            decorView.addView(view, insertIdx, lp)
        } else {
            val lp = view.layoutParams as? FrameLayout.LayoutParams
            if (lp == null ||
                lp.width != w ||
                lp.height != h ||
                lp.leftMargin != left ||
                lp.topMargin != top ||
                lp.gravity != gravity
            ) {
                val nextLp = lp ?: FrameLayout.LayoutParams(w, h, gravity)
                nextLp.width = w
                nextLp.height = h
                nextLp.gravity = gravity
                nextLp.leftMargin = left
                nextLp.topMargin = top
                view.layoutParams = nextLp
            }
        }
    }

    private fun removeAllTouchBlockers(decorView: ViewGroup, state: DecorState) {
        for (i in 0 until 4) {
            val v = state.blockerRefs[i]?.get() ?: continue
            if (v.parent === decorView) {
                decorView.removeView(v)
            }
        }
    }

    // =========================================================================
    // 3. WindowInsets 精准裁剪 + Edge-to-Edge 软键盘即时感知
    // =========================================================================

    private fun hookContainerWindowInsets(container: View) {
        hook1(
            container.javaClass,
            "dispatchApplyWindowInsets",
            WindowInsets::class.java,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val state = containerStates[view] ?: return
                    if (!state.isActive) return
                    val rule = currentRule ?: return
                    val insets = param.args[0] as? WindowInsets ?: return

                    // Edge-to-Edge 应用弹软键盘时 DecorView 高度不变，靠此处实时感知 IME 高度变化
                    if (rule.imeShiftUp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        val imeBottom = if (insets.isVisible(WindowInsets.Type.ime())) {
                            insets.getInsets(WindowInsets.Type.ime()).bottom
                        } else {
                            0
                        }
                        if (imeBottom != state.lastImeInsetBottom) {
                            state.activityRef.get()?.let { act ->
                                scheduleEvaluate(act, state, force = false)
                            }
                        }
                    }

                    if (!rule.cropWindowInsets) return
                    val l = state.insetLeft
                    val t = state.insetTop
                    val r = state.insetRight
                    val b = state.insetBottom
                    if (l == 0 && t == 0 && r == 0 && b == 0) return

                    param.args[0] = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        insets.inset(l, t, r, b)
                    } else {
                        @Suppress("DEPRECATION")
                        insets.replaceSystemWindowInsets(
                            (insets.systemWindowInsetLeft - l).coerceAtLeast(0),
                            (insets.systemWindowInsetTop - t).coerceAtLeast(0),
                            (insets.systemWindowInsetRight - r).coerceAtLeast(0),
                            (insets.systemWindowInsetBottom - b).coerceAtLeast(0)
                        )
                    }
                }
            }
        )
    }

    // =========================================================================
    // 4. 状态栏/导航栏图标反色 + 可选侧边手势排除
    // =========================================================================

    private fun updateSystemBarIcons(
        activity: Activity,
        decorView: View,
        state: DecorState,
        hasTopBlack: Boolean,
        hasBottomBlack: Boolean,
        enabled: Boolean
    ) {
        if (!enabled || (!hasTopBlack && !hasBottomBlack)) {
            restoreSystemBarIcons(activity, decorView, state)
            return
        }
        val window = activity.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val ctrl = window.insetsController ?: return
            if (!state.sysBarSaved) {
                state.origSysBarAppearance = ctrl.systemBarsAppearance
                state.sysBarSaved = true
            }
            var mask = 0
            if (hasTopBlack) mask = mask or WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            if (hasBottomBlack) mask = mask or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            if (mask != 0) {
                ctrl.setSystemBarsAppearance(0, mask)
                state.sysBarModified = true
            }
        } else {
            @Suppress("DEPRECATION")
            val vis = decorView.systemUiVisibility
            if (!state.sysBarSaved) {
                state.origSysUiVis = vis
                state.sysBarSaved = true
            }
            var next = vis
            @Suppress("DEPRECATION")
            if (hasTopBlack) next = next and View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR.inv()
            @Suppress("DEPRECATION")
            if (hasBottomBlack) next = next and View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR.inv()
            if (next != vis) {
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = next
                state.sysBarModified = true
            }
        }
    }

    private fun restoreSystemBarIcons(activity: Activity, decorView: View, state: DecorState) {
        if (!state.sysBarModified || !state.sysBarSaved) return
        state.sysBarModified = false
        val window = activity.window ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(state.origSysBarAppearance and mask, mask)
        } else {
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = state.origSysUiVis
        }
    }

    private fun updateGestureExclusion(
        decorView: View,
        state: DecorState,
        dw: Int,
        dh: Int,
        leftBlack: Int,
        rightBlack: Int,
        enabled: Boolean
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!enabled || (leftBlack <= 0 && rightBlack <= 0)) {
            clearGestureExclusion(decorView, state)
            return
        }
        val density = withoutSpoof { decorView.resources.displayMetrics.density }
        val maxSpanPx = (200f * density).toInt().coerceAtMost(dh)
        val edgeDepthPx = (48f * density).toInt()
        val bandTop = ((dh - maxSpanPx) / 2).coerceAtLeast(0)
        val bandBottom = (bandTop + maxSpanPx).coerceAtMost(dh)

        val rects = ArrayList<Rect>(2)
        if (leftBlack > 0) {
            rects.add(Rect(0, bandTop, minOf(leftBlack, edgeDepthPx), bandBottom))
        }
        if (rightBlack > 0) {
            rects.add(Rect(maxOf(dw - rightBlack, dw - edgeDepthPx), bandTop, dw, bandBottom))
        }
        decorView.systemGestureExclusionRects = rects
        state.gestureExclusionApplied = true
    }

    private fun clearGestureExclusion(decorView: View, state: DecorState) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (!state.gestureExclusionApplied) return
        state.gestureExclusionApplied = false
        decorView.systemGestureExclusionRects = Collections.emptyList()
    }

    // =========================================================================
    // 5. 可选 SurfaceHolder.setFixedSize 渲染缓冲缩放（含拦截引擎后续覆写）
    // =========================================================================

    private fun hookSurfaceViewScaling() {
        hook0(SurfaceView::class.java, "onAttachedToWindow", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val sv = param.thisObject as? SurfaceView ?: return
                val holder = sv.holder
                if (holder != null) {
                    holderToSurfaceView[holder] = WeakReference(sv)
                    hookSurfaceHolderSetFixedSize(holder.javaClass)
                }
                if (surfaceStates.containsKey(sv)) return
                val ss = SurfaceScaleState()
                surfaceStates[sv] = ss
                sv.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    applySurfaceScale(v as SurfaceView, ss)
                }
                if (sv.width > 0 && sv.height > 0) {
                    applySurfaceScale(sv, ss)
                }
            }
        })
    }

    private fun hookSurfaceHolderSetFixedSize(holderClass: Class<*>) {
        hook2(
            holderClass,
            "setFixedSize",
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (inInternalSurfaceScale.get() == true) return
                    val holder = param.thisObject as? SurfaceHolder ?: return
                    val sv = holderToSurfaceView[holder]?.get() ?: return
                    val rule = currentRule ?: return
                    val pct = rule.surfaceScalePct
                    if (pct !in 50..100) return
                    val decorState = decorStates[sv.rootView] ?: return
                    if (!decorState.isActive) return

                    val argW = param.args[0] as? Int ?: return
                    val argH = param.args[1] as? Int ?: return
                    if (argW <= 0 || argH <= 0) return

                    val vw = sv.width
                    val vh = sv.height
                    // 若引擎试图覆写为大于缩小后 View 的全屏分辨率，则以 View 宽高为基准；否则保留游戏画质档位再乘缩放
                    val baseW = if (vw > 0 && vh > 0 && (argW > vw || argH > vh)) vw else argW
                    val baseH = if (vw > 0 && vh > 0 && (argW > vw || argH > vh)) vh else argH
                    val scaledW = alignDown((baseW * pct) / 100, 2).coerceIn(1, baseW)
                    val scaledH = alignDown((baseH * pct) / 100, 2).coerceIn(1, baseH)

                    param.args[0] = scaledW
                    param.args[1] = scaledH
                    surfaceStates[sv]?.let { ss ->
                        ss.fixedW = scaledW
                        ss.fixedH = scaledH
                    }
                }
            }
        )
    }

    private fun applySurfaceScale(sv: SurfaceView, ss: SurfaceScaleState) {
        val rule = currentRule
        val decorState = decorStates[sv.rootView]
        val pct = rule?.surfaceScalePct ?: 0
        if (decorState == null || !decorState.isActive || pct !in 50..100) {
            if (ss.fixedW > 0 || ss.fixedH > 0) {
                ss.fixedW = 0
                ss.fixedH = 0
                try {
                    sv.holder.setSizeFromLayout()
                } catch (_: Throwable) {
                }
            }
            return
        }
        val vw = sv.width
        val vh = sv.height
        if (vw <= 0 || vh <= 0) return

        val scaledW = alignDown((vw * pct) / 100, 2).coerceIn(1, vw)
        val scaledH = alignDown((vh * pct) / 100, 2).coerceIn(1, vh)
        if (scaledW != ss.fixedW || scaledH != ss.fixedH) {
            ss.fixedW = scaledW
            ss.fixedH = scaledH
            inInternalSurfaceScale.set(true)
            try {
                sv.holder.setFixedSize(scaledW, scaledH)
            } catch (_: Throwable) {
            } finally {
                inInternalSurfaceScale.remove()
            }
        }
    }

    private fun refreshSurfaceScalesForDecor(decorView: View) {
        val snapshot = synchronized(surfaceStates) {
            surfaceStates.entries.mapNotNull { (sv, ss) ->
                if (sv != null && sv.rootView === decorView) sv to ss else null
            }
        }
        for ((sv, ss) in snapshot) {
            applySurfaceScale(sv, ss)
        }
    }

    // =========================================================================
    // 6. 完整无污染 Display / WindowMetrics / Resources / Configuration 伪装（按需开启）
    // =========================================================================

    private fun hookDisplayAndWindowMetrics(classLoader: ClassLoader?) {
        val displayCls = Display::class.java

        val metricsHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (bypassSpoof.get() == true) return
                val display = param.thisObject as? Display ?: return
                if (display.displayId != Display.DEFAULT_DISPLAY) return
                val rule = currentRule ?: return
                if (!rule.hasValidLayout || !rule.spoofDisplayMetrics) return
                val dm = param.args[0] as? DisplayMetrics ?: return
                updateRealScreenCache(dm.widthPixels, dm.heightPixels)
                val target = computeTargetSizeForOrientFilter(dm.widthPixels, dm.heightPixels, rule) ?: return
                dm.widthPixels = target.first
                dm.heightPixels = target.second
            }
        }

        val sizeHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (bypassSpoof.get() == true) return
                val display = param.thisObject as? Display ?: return
                if (display.displayId != Display.DEFAULT_DISPLAY) return
                val rule = currentRule ?: return
                if (!rule.hasValidLayout || !rule.spoofDisplayMetrics) return
                val p = param.args[0] as? Point ?: return
                updateRealScreenCache(p.x, p.y)
                val target = computeTargetSizeForOrientFilter(p.x, p.y, rule) ?: return
                p.x = target.first
                p.y = target.second
            }
        }

        hook1(displayCls, "getMetrics", DisplayMetrics::class.java, metricsHook)
        hook1(displayCls, "getRealMetrics", DisplayMetrics::class.java, metricsHook)
        hook1(displayCls, "getSize", Point::class.java, sizeHook)
        hook1(displayCls, "getRealSize", Point::class.java, sizeHook)

        // API 30+: WindowManagerImpl（按 Activity 过滤悬浮弹窗、分屏和黑名单页）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wmImplCls = try {
                Class.forName("android.view.WindowManagerImpl", false, classLoader ?: displayCls.classLoader)
            } catch (_: Throwable) {
                null
            }
            if (wmImplCls != null) {
                val contextField: Field? = try {
                    wmImplCls.getDeclaredField("mContext").apply { isAccessible = true }
                } catch (_: Throwable) {
                    null
                }
                val wmHook = object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (bypassSpoof.get() == true) return
                        val rule = currentRule ?: return
                        if (!rule.hasValidLayout || !rule.spoofDisplayMetrics) return
                        if (contextField != null) {
                            val wmCtx = try {
                                contextField.get(param.thisObject) as? Context
                            } catch (_: Throwable) {
                                null
                            }
                            val act = unwrapActivity(wmCtx)
                            if (act != null && !shouldBeActiveForActivity(act, rule)) return
                        }
                        val orig = param.result as? WindowMetrics ?: return
                        val b = orig.bounds
                        val bw = b.width()
                        val bh = b.height()
                        if (bw <= 0 || bh <= 0) return
                        updateRealScreenCache(bw, bh)
                        val target = computeTargetSizeForOrientFilter(bw, bh, rule) ?: return
                        val tw = target.first
                        val th = target.second
                        if (tw == bw && th == bh) return

                        val left = ((bw - tw) / 2 + rule.offsetX).coerceIn(0, (bw - tw).coerceAtLeast(0))
                        val top = ((bh - th) / 2 + rule.offsetY).coerceIn(0, (bh - th).coerceAtLeast(0))
                        val right = (bw - (left + tw)).coerceAtLeast(0)
                        val bottom = (bh - (top + th)).coerceAtLeast(0)
                        val newBounds = Rect(0, 0, tw, th)
                        val newInsets = orig.windowInsets.inset(left, top, right, bottom)
                        param.result = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            WindowMetrics(newBounds, newInsets, orig.density)
                        } else {
                            @Suppress("DEPRECATION")
                            WindowMetrics(newBounds, newInsets)
                        }
                    }
                }
                hook0(wmImplCls, "getCurrentWindowMetrics", wmHook)
                hook0(wmImplCls, "getMaximumWindowMetrics", wmHook)
            }
        }

        // Resources.getDisplayMetrics: 返回副本而不篡改内部可变单例，跳过系统 Resources
        hook0(Resources::class.java, "getDisplayMetrics", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (bypassSpoof.get() == true) return
                if (param.thisObject === Resources.getSystem()) return
                val rule = currentRule ?: return
                if (!rule.hasValidLayout || !rule.spoofDisplayMetrics) return
                ensureRealScreenInitialized()
                val longS = realLongSide
                val shortS = realShortSide
                if (longS <= 0 || shortS <= 0) return
                val orig = param.result as? DisplayMetrics ?: return
                val isLand = orig.widthPixels >= orig.heightPixels
                val realW = if (isLand) longS else shortS
                val realH = if (isLand) shortS else longS
                val target = computeTargetSizeForOrientFilter(realW, realH, rule) ?: return
                if (orig.widthPixels == target.first && orig.heightPixels == target.second) return
                val copy = DisplayMetrics()
                copy.setTo(orig)
                copy.widthPixels = target.first
                copy.heightPixels = target.second
                param.result = copy
            }
        })

        // Resources.getConfiguration: 返回副本，防止污染内部 Configuration
        hook0(Resources::class.java, "getConfiguration", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (bypassSpoof.get() == true) return
                if (param.thisObject === Resources.getSystem()) return
                val rule = currentRule ?: return
                if (!rule.hasValidLayout || !rule.spoofDisplayMetrics) return
                ensureRealScreenInitialized()
                val longS = realLongSide
                val shortS = realShortSide
                if (longS <= 0 || shortS <= 0) return
                val orig = param.result as? Configuration ?: return
                val densityDpi = orig.densityDpi
                if (densityDpi <= 0) return
                val isLand = when (orig.orientation) {
                    Configuration.ORIENTATION_LANDSCAPE -> true
                    Configuration.ORIENTATION_PORTRAIT -> false
                    else -> return
                }
                val realW = if (isLand) longS else shortS
                val realH = if (isLand) shortS else longS
                val target = computeTargetSizeForOrientFilter(realW, realH, rule) ?: return
                val density = densityDpi / 160f
                val wDp = (target.first / density).toInt().coerceAtLeast(1)
                val hDp = (target.second / density).toInt().coerceAtLeast(1)
                val smallestDp = minOf(wDp, hDp)
                if (orig.screenWidthDp == wDp &&
                    orig.screenHeightDp == hDp &&
                    orig.smallestScreenWidthDp == smallestDp
                ) {
                    return
                }
                val copy = Configuration(orig)
                copy.screenWidthDp = wDp
                copy.screenHeightDp = hDp
                copy.smallestScreenWidthDp = smallestDp
                param.result = copy
            }
        })
    }

    private fun unwrapActivity(context: Context?): Activity? {
        var cur = context
        var depth = 0
        while (cur != null && depth < 10) {
            if (cur is Activity) return cur
            cur = if (cur is ContextWrapper) cur.baseContext else null
            depth++
        }
        return null
    }

    private fun ensureRealScreenInitialized() {
        if (realLongSide > 0 && realShortSide > 0) return
        withoutSpoof {
            try {
                val sysDm = Resources.getSystem().displayMetrics
                updateRealScreenCache(sysDm.widthPixels, sysDm.heightPixels)
            } catch (_: Throwable) {
            }
        }
    }

    // =========================================================================
    // 7. 应用可见性状态上报（主通道 ContentProvider + 回退通道 ScriptWakeReceiver）
    // =========================================================================

    private fun updateActivityVisibility(activity: Activity, visible: Boolean) {
        val rule = currentRule
        val scriptOn = rule?.scriptEnabled == true
        var transitionTo: Boolean? = null

        synchronized(visLock) {
            if (visible) {
                visibleActivities[activity] = java.lang.Boolean.TRUE
            } else {
                visibleActivities.remove(activity)
            }
            val nowVisible = scriptOn && visibleActivities.isNotEmpty()
            if (nowVisible != lastReportedVisible) {
                lastReportedVisible = nowVisible
                transitionTo = nowVisible
            }
        }

        val targetState = transitionTo ?: return
        val ctx = appContextRef ?: activity.applicationContext ?: return
        dispatchVisibilityReport(ctx, targetState)
    }

    private fun dispatchVisibilityReport(ctx: Context, visible: Boolean) {
        val pkg = targetPkg
        if (pkg.isEmpty()) return
        reportExecutor.execute {
            val extras = Bundle(2).apply {
                putBoolean(ScriptBridgeProvider.EXTRA_VISIBLE, visible)
                putBinder(ScriptBridgeProvider.EXTRA_TOKEN, processToken)
            }
            try {
                ctx.contentResolver.call(
                    ScriptBridgeProvider.CONTENT_URI,
                    ScriptBridgeProvider.METHOD_VISIBILITY,
                    pkg,
                    extras
                )
                return@execute
            } catch (_: Throwable) {
                // 常见原因：强行停止或重启后 Android 11+ 包可见性撤销，自动改走显式回退通道恢复
            }

            val secret = ipcSecret
            if (secret.isEmpty()) return@execute
            try {
                val tokenBundle = Bundle(1).apply {
                    putBinder(ScriptBridgeProvider.EXTRA_TOKEN, processToken)
                }
                val fallback = Intent(RuleConfig.ACTION_VISIBILITY_FALLBACK).apply {
                    component = ComponentName(
                        RuleConfig.MODULE_PKG,
                        "${RuleConfig.MODULE_PKG}.ScriptWakeReceiver"
                    )
                    putExtra(ScriptBridgeProvider.EXTRA_SECRET, secret)
                    putExtra(ScriptBridgeProvider.EXTRA_PKG, pkg)
                    putExtra(ScriptBridgeProvider.EXTRA_PID, Process.myPid())
                    putExtra(ScriptBridgeProvider.EXTRA_VISIBLE, visible)
                    putExtra(ScriptBridgeProvider.EXTRA_TOKEN_BUNDLE, tokenBundle)
                }
                ctx.sendBroadcast(fallback)
            } catch (_: Throwable) {
            }
        }
    }

    // =========================================================================
    // 8. 调试用热更新广播（随机令牌鉴权，默认关闭，仅勾选热更新时注册）
    // =========================================================================

    private fun registerHotReloadReceiver(appCtx: Context?) {
        if (appCtx == null || hotReloadRegistered) return
        hotReloadRegistered = true
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val nextRule = intent?.let { RuleConfig.fromHotReloadIntent(it, ipcSecret) } ?: return
                currentRule = nextRule

                // 同步脚本可见性状态
                var transitionTo: Boolean? = null
                synchronized(visLock) {
                    val nowVisible = nextRule.scriptEnabled && visibleActivities.isNotEmpty()
                    if (nowVisible != lastReportedVisible) {
                        lastReportedVisible = nowVisible
                        transitionTo = nowVisible
                    }
                }
                if (transitionTo != null && context != null) {
                    dispatchVisibilityReport(context.applicationContext, transitionTo!!)
                }

                // 刷新活跃 Activity 布局（关闭布局且此前未挂载的页面不触发冗余挂载）
                val acts = synchronized(trackedActivities) { trackedActivities.keys.toList() }
                for (act in acts) {
                    if (act == null || act.isFinishing || act.isDestroyed) continue
                    val decorView = act.window?.decorView ?: continue
                    val existing = decorStates[decorView]
                    val state = if (existing != null) {
                        existing
                    } else if (nextRule.hasValidLayout) {
                        ensureDecorAttached(act, nextRule) ?: continue
                    } else {
                        continue
                    }
                    state.circuitBroken = false
                    state.fightCount = 0
                    decorView.post { evaluateAndApply(act, state, force = true) }
                }
            }
        }
        val filter = IntentFilter(RuleConfig.ACTION_HOT_RELOAD)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appCtx.registerReceiver(receiver, filter)
            }
        } catch (_: Throwable) {
        }
    }

    // =========================================================================
    // 9. 尺寸计算、真实屏幕获取与无 vararg 直接反射 Hook 工具
    // =========================================================================

    private fun computeTargetSizeForOrientFilter(
        realW: Int,
        realH: Int,
        rule: AppRule
    ): Pair<Int, Int>? {
        val isLand = realW > realH
        val ok = when (rule.orientMode) {
            RuleConfig.ORIENT_LANDSCAPE_ONLY -> isLand
            RuleConfig.ORIENT_PORTRAIT_ONLY -> !isLand
            else -> true
        }
        if (!ok) return null
        return computeTargetSize(realW, realH, isLand, rule)
    }

    private fun computeTargetSize(
        boundW: Int,
        boundH: Int,
        isRealLandscape: Boolean,
        rule: AppRule
    ): Pair<Int, Int>? {
        if (boundW <= 0 || boundH <= 0) return null
        var targetW = rule.width
        var targetH = rule.height
        if (targetW <= 0 || targetH <= 0) return null

        if (rule.autoMatchOrientation && targetW != targetH) {
            val targetLand = targetW > targetH
            if (isRealLandscape != targetLand) {
                val tmp = targetW
                targetW = targetH
                targetH = tmp
            }
        }

        val rawW: Int
        val rawH: Int
        if (targetW <= boundW && targetH <= boundH) {
            rawW = targetW
            rawH = targetH
        } else {
            val scale = minOf(boundW.toFloat() / targetW, boundH.toFloat() / targetH)
            rawW = (targetW * scale).toInt().coerceIn(1, boundW)
            rawH = (targetH * scale).toInt().coerceIn(1, boundH)
        }

        val step = rule.alignStep
        val finalW = if (rawW == boundW) rawW else alignDown(rawW, step).coerceIn(1, boundW)
        val finalH = if (rawH == boundH) rawH else alignDown(rawH, step).coerceIn(1, boundH)
        return finalW to finalH
    }

    private fun alignDown(value: Int, step: Int): Int {
        if (step <= 1) return value
        val aligned = value - (value % step)
        return if (aligned >= step) aligned else value
    }

    private fun getRealScreenSize(activity: Activity): Pair<Int, Int> {
        return withoutSpoof {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = activity.windowManager.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val p = Point()
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay.getRealSize(p)
                p.x to p.y
            }
        }
    }

    private fun getDisplayRotation(activity: Activity): Int {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.display?.rotation ?: 0
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay.rotation
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun detectImeBottom(decorView: View, realH: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val rootInsets = decorView.rootWindowInsets ?: return 0
            if (!rootInsets.isVisible(WindowInsets.Type.ime())) return 0
            return rootInsets.getInsets(WindowInsets.Type.ime()).bottom
        }
        val frame = Rect()
        decorView.getWindowVisibleDisplayFrame(frame)
        val diff = realH - frame.bottom
        return if (diff > (realH * 0.15f).toInt()) diff else 0
    }

    private fun updateRealScreenCache(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val longS = maxOf(w, h)
        val shortS = minOf(w, h)
        if (longS > realLongSide || shortS > realShortSide) {
            realLongSide = longS
            realShortSide = shortS
        }
    }

    private inline fun <T> withoutSpoof(block: () -> T): T {
        val prev = bypassSpoof.get()
        bypassSpoof.set(true)
        return try {
            block()
        } finally {
            if (prev == null) bypassSpoof.remove() else bypassSpoof.set(prev)
        }
    }

    private fun hook0(clazz: Class<*>, methodName: String, hook: XC_MethodHook) {
        val method = findMethod0(clazz, methodName) ?: return
        if (hookedMethods.add(method)) {
            XposedBridge.hookMethod(method, hook)
        }
    }

    private fun hook1(clazz: Class<*>, methodName: String, p1: Class<*>, hook: XC_MethodHook) {
        val method = findMethod1(clazz, methodName, p1) ?: return
        if (hookedMethods.add(method)) {
            XposedBridge.hookMethod(method, hook)
        }
    }

    private fun hook2(
        clazz: Class<*>,
        methodName: String,
        p1: Class<*>,
        p2: Class<*>,
        hook: XC_MethodHook
    ) {
        val method = findMethod2(clazz, methodName, p1, p2) ?: return
        if (hookedMethods.add(method)) {
            XposedBridge.hookMethod(method, hook)
        }
    }

    private fun findMethod0(clazz: Class<*>, name: String): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name)
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun findMethod1(clazz: Class<*>, name: String, p1: Class<*>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, p1)
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }

    private fun findMethod2(clazz: Class<*>, name: String, p1: Class<*>, p2: Class<*>): Method? {
        var cur: Class<*>? = clazz
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, p1, p2)
            } catch (_: NoSuchMethodException) {
                cur = cur.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}
