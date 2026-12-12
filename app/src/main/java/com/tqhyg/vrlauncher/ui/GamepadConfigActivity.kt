package com.tqhyg.vrlauncher.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.input.EvdevBinding
import com.tqhyg.vrlauncher.input.EvdevSourceType
import com.tqhyg.vrlauncher.input.GamepadAction
import com.tqhyg.vrlauncher.input.GamepadMapping
import com.tqhyg.vrlauncher.privileged.IGamepadCallback
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Dedicated 2D Gamepad Key-Binding & Live Testing Activity.
 * - Tab 1 ("按键绑定"): Guided wizard + per-action custom evdev key/axis rebinding + axis invert + reset.
 * - Tab 2 ("实时测试"): Live dual-stick & RT visual radar + logical button highlight grid + raw evdev log.
 */
class GamepadConfigActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var vrTheme: VrTheme
    private lateinit var mapping: GamepadMapping
    private lateinit var privilegeManager: PrivilegeManager

    private var activeTab = 0 // 0 = Bind, 1 = Test
    private var grabbedDeviceName: String = ""
    private var isGrabbed: Boolean = false

    // Binding state
    private var listeningAction: GamepadAction? = null
    private var wizardQueue: MutableList<GamepadAction> = mutableListOf()
    private var ignoreAxisUntilMs: Long = 0L

    // UI references
    private lateinit var tvStatusBanner: TextView
    private lateinit var tvPromptBanner: TextView
    private lateinit var btnTabBind: Button
    private lateinit var btnTabTest: Button
    private lateinit var bindContainer: LinearLayout
    private lateinit var testContainer: LinearLayout
    private val bindingValueViews = HashMap<GamepadAction, TextView>()
    private val bindingCardViews = HashMap<GamepadAction, LinearLayout>()

    // Test page UI references
    private lateinit var stickRadarView: StickRadarView
    private val testTileViews = HashMap<String, TextView>()
    private lateinit var tvRawLog: TextView
    private val rawLogLines = ArrayDeque<String>()

    private val gamepadCallback = object : IGamepadCallback.Stub() {
        override fun onRawEvdevKey(linuxCode: Int, value: Int) {
            runOnUiThread { handleRawKey(linuxCode, value) }
        }

        override fun onRawEvdevAxis(
            linuxCode: Int,
            normCentered: Float,
            normTrigger: Float,
            rawValue: Int
        ) {
            runOnUiThread { handleRawAxis(linuxCode, normCentered, normTrigger, rawValue) }
        }

        override fun onGamepadGrabStateChanged(grabbed: Boolean, deviceName: String?) {
            runOnUiThread {
                isGrabbed = grabbed
                grabbedDeviceName = deviceName.orEmpty()
                refreshStatusBanner()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VrPreferences(this)
        vrTheme = VrTheme(this, prefs)
        mapping = GamepadMapping(this)
        privilegeManager = PrivilegeManager(this)
        title = "手柄按键绑定与测试"

        buildUi()
        privilegeManager.connect()

        lifecycleScope.launch {
            privilegeManager.status.collect { status ->
                refreshStatusBanner()
                if (status == PrivilegeStatus.CONNECTED_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_SHELL
                ) {
                    startGrab()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (privilegeManager.service != null) startGrab()
    }

    override fun onPause() {
        stopGrab()
        super.onPause()
    }

    override fun onDestroy() {
        stopGrab()
        privilegeManager.disconnect(releaseDisplaysKeepApps = false)
        super.onDestroy()
    }

    private fun startGrab() {
        Thread { runCatching { privilegeManager.service?.startGamepadGrab(gamepadCallback) } }.start()
    }

    private fun stopGrab() {
        Thread { runCatching { privilegeManager.service?.stopGamepadGrab() } }.start()
    }

    // ==================== RAW EVDEV HANDLING ====================

    private fun handleRawKey(linuxCode: Int, value: Int) {
        appendRawLog("KEY  code=$linuxCode (${EvdevBinding.linuxKeyName(linuxCode)})  val=$value")

        // Binding capture mode (only on press value == 1)
        val target = listeningAction
        if (target != null && value == 1) {
            if (!target.isAxis) {
                mapping.setBinding(target, EvdevBinding(EvdevSourceType.KEY, linuxCode))
                onBindingCaptured(target, EvdevBinding(EvdevSourceType.KEY, linuxCode))
                return
            }
        }

        // Test dashboard highlight
        val mapped = mapping.findActionForKey(linuxCode)
        if (mapped != null) {
            highlightTestTile(mapped.key, value == 1)
            if (mapped == GamepadAction.BTN_RT) {
                stickRadarView.rtValue = if (value == 1) 1f else 0f
                stickRadarView.invalidate()
            }
        }
        // Also support digital DPAD keys in test view
        when (linuxCode) {
            544 -> highlightTestTile("dpad_up", value == 1)
            545 -> highlightTestTile("dpad_down", value == 1)
            546 -> highlightTestTile("dpad_left", value == 1)
            547 -> highlightTestTile("dpad_right", value == 1)
        }
    }

    private fun handleRawAxis(
        linuxCode: Int,
        normCentered: Float,
        normTrigger: Float,
        rawValue: Int
    ) {
        val now = System.currentTimeMillis()
        if (abs(normCentered) > 0.25f || normTrigger > 0.25f || linuxCode == 16 || linuxCode == 17) {
            appendRawLog(
                "ABS  code=$linuxCode (${EvdevBinding.linuxAbsName(linuxCode)})  " +
                    "c=${String.format("%.2f", normCentered)} t=${String.format("%.2f", normTrigger)} raw=$rawValue"
            )
        }

        // Binding capture mode for axes or RT trigger
        val target = listeningAction
        if (target != null && now >= ignoreAxisUntilMs) {
            if (target == GamepadAction.BTN_RT && normTrigger > 0.65f) {
                val b = EvdevBinding(EvdevSourceType.ABS_AXIS, linuxCode)
                mapping.setBinding(target, b)
                onBindingCaptured(target, b)
                return
            } else if (target.isAxis) {
                val isHat = (target == GamepadAction.AXIS_HAT_X || target == GamepadAction.AXIS_HAT_Y)
                if (isHat && rawValue != 0) {
                    val b = EvdevBinding(EvdevSourceType.ABS_AXIS, linuxCode)
                    mapping.setBinding(target, b)
                    onBindingCaptured(target, b)
                    return
                } else if (!isHat && abs(normCentered) > 0.72f) {
                    val b = EvdevBinding(EvdevSourceType.ABS_AXIS, linuxCode, inverted = false)
                    mapping.setBinding(target, b)
                    onBindingCaptured(target, b)
                    return
                }
            }
        }

        // Update Test dashboard visuals
        val matches = mapping.findActionsForAxis(linuxCode)
        for ((action, binding) in matches) {
            val signed = if (binding.inverted) -normCentered else normCentered
            when (action) {
                GamepadAction.AXIS_LX -> {
                    stickRadarView.lx = signed
                    stickRadarView.invalidate()
                }
                GamepadAction.AXIS_LY -> {
                    stickRadarView.ly = signed
                    stickRadarView.invalidate()
                }
                GamepadAction.AXIS_RX -> {
                    stickRadarView.rx = signed
                    stickRadarView.invalidate()
                }
                GamepadAction.AXIS_RY -> {
                    stickRadarView.ry = signed
                    stickRadarView.invalidate()
                }
                GamepadAction.BTN_RT -> {
                    stickRadarView.rtValue = normTrigger
                    stickRadarView.invalidate()
                    highlightTestTile(GamepadAction.BTN_RT.key, normTrigger > 0.55f)
                }
                GamepadAction.AXIS_HAT_X -> {
                    highlightTestTile("dpad_left", rawValue < 0)
                    highlightTestTile("dpad_right", rawValue > 0)
                }
                GamepadAction.AXIS_HAT_Y -> {
                    highlightTestTile("dpad_up", rawValue < 0)
                    highlightTestTile("dpad_down", rawValue > 0)
                }
                else -> {}
            }
        }
    }

    private fun onBindingCaptured(action: GamepadAction, binding: EvdevBinding) {
        Toast.makeText(this, "已绑定 ${action.label} → ${binding.formatLabel()}", Toast.LENGTH_SHORT).show()
        ignoreAxisUntilMs = System.currentTimeMillis() + 550L
        listeningAction = null
        refreshBindingList()

        if (wizardQueue.isNotEmpty()) {
            val next = wizardQueue.removeAt(0)
            startListeningFor(next)
        } else {
            refreshPromptBanner()
        }
    }

    private fun startListeningFor(action: GamepadAction) {
        listeningAction = action
        ignoreAxisUntilMs = System.currentTimeMillis() + 350L
        refreshBindingList()
        refreshPromptBanner()
    }

    private fun startGuidedWizard() {
        wizardQueue = mutableListOf(
            GamepadAction.BTN_A,
            GamepadAction.BTN_B,
            GamepadAction.BTN_X,
            GamepadAction.BTN_Y,
            GamepadAction.BTN_LB,
            GamepadAction.BTN_RB,
            GamepadAction.BTN_RT,
            GamepadAction.BTN_LS,
            GamepadAction.BTN_RS,
            GamepadAction.BTN_SELECT,
            GamepadAction.BTN_START,
            GamepadAction.AXIS_LX,
            GamepadAction.AXIS_LY,
            GamepadAction.AXIS_RX,
            GamepadAction.AXIS_RY
        )
        val first = wizardQueue.removeAt(0)
        startListeningFor(first)
    }

    // ==================== UI CONSTRUCTION ====================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0A0E1A"))
            setPadding(32, 32, 32, 24)
        }

        // Status banner
        tvStatusBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#16233D"))
            setPadding(28, 22, 28, 22)
        }
        root.addView(tvStatusBanner, matchWrap(bottomMargin = 16))

        // Tab Switcher Row
        val tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnTabBind = Button(this).apply {
            text = "1. 按键绑定校准"
            isAllCaps = false
            setOnClickListener { switchTab(0) }
        }
        btnTabTest = Button(this).apply {
            text = "2. 实时按键测试"
            isAllCaps = false
            setOnClickListener { switchTab(1) }
        }
        tabRow.addView(btnTabBind, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = 8 })
        tabRow.addView(btnTabTest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = 8 })
        root.addView(tabRow, matchWrap(bottomMargin = 14))

        // Active prompt banner (shown during listening/wizard)
        tvPromptBanner = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            setBackgroundColor(vrTheme.accentColor)
            setPadding(28, 24, 28, 24)
            visibility = View.GONE
        }
        root.addView(tvPromptBanner, matchWrap(bottomMargin = 14))

        // Scrollable body
        val scroll = ScrollView(this)
        val bodyWrapper = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(bodyWrapper, matchWrap())

        bindContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        testContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        bodyWrapper.addView(bindContainer, matchWrap())
        bodyWrapper.addView(testContainer, matchWrap())

        buildBindTab()
        buildTestTab()

        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        switchTab(0)
        refreshStatusBanner()
        refreshBindingList()
    }

    private fun buildBindTab() {
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val btnWizard = Button(this).apply {
            text = "一键顺序向导绑定"
            isAllCaps = false
            setBackgroundColor(vrTheme.accentColor)
            setTextColor(Color.WHITE)
            setOnClickListener { startGuidedWizard() }
        }
        val btnSkip = Button(this).apply {
            text = "跳过/取消"
            isAllCaps = false
            setOnClickListener {
                if (wizardQueue.isNotEmpty()) {
                    startListeningFor(wizardQueue.removeAt(0))
                } else {
                    listeningAction = null
                    refreshBindingList()
                    refreshPromptBanner()
                }
            }
        }
        val btnReset = Button(this).apply {
            text = "恢复默认"
            isAllCaps = false
            setOnClickListener {
                mapping.resetAllToDefaults()
                listeningAction = null
                wizardQueue.clear()
                refreshBindingList()
                refreshPromptBanner()
                Toast.makeText(this@GamepadConfigActivity, "已恢复默认映射", Toast.LENGTH_SHORT).show()
            }
        }
        actionRow.addView(btnWizard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply { rightMargin = 8 })
        actionRow.addView(btnSkip, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply { rightMargin = 8 })
        actionRow.addView(btnReset, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        bindContainer.addView(actionRow, matchWrap(bottomMargin = 16))

        for (action in GamepadAction.entries) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(Color.parseColor("#141E33"))
                setPadding(24, 20, 20, 20)
                gravity = Gravity.CENTER_VERTICAL
                setOnClickListener {
                    wizardQueue.clear()
                    startListeningFor(action)
                }
            }
            val leftCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val tvName = TextView(this).apply {
                text = "${action.label} · ${action.desc}"
                textSize = 14f
                setTextColor(Color.WHITE)
            }
            val tvVal = TextView(this).apply {
                textSize = 13f
                setTextColor(Color.parseColor("#90CAF9"))
            }
            leftCol.addView(tvName)
            leftCol.addView(tvVal)
            card.addView(leftCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            if (action.isAxis) {
                val btnInv = Button(this).apply {
                    text = "反向"
                    isAllCaps = false
                    setOnClickListener {
                        val cur = mapping.getBinding(action)
                        mapping.setBinding(action, cur.copy(inverted = !cur.inverted))
                        refreshBindingList()
                    }
                }
                card.addView(btnInv, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }

            bindingValueViews[action] = tvVal
            bindingCardViews[action] = card
            bindContainer.addView(card, matchWrap(bottomMargin = 10))
        }
    }

    private fun buildTestTab() {
        // 1. Visual Dual-Stick & RT Radar
        stickRadarView = StickRadarView(this, vrTheme.accentColor)
        testContainer.addView(
            stickRadarView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 380).apply { bottomMargin = 16 }
        )

        // 2. Logical Button Grid
        val grid = GridLayout(this).apply {
            columnCount = 3
            useDefaultMargins = true
        }
        val tiles = listOf(
            Pair(GamepadAction.BTN_A.key, "A\n${if (prefs.xboxABackBConfirm) "返回" else "确认"}"),
            Pair(GamepadAction.BTN_B.key, "B\n${if (prefs.xboxABackBConfirm) "确认" else "返回"}"),
            Pair(GamepadAction.BTN_X.key, "X\n菜单/长按关"),
            Pair(GamepadAction.BTN_Y.key, "Y\n筛选/键盘"),
            Pair(GamepadAction.BTN_LB.key, "LB\n左切面板"),
            Pair(GamepadAction.BTN_RB.key, "RB\n右切面板"),
            Pair(GamepadAction.BTN_RT.key, "RT\n鼠标点击"),
            Pair(GamepadAction.BTN_LS.key, "LS\n软键盘开关"),
            Pair(GamepadAction.BTN_RS.key, "RS\n视角回正"),
            Pair(GamepadAction.BTN_SELECT.key, "Select\n全景概览"),
            Pair(GamepadAction.BTN_START.key, "Start\n主页/控制"),
            Pair("dpad_up", "十字键 ↑"),
            Pair("dpad_down", "十字键 ↓"),
            Pair("dpad_left", "十字键 ←"),
            Pair("dpad_right", "十字键 →")
        )

        tiles.forEach { (id, label) ->
            val tv = TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 13f
                setTextColor(Color.WHITE)
                setBackgroundColor(Color.parseColor("#182540"))
                setPadding(12, 22, 12, 22)
            }
            val lp = GridLayout.LayoutParams().apply {
                width = 0
                height = ViewGroup.LayoutParams.WRAP_CONTENT
                columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                setMargins(6, 6, 6, 6)
            }
            testTileViews[id] = tv
            grid.addView(tv, lp)
        }
        testContainer.addView(grid, matchWrap(bottomMargin = 16))

        // 3. Raw Evdev Event Monitor
        val tvLogTitle = TextView(this).apply {
            text = "实时原始 evdev 事件流（用于排查硬件键码与轴号）："
            textSize = 13f
            setTextColor(Color.parseColor("#90CAF9"))
            setPadding(0, 8, 0, 8)
        }
        testContainer.addView(tvLogTitle)

        tvRawLog = TextView(this).apply {
            text = "等待手柄输入..."
            textSize = 12f
            setTextColor(Color.parseColor("#CFD8DC"))
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(20, 18, 20, 18)
        }
        testContainer.addView(tvRawLog, matchWrap(bottomMargin = 24))
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        bindContainer.visibility = if (tab == 0) View.VISIBLE else View.GONE
        testContainer.visibility = if (tab == 1) View.VISIBLE else View.GONE
        btnTabBind.setBackgroundColor(if (tab == 0) vrTheme.accentColor else Color.parseColor("#1E293B"))
        btnTabTest.setBackgroundColor(if (tab == 1) vrTheme.accentColor else Color.parseColor("#1E293B"))
        btnTabBind.setTextColor(Color.WHITE)
        btnTabTest.setTextColor(Color.WHITE)
        if (tab == 1) {
            listeningAction = null
            wizardQueue.clear()
            refreshPromptBanner()
        }
    }

    private fun refreshStatusBanner() {
        val priv = privilegeManager.status.value
        tvStatusBanner.text = when {
            isGrabbed -> "已独占接管手柄：$grabbedDeviceName（原始 evdev 事件已实时接入）"
            priv == PrivilegeStatus.CONNECTED_ROOT || priv == PrivilegeStatus.CONNECTED_SHIZUKU_ROOT ->
                "特权服务已连接（Root），正在扫描已配对的蓝牙手柄..."
            else -> "特权服务状态：$priv（需要 Root 权限读取 /dev/input/event* 进行独占绑定）"
        }
    }

    private fun refreshPromptBanner() {
        val target = listeningAction
        if (target == null) {
            tvPromptBanner.visibility = View.GONE
            return
        }
        tvPromptBanner.visibility = View.VISIBLE
        val hint = when {
            target == GamepadAction.BTN_RT -> "请按下【RT 扳机】到底"
            target.isAxis -> "请将【${target.label}】推到底"
            else -> "请按下手柄上的【${target.label}】"
        }
        val remain = if (wizardQueue.isNotEmpty()) "（向导剩余 ${wizardQueue.size} 项）" else ""
        tvPromptBanner.text = "正在监听：$hint$remain"
    }

    private fun refreshBindingList() {
        for (action in GamepadAction.entries) {
            val b = mapping.getBinding(action)
            bindingValueViews[action]?.text = "当前绑定：${b.formatLabel()}"
            val isListening = listeningAction == action
            bindingCardViews[action]?.setBackgroundColor(
                if (isListening) vrTheme.accentColor else Color.parseColor("#141E33")
            )
        }
    }

    private fun highlightTestTile(id: String, pressed: Boolean) {
        testTileViews[id]?.setBackgroundColor(
            if (pressed) vrTheme.accentColor else Color.parseColor("#182540")
        )
    }

    private fun appendRawLog(line: String) {
        rawLogLines.addFirst(line)
        while (rawLogLines.size > 8) rawLogLines.removeLast()
        tvRawLog.text = rawLogLines.joinToString("\n")
    }

    private fun matchWrap(bottomMargin: Int = 0) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { this.bottomMargin = bottomMargin }

    /**
     * Custom Canvas view rendering Left Stick, Right Stick, and RT Trigger in real time.
     */
    private class StickRadarView(context: Context, private val accentColor: Int) : View(context) {
        var lx = 0f
        var ly = 0f
        var rx = 0f
        var ry = 0f
        var rtValue = 0f

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#141E33") }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.parseColor("#475569")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accentColor }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 28f
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRoundRect(RectF(0f, 0f, w, h), 20f, 20f, bgPaint)

            val radius = (minOf(w / 4f, h / 2f) - 44f).coerceAtLeast(50f)
            val cy = h * 0.44f
            val lcx = w * 0.27f
            val rcx = w * 0.73f

            drawStick(canvas, lcx, cy, radius, lx, ly, "左摇杆 (${String.format("%.1f, %.1f", lx, ly)})")
            drawStick(canvas, rcx, cy, radius, rx, ry, "右摇杆 (${String.format("%.1f, %.1f", rx, ry)})")

            // RT Trigger progress bar at bottom
            val barRect = RectF(40f, h - 52f, w - 40f, h - 22f)
            canvas.drawRoundRect(barRect, 12f, 12f, ringPaint)
            val fillRight = barRect.left + barRect.width() * rtValue.coerceIn(0f, 1f)
            if (fillRight > barRect.left + 4f) {
                canvas.drawRoundRect(RectF(barRect.left, barRect.top, fillRight, barRect.bottom), 12f, 12f, dotPaint)
            }
            textPaint.textSize = 24f
            canvas.drawText("RT 扳机：${(rtValue * 100).toInt()}%", w / 2f, h - 62f, textPaint)
        }

        private fun drawStick(canvas: Canvas, cx: Float, cy: Float, r: Float, x: Float, y: Float, label: String) {
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawLine(cx - r, cy, cx + r, cy, ringPaint)
            canvas.drawLine(cx, cy - r, cx, cy + r, ringPaint)
            val dx = cx + x.coerceIn(-1f, 1f) * (r - 12f)
            val dy = cy + y.coerceIn(-1f, 1f) * (r - 12f)
            canvas.drawCircle(dx, dy, 16f, dotPaint)
            textPaint.textSize = 26f
            canvas.drawText(label, cx, cy + r + 34f, textPaint)
        }
    }
}
