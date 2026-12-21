package com.example.aspectedge

import android.app.Activity
import android.app.AlertDialog
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

class MainActivity : Activity() {

    companion object {
        private const val ID_ICON = 1001
        private const val ID_TITLE = 1002
        private const val ID_SUB = 1003
        private const val ID_CHK_LAYOUT = 1004
        private const val ID_CHK_SCRIPT = 1005

        private val ALIGN_VALUES = intArrayOf(1, 2, 4, 8)
        private val ALIGN_LABELS = arrayOf("1 px（不对齐）", "2 px（推荐偶数对齐）", "4 px", "8 px")
        private val ORIENT_LABELS = arrayOf("全部方向生效", "仅横屏生效", "仅竖屏生效")
        private val ACT_FILTER_LABELS = arrayOf(
            "全部 Activity",
            "黑名单正则（匹配则跳过）",
            "白名单正则（仅匹配生效）"
        )
    }

    private data class AppItem(
        val label: String,
        val pkg: String,
        val icon: Drawable,
        val isSystem: Boolean
    )

    private lateinit var prefs: SharedPreferences
    private var xposedPrefsReady: Boolean = false
    private var rootStatusText: String = "检测中..."

    private val allApps = mutableListOf<AppItem>()
    private val filteredApps = mutableListOf<AppItem>()

    private lateinit var xposedStatusView: TextView
    private lateinit var scriptStatusView: TextView
    private lateinit var searchBox: EditText
    private lateinit var showSystemCheck: CheckBox
    private lateinit var onlyEnabledCheck: CheckBox
    private lateinit var adapter: AppListAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val (openedPrefs, worldReadable) = RuleConfig.openModulePrefs(this)
        prefs = openedPrefs
        xposedPrefsReady = worldReadable

        ScriptController.ensureInitialized(this)
        if (xposedPrefsReady) {
            // 确保跨进程随机鉴权令牌已落盘，并续期所有脚本联动应用的 URI 包可见性
            RuleConfig.ensureSecret(prefs)
            RuleConfig.renewAllBridgeVisibilities(this, prefs)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F5F6F8"))
        }

        // 适配 Android 15 (targetSdk 35) 边到边系统栏与横屏挖孔安全区
        val basePadH = dp(12)
        val basePadV = dp(8)
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val mask = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                val safe = insets.getInsets(mask)
                v.setPadding(
                    safe.left + basePadH,
                    safe.top + basePadV,
                    safe.right + basePadH,
                    safe.bottom + basePadV
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val cutout = insets.displayCutout
                @Suppress("DEPRECATION")
                val l = maxOf(insets.systemWindowInsetLeft, cutout?.safeInsetLeft ?: 0)
                @Suppress("DEPRECATION")
                val t = maxOf(insets.systemWindowInsetTop, cutout?.safeInsetTop ?: 0)
                @Suppress("DEPRECATION")
                val r = maxOf(insets.systemWindowInsetRight, cutout?.safeInsetRight ?: 0)
                @Suppress("DEPRECATION")
                val b = maxOf(insets.systemWindowInsetBottom, cutout?.safeInsetBottom ?: 0)
                v.setPadding(l + basePadH, t + basePadV, r + basePadH, b + basePadV)
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(
                    insets.systemWindowInsetLeft + basePadH,
                    insets.systemWindowInsetTop + basePadV,
                    insets.systemWindowInsetRight + basePadH,
                    insets.systemWindowInsetBottom + basePadV
                )
            }
            insets
        }

        // 1. 顶部状态与脚本调试卡片
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        xposedStatusView = TextView(this).apply {
            textSize = 13f
            if (xposedPrefsReady) {
                text = "LSPosed 共享配置正常：勾选后重启目标应用生效，点击列表项可详细配置。"
                setTextColor(Color.parseColor("#2E7D32"))
            } else {
                text = "未检测到 LSPosed 共享配置权限：请先在 LSPosed 中启用本模块，再重新打开此页面。"
                setTextColor(Color.parseColor("#C62828"))
            }
        }
        statusCard.addView(xposedStatusView)

        scriptStatusView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(4), 0, dp(6))
        }
        statusCard.addView(scriptStatusView)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val btnStart = Button(this).apply {
            text = "测试启动脚本"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                ScriptController.manualStart(this@MainActivity) { ok ->
                    if (isFinishing || isDestroyed) return@manualStart
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "已执行启动脚本（120Hz + 360Hz）" else "启动脚本执行失败，请检查 Root 授权",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshStatusText()
                }
            }
        }
        val btnStop = Button(this).apply {
            text = "测试关闭脚本"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                ScriptController.manualStop(this@MainActivity) { ok ->
                    if (isFinishing || isDestroyed) return@manualStop
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) "已执行关闭脚本并还原默认设置" else "关闭脚本执行失败，请检查 Root 授权",
                        Toast.LENGTH_SHORT
                    ).show()
                    refreshStatusText()
                }
            }
        }
        val btnRefresh = Button(this).apply {
            text = "刷新状态"
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { checkRootAndRefresh() }
        }
        btnRow.addView(btnStart)
        btnRow.addView(btnStop)
        btnRow.addView(btnRefresh)
        statusCard.addView(btnRow)
        root.addView(statusCard)

        // 2. 搜索与筛选栏
        val filterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(4))
        }
        searchBox = EditText(this).apply {
            hint = "搜索应用名或包名"
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        onlyEnabledCheck = CheckBox(this).apply {
            text = "仅已启用"
            textSize = 12f
        }
        showSystemCheck = CheckBox(this).apply {
            text = "系统"
            textSize = 12f
        }
        filterBar.addView(searchBox)
        filterBar.addView(onlyEnabledCheck)
        filterBar.addView(showSystemCheck)
        root.addView(filterBar)

        // 3. 应用列表
        adapter = AppListAdapter()
        val listView = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setBackgroundColor(Color.WHITE)
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, position, _ ->
                showConfigDialog(filteredApps[position])
            }
        }
        root.addView(listView)
        setContentView(root)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })
        showSystemCheck.setOnCheckedChangeListener { _, _ -> applyFilter() }
        onlyEnabledCheck.setOnCheckedChangeListener { _, _ -> applyFilter() }

        checkRootAndRefresh()
        loadInstalledApps()
    }

    override fun onResume() {
        super.onResume()
        refreshStatusText()
    }

    private fun checkRootAndRefresh() {
        rootStatusText = "检测中..."
        refreshStatusText()
        ScriptController.checkRootAvailable { ok ->
            if (isFinishing || isDestroyed) return@checkRootAvailable
            rootStatusText = if (ok) "Root 已授权" else "未获取 Root（脚本联动不可用）"
            refreshStatusText()
        }
    }

    private fun refreshStatusText() {
        val active = if (ScriptController.isScriptActive()) "运行中" else "未运行"
        val visPkgs = ScriptController.activeVisiblePackages()
        val visText = if (visPkgs.isEmpty()) "无" else visPkgs.joinToString(", ")
        scriptStatusView.text = "脚本引擎：$rootStatusText ｜ 当前状态：$active ｜ 可见联动应用：$visText"
    }

    private fun loadInstalledApps() {
        Thread {
            val pm = packageManager
            val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getInstalledApplications(0)
            }
            val loaded = apps
                .filter { it.packageName != packageName }
                .map { info ->
                    AppItem(
                        label = info.loadLabel(pm).toString(),
                        pkg = info.packageName,
                        icon = info.loadIcon(pm),
                        isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    )
                }
                .sortedWith(
                    compareByDescending<AppItem> { RuleConfig.isAnyEnabled(prefs, it.pkg) }
                        .thenBy { it.label.lowercase() }
                )

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                allApps.clear()
                allApps.addAll(loaded)
                applyFilter()
            }
        }.start()
    }

    private fun applyFilter() {
        val kw = searchBox.text.toString().trim().lowercase()
        val includeSystem = showSystemCheck.isChecked
        val onlyEnabled = onlyEnabledCheck.isChecked
        filteredApps.clear()
        for (app in allApps) {
            if (!includeSystem && app.isSystem) continue
            if (onlyEnabled && !RuleConfig.isAnyEnabled(prefs, app.pkg)) continue
            if (kw.isNotEmpty() &&
                !app.label.lowercase().contains(kw) &&
                !app.pkg.lowercase().contains(kw)
            ) continue
            filteredApps.add(app)
        }
        adapter.notifyDataSetChanged()
    }

    private fun persistRule(pkg: String, rule: AppRule, sendHotReload: Boolean): Boolean {
        if (!xposedPrefsReady) {
            Toast.makeText(this, "请先在 LSPosed 中启用本模块后再保存", Toast.LENGTH_SHORT).show()
            return false
        }
        val ok = RuleConfig.save(prefs, pkg, rule)
        if (!ok) {
            Toast.makeText(this, "配置写入失败", Toast.LENGTH_SHORT).show()
            return false
        }
        if (rule.scriptEnabled) {
            RuleConfig.grantBridgeVisibility(this, pkg)
        }
        if (sendHotReload) {
            val secret = RuleConfig.ensureSecret(prefs)
            try {
                sendBroadcast(RuleConfig.toHotReloadIntent(pkg, rule, secret))
            } catch (_: Throwable) {
            }
        }
        if (onlyEnabledCheck.isChecked) {
            applyFilter()
        } else {
            adapter.notifyDataSetChanged()
        }
        return true
    }

    private fun showConfigDialog(app: AppItem) {
        if (!xposedPrefsReady) {
            Toast.makeText(this, "请先在 LSPosed 中启用本模块", Toast.LENGTH_SHORT).show()
            return
        }
        val cur = RuleConfig.readRawForUi(prefs, app.pkg)

        val scroll = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
        }
        scroll.addView(box)

        fun sectionTitle(text: String) = TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.parseColor("#1565C0"))
            setPadding(0, dp(10), 0, dp(4))
        }

        fun numberRow(
            labelA: String, valA: Int, signedA: Boolean,
            labelB: String, valB: Int, signedB: Boolean
        ): Triple<LinearLayout, EditText, EditText> {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val inputA = EditText(this).apply {
                hint = labelA
                inputType = InputType.TYPE_CLASS_NUMBER or
                    if (signedA) InputType.TYPE_NUMBER_FLAG_SIGNED else 0
                setText(valA.toString())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val inputB = EditText(this).apply {
                hint = labelB
                inputType = InputType.TYPE_CLASS_NUMBER or
                    if (signedB) InputType.TYPE_NUMBER_FLAG_SIGNED else 0
                setText(valB.toString())
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(inputA)
            row.addView(inputB)
            return Triple(row, inputA, inputB)
        }

        fun makeSpinner(items: Array<String>, selectedIndex: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(selectedIndex.coerceIn(0, items.lastIndex))
        }

        // --- 总开关 ---
        val cbLayout = CheckBox(this).apply {
            text = "启用自定义宽高与黑边布局"
            isChecked = cur.layoutEnabled
        }
        val cbScript = CheckBox(this).apply {
            text = "随应用可见状态智能联动 120Hz + 360Hz 脚本"
            isChecked = cur.scriptEnabled
        }
        box.addView(cbLayout)
        box.addView(cbScript)

        // --- 尺寸与偏移 ---
        box.addView(sectionTitle("目标尺寸与偏移（像素）"))
        val (sizeRow, etW, etH) = numberRow("宽度(px)", cur.width, false, "高度(px)", cur.height, false)
        val (offRow, etOx, etOy) = numberRow("水平偏移 X(可负)", cur.offsetX, true, "垂直偏移 Y(可负)", cur.offsetY, true)
        box.addView(sizeRow)
        box.addView(offRow)

        box.addView(TextView(this).apply { text = "像素对齐步进"; textSize = 12f; setTextColor(Color.DKGRAY) })
        val spAlign = makeSpinner(ALIGN_LABELS, ALIGN_VALUES.indexOf(cur.alignStep).coerceAtLeast(1))
        box.addView(spAlign)

        box.addView(TextView(this).apply { text = "生效方向过滤"; textSize = 12f; setTextColor(Color.DKGRAY) })
        val spOrient = makeSpinner(ORIENT_LABELS, cur.orientMode)
        box.addView(spOrient)

        // --- Activity 过滤 ---
        box.addView(sectionTitle("Activity 页面过滤（避开登录页/扫码页等）"))
        val spActMode = makeSpinner(ACT_FILTER_LABELS, cur.actFilterMode)
        val etActRegex = EditText(this).apply {
            hint = "正则示例：Login|Pay|WebView|Scan"
            isSingleLine = true
            setText(cur.actRegex)
        }
        box.addView(spActMode)
        box.addView(etActRegex)

        // --- 核心优化选项 ---
        box.addView(sectionTitle("核心优化与防断触"))
        val cbAutoOrient = CheckBox(this).apply {
            text = "自动匹配横竖屏（方向不一致时互换宽高）"
            isChecked = cur.autoMatchOrientation
        }
        val cbTouchBlockers = CheckBox(this).apply {
            text = "四边零绘制占位 View（防一指按黑边导致画面断触）"
            isChecked = cur.touchBlockers
        }
        val cbCropInsets = CheckBox(this).apply {
            text = "按黑边像素裁剪 WindowInsets（防双层黑边/挖孔偏移）"
            isChecked = cur.cropWindowInsets
        }
        val cbImeShift = CheckBox(this).apply {
            text = "弹软键盘时冻结尺寸并上移避让"
            isChecked = cur.imeShiftUp
        }
        val cbFixIcons = CheckBox(this).apply {
            text = "黑边处自动修复浅色状态栏/导航栏图标反色"
            isChecked = cur.fixSysBarIcons
        }
        val cbGestureEx = CheckBox(this).apply {
            text = "黑边侧边手势排除（Android 10+ 降低误触侧滑返回）"
            isChecked = cur.gestureExclusion
        }
        box.addView(cbAutoOrient)
        box.addView(cbTouchBlockers)
        box.addView(cbCropInsets)
        box.addView(cbImeShift)
        box.addView(cbFixIcons)
        box.addView(cbGestureEx)

        // --- 进阶/兼容选项 ---
        box.addView(sectionTitle("进阶与兼容选项（默认关闭，按需开启）"))
        val cbSpoof = CheckBox(this).apply {
            text = "完整伪装分辨率（Display / WindowMetrics / Resources）"
            isChecked = cur.spoofDisplayMetrics
        }
        val etSurfacePct = EditText(this).apply {
            hint = "SurfaceHolder.setFixedSize 渲染缩放%（0=关闭，或填 50~100）"
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(cur.surfaceScalePct.toString())
        }
        val cbHotReload = CheckBox(this).apply {
            text = "允许调试期免重启热更新广播（首次开启需重启目标应用一次）"
            isChecked = cur.hotReload
        }
        box.addView(cbSpoof)
        box.addView(etSurfacePct)
        box.addView(cbHotReload)

        val dialog = AlertDialog.Builder(this)
            .setTitle("${app.label}\n${app.pkg}")
            .setView(scroll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val w = etW.text.toString().trim().toIntOrNull() ?: 0
                val h = etH.text.toString().trim().toIntOrNull() ?: 0
                if (cbLayout.isChecked && (w <= 0 || h <= 0)) {
                    Toast.makeText(this, "启用布局时，宽高必须为大于 0 的整数", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val ox = etOx.text.toString().trim().toIntOrNull() ?: 0
                val oy = etOy.text.toString().trim().toIntOrNull() ?: 0
                val sfRaw = etSurfacePct.text.toString().trim()
                val sf = if (sfRaw.isEmpty()) 0 else (sfRaw.toIntOrNull() ?: -1)
                if (sf != 0 && sf !in 50..100) {
                    Toast.makeText(this, "Surface 缩放比例需填 0（关闭）或 50~100", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val actMode = spActMode.selectedItemPosition
                val regexStr = etActRegex.text.toString().trim()
                if (actMode != RuleConfig.ACT_FILTER_ALL && regexStr.isNotEmpty()) {
                    try {
                        Pattern.compile(regexStr)
                    } catch (e: PatternSyntaxException) {
                        Toast.makeText(this, "Activity 正则语法错误：${e.description}", Toast.LENGTH_LONG).show()
                        return@setOnClickListener
                    }
                }

                var flags = 0
                if (cbAutoOrient.isChecked) flags = flags or RuleConfig.FLAG_AUTO_ORIENT
                if (cbCropInsets.isChecked) flags = flags or RuleConfig.FLAG_CROP_INSETS
                if (cbImeShift.isChecked) flags = flags or RuleConfig.FLAG_IME_SHIFT
                if (cbFixIcons.isChecked) flags = flags or RuleConfig.FLAG_FIX_SYSBAR_ICONS
                if (cbTouchBlockers.isChecked) flags = flags or RuleConfig.FLAG_TOUCH_BLOCKERS
                if (cbSpoof.isChecked) flags = flags or RuleConfig.FLAG_SPOOF_METRICS
                if (cbGestureEx.isChecked) flags = flags or RuleConfig.FLAG_GESTURE_EXCLUSION
                if (cbHotReload.isChecked) flags = flags or RuleConfig.FLAG_HOT_RELOAD

                val nextRule = AppRule(
                    layoutEnabled = cbLayout.isChecked,
                    scriptEnabled = cbScript.isChecked,
                    width = if (w > 0) w else cur.width,
                    height = if (h > 0) h else cur.height,
                    offsetX = ox,
                    offsetY = oy,
                    alignStep = ALIGN_VALUES[spAlign.selectedItemPosition.coerceIn(0, ALIGN_VALUES.lastIndex)],
                    orientMode = spOrient.selectedItemPosition,
                    surfaceScalePct = sf,
                    actFilterMode = actMode,
                    actRegex = regexStr,
                    flags = flags
                )

                // 只有目标进程启动时已处于启用态且开启了热更新，其广播接收器才在运行
                val receiverLive = cur.anyEnabled && cur.hotReload
                val needRestartForSpoof = nextRule.spoofDisplayMetrics && !cur.spoofDisplayMetrics
                val needRestartForHotReloadFlag = !cur.hotReload && nextRule.hotReload

                if (persistRule(app.pkg, nextRule, sendHotReload = receiverLive)) {
                    val tip = when {
                        receiverLive && needRestartForSpoof ->
                            "已保存并推送热更新（首次开启分辨率伪装需重启目标应用生效）"
                        receiverLive ->
                            "已保存并即时热更新"
                        needRestartForHotReloadFlag ->
                            "已保存，重启目标应用一次后后续修改即可免重启热更新"
                        else ->
                            "已保存，重启目标应用后生效"
                    }
                    Toast.makeText(this, tip, Toast.LENGTH_LONG).show()
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private inner class AppListAdapter : BaseAdapter() {
        override fun getCount(): Int = filteredApps.size
        override fun getItem(position: Int): AppItem = filteredApps[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(8), dp(6), dp(8))

                val icon = ImageView(this@MainActivity).apply {
                    id = ID_ICON
                    layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        marginEnd = dp(10)
                    }
                }
                val textBox = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(this@MainActivity).apply {
                        id = ID_TITLE
                        textSize = 15f
                        setTextColor(Color.BLACK)
                    })
                    addView(TextView(this@MainActivity).apply {
                        id = ID_SUB
                        textSize = 12f
                        setTextColor(Color.DKGRAY)
                    })
                }
                val toggleBox = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(CheckBox(this@MainActivity).apply {
                        id = ID_CHK_LAYOUT
                        text = "布局"
                        textSize = 11f
                        isFocusable = false
                        isFocusableInTouchMode = false
                    })
                    addView(CheckBox(this@MainActivity).apply {
                        id = ID_CHK_SCRIPT
                        text = "脚本"
                        textSize = 11f
                        isFocusable = false
                        isFocusableInTouchMode = false
                    })
                }
                addView(icon)
                addView(textBox)
                addView(toggleBox)
            }

            val item = filteredApps[position]
            val rule = RuleConfig.readRawForUi(prefs, item.pkg)

            row.findViewById<ImageView>(ID_ICON).setImageDrawable(item.icon)
            row.findViewById<TextView>(ID_TITLE).text = item.label
            row.findViewById<TextView>(ID_SUB).text = buildSummary(item.pkg, rule)

            val chkLayout = row.findViewById<CheckBox>(ID_CHK_LAYOUT)
            val chkScript = row.findViewById<CheckBox>(ID_CHK_SCRIPT)

            chkLayout.setOnCheckedChangeListener(null)
            chkLayout.isChecked = rule.layoutEnabled
            chkLayout.setOnCheckedChangeListener { _, checked ->
                val latest = RuleConfig.readRawForUi(prefs, item.pkg)
                val updated = latest.copy(layoutEnabled = checked)
                val canHot = latest.anyEnabled && latest.hotReload
                if (!persistRule(item.pkg, updated, sendHotReload = canHot)) {
                    chkLayout.setOnCheckedChangeListener(null)
                    chkLayout.isChecked = !checked
                    notifyDataSetChanged()
                }
            }

            chkScript.setOnCheckedChangeListener(null)
            chkScript.isChecked = rule.scriptEnabled
            chkScript.setOnCheckedChangeListener { _, checked ->
                val latest = RuleConfig.readRawForUi(prefs, item.pkg)
                val updated = latest.copy(scriptEnabled = checked)
                val canHot = latest.anyEnabled && latest.hotReload
                if (!persistRule(item.pkg, updated, sendHotReload = canHot)) {
                    chkScript.setOnCheckedChangeListener(null)
                    chkScript.isChecked = !checked
                    notifyDataSetChanged()
                }
            }

            return row
        }

        private fun buildSummary(pkg: String, rule: AppRule): String {
            if (!rule.anyEnabled) return pkg
            val parts = ArrayList<String>(3)
            if (rule.layoutEnabled) {
                val oTag = when (rule.orientMode) {
                    RuleConfig.ORIENT_LANDSCAPE_ONLY -> "横"
                    RuleConfig.ORIENT_PORTRAIT_ONLY -> "竖"
                    else -> "全"
                }
                val offTag = if (rule.offsetX != 0 || rule.offsetY != 0) " (${rule.offsetX},${rule.offsetY})" else ""
                parts.add("布局 ${rule.width}×${rule.height}[$oTag]$offTag")
            }
            if (rule.scriptEnabled) {
                parts.add("高刷脚本")
            }
            return "$pkg\n${parts.joinToString(" · ")}"
        }
    }
}
