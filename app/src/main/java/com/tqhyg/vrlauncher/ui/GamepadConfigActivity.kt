package com.tqhyg.vrlauncher.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.tabs.TabLayout
import com.tqhyg.vrlauncher.input.EvdevBinding
import com.tqhyg.vrlauncher.input.EvdevSourceType
import com.tqhyg.vrlauncher.input.GamepadAction
import com.tqhyg.vrlauncher.input.GamepadMapping
import com.tqhyg.vrlauncher.privileged.IGamepadCallback
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import com.tqhyg.vrlauncher.ui.Md2Ui.dp
import com.tqhyg.vrlauncher.ui.Md2Ui.dpF
import com.tqhyg.vrlauncher.ui.Md2Ui.makeCard
import com.tqhyg.vrlauncher.ui.Md2Ui.makeFilledButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeOutlinedButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeScrollContainer
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Material Design 2 Gamepad Key-Binding & Live Testing Activity.
 * - Tab 1 ("按键绑定"): Fixed-height prompt banner (zero layout jump), guided wizard with 750ms cooldown +
 *   duplicate axis/key exclusion + explicit directional instructions, per-action rebinding, and LT support.
 * - Tab 2 ("实时测试"): Dual-stick + LT/RT visual radar, 16-tile logical button highlight grid, and raw evdev log.
 */
class GamepadConfigActivity : AppCompatActivity() {

    private lateinit var mapping: GamepadMapping
    private lateinit var privilegeManager: PrivilegeManager
    private val uiHandler = Handler(Looper.getMainLooper())

    private var activeTab = 0 // 0 = Bind, 1 = Test
    private var grabbedDeviceName: String = ""
    private var isGrabbed: Boolean = false

    // Binding state
    private var listeningAction: GamepadAction? = null
    private var wizardQueue: MutableList<GamepadAction> = mutableListOf()
    private var wizardTotalSteps: Int = 0
    private val wizardUsedAxisCodes = HashSet<Int>()
    private val wizardUsedKeyCodes = HashSet<Int>()
    private var cooldownUntilMs: Long = 0L
    private var waitingForNeutralAxis: Int = -1
    private var waitingForNeutralTrigger: Int = -1

    // UI references
    private lateinit var tvStatusSubtitle: TextView
    private lateinit var promptCard: MaterialCardView
    private lateinit var tvPromptTitle: TextView
    private lateinit var tvPromptSub: TextView
    private lateinit var bindScroll: ScrollView
    private lateinit var testScroll: ScrollView
    private val bindingValueViews = HashMap<GamepadAction, TextView>()
    private val bindingCardViews = HashMap<GamepadAction, MaterialCardView>()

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
                refreshStatusText()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mapping = GamepadMapping(this)
        privilegeManager = PrivilegeManager(this)
        buildUi()

        lifecycleScope.launch {
            privilegeManager.status.collect { status ->
                refreshStatusText()
                if (status == PrivilegeStatus.CONNECTED_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_ROOT ||
                    status == PrivilegeStatus.CONNECTED_SHIZUKU_SHELL
                ) {
                    startGrabbing()
                }
            }
        }
        privilegeManager.connect()
    }

    override fun onResume() {
        super.onResume()
        startGrabbing()
    }

    override fun onPause() {
        super.onPause()
        runCatching { privilegeManager.service?.stopGamepadGrab() }
    }

    override fun onDestroy() {
        uiHandler.removeCallbacksAndMessages(null)
        runCatching { privilegeManager.service?.stopGamepadGrab() }
        privilegeManager.disconnect(releaseDisplaysKeepApps = false)
        super.onDestroy()
    }

    private fun startGrabbing() {
        val svc = privilegeManager.service ?: return
        Thread {
            runCatching { svc.startGamepadGrab(gamepadCallback) }
        }.start()
    }

    private fun buildUi() {
        val (root, _, bodyHost) = Md2Ui.createScaffold(this, "手柄校准与测试", showBack = !isTaskRoot)

        // Compact connection status bar
        tvStatusSubtitle = TextView(this).apply {
            textSize = 12.5f
            setTextColor(Md2Ui.TEXT_SECONDARY)
            setBackgroundColor(Color.parseColor("#111722"))
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        bodyHost.addView(
            tvStatusSubtitle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Material 2 TabLayout
        val tabLayout = TabLayout(this).apply {
            setBackgroundColor(Md2Ui.TOOLBAR_BG)
            setTabTextColors(Md2Ui.TEXT_SECONDARY, Md2Ui.PRIMARY)
            setSelectedTabIndicatorColor(Md2Ui.PRIMARY)
            addTab(newTab().setText("按键绑定"))
            addTab(newTab().setText("实时测试"))
            addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
                override fun onTabSelected(tab: TabLayout.Tab?) {
                    switchTab(tab?.position ?: 0)
                }
                override fun onTabUnselected(tab: TabLayout.Tab?) {}
                override fun onTabReselected(tab: TabLayout.Tab?) {}
            })
        }
        bodyHost.addView(
            tabLayout,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )

        // Fixed-height prompt banner (ALWAYS visible in Tab 1 so list NEVER jumps!)
        promptCard = MaterialCardView(this).apply {
            setCardBackgroundColor(Color.parseColor("#162336"))
            radius = dpF(12f)
            strokeColor = Md2Ui.CARD_STROKE
            strokeWidth = dp(1)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(74)
            ).apply {
                setMargins(dp(16), dp(10), dp(16), dp(6))
            }
        }
        val promptInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        tvPromptTitle = TextView(this).apply {
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Md2Ui.TEXT_PRIMARY)
            maxLines = 1
        }
        tvPromptSub = TextView(this).apply {
            textSize = 12f
            setTextColor(Md2Ui.TEXT_SECONDARY)
            maxLines = 1
            setPadding(0, dp(3), 0, 0)
        }
        promptInner.addView(tvPromptTitle)
        promptInner.addView(tvPromptSub)
        promptCard.addView(promptInner)
        bodyHost.addView(promptCard)

        // Tab 1: Binding ScrollView
        val (bScroll, bContent) = makeScrollContainer()
        bindScroll = bScroll
        buildBindContent(bContent)
        bodyHost.addView(
            bindScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        // Tab 2: Testing ScrollView
        val (tScroll, tContent) = makeScrollContainer()
        testScroll = tScroll
        testScroll.visibility = View.GONE
        buildTestContent(tContent)
        bodyHost.addView(
            testScroll,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        setContentView(root)
        refreshPromptBanner()
        refreshStatusText()
        refreshAllBindingViews()
    }

    private fun buildBindContent(container: LinearLayout) {
        // Wizard control row
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        btnRow.addView(makeFilledButton("一键依次绑定") { startGuidedWizard() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                marginEnd = dp(6)
            }
        })
        btnRow.addView(makeOutlinedButton("跳过") { skipCurrentWizardStep() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply {
                marginEnd = dp(6)
            }
        })
        btnRow.addView(makeOutlinedButton("取消") { cancelListening() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f)
        })
        container.addView(btnRow)

        container.addView(makeOutlinedButton("恢复默认映射") {
            cancelListening()
            mapping.resetAllToDefaults()
            refreshAllBindingViews()
            Toast.makeText(this, "已恢复默认映射", Toast.LENGTH_SHORT).show()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        })

        // Action cards
        for (action in GamepadAction.entries) {
            val (card, box) = makeCard(innerPaddingDp = 12)
            card.isClickable = true
            card.isFocusable = true
            card.setOnClickListener { beginSingleBind(action) }

            val topRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val leftCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            leftCol.addView(TextView(this).apply {
                text = "${action.label}  ·  ${action.desc}"
                textSize = 14f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Md2Ui.TEXT_PRIMARY)
            })
            val tvVal = TextView(this).apply {
                textSize = 12.5f
                setTextColor(Md2Ui.PRIMARY)
                setPadding(0, dp(3), 0, 0)
            }
            bindingValueViews[action] = tvVal
            leftCol.addView(tvVal)
            topRow.addView(leftCol)

            if (action.isAxis) {
                val btnInv = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    text = "反转"
                    textSize = 12f
                    isAllCaps = false
                    minWidth = 0
                    minimumWidth = 0
                    cornerRadius = dp(8)
                    strokeColor = ColorStateList.valueOf(Md2Ui.CARD_STROKE)
                    setTextColor(Md2Ui.TEXT_PRIMARY)
                    setOnClickListener {
                        val cur = mapping.getBinding(action)
                        mapping.setBinding(action, cur.copy(inverted = !cur.inverted))
                        refreshAllBindingViews()
                    }
                }
                topRow.addView(btnInv)
            }

            box.addView(topRow)
            bindingCardViews[action] = card
            container.addView(card)
        }
    }

    private fun buildTestContent(container: LinearLayout) {
        // Stick + LT/RT Radar Card
        val (radarCard, radarBox) = makeCard(innerPaddingDp = 10)
        stickRadarView = StickRadarView(this)
        radarBox.addView(
            stickRadarView,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(195))
        )
        container.addView(radarCard)

        // 16-tile logical button highlight grid
        val (gridCard, gridBox) = makeCard(innerPaddingDp = 10)
        val tiles = listOf(
            "A", "B", "X", "Y",
            "LB", "RB", "LT", "RT",
            "LS", "RS", "Select", "Start",
            "↑", "↓", "←", "→"
        )
        val grid = GridLayout(this).apply {
            columnCount = 4
            rowCount = 4
        }
        for (name in tiles) {
            val tv = TextView(this).apply {
                text = name
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setTextColor(Md2Ui.TEXT_SECONDARY)
                setBackgroundColor(Color.parseColor("#1E293B"))
                setPadding(dp(4), dp(12), dp(4), dp(12))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    setMargins(dp(4), dp(4), dp(4), dp(4))
                }
            }
            testTileViews[name] = tv
            grid.addView(tv)
        }
        gridBox.addView(grid)
        // Full-width Home / Guide key test tile below the 4x4 grid
        val homeTile = TextView(this).apply {
            text = "Home / 西瓜键"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Md2Ui.TEXT_SECONDARY)
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(4), dp(12), dp(4), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
        }
        testTileViews["Home"] = homeTile
        gridBox.addView(homeTile)
        container.addView(gridCard)

        // Raw evdev log card
        val (logCard, logBox) = makeCard(innerPaddingDp = 12)
        logBox.addView(TextView(this).apply {
            text = "原始 evdev 事件"
            textSize = 12.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Md2Ui.PRIMARY)
            setPadding(0, 0, 0, dp(6))
        })
        tvRawLog = TextView(this).apply {
            text = "按下手柄任意按键或推动摇杆..."
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        logBox.addView(tvRawLog)
        container.addView(logCard)
    }

    private fun switchTab(tab: Int) {
        activeTab = tab
        if (tab == 1) cancelListening()
        promptCard.visibility = if (tab == 0) View.VISIBLE else View.GONE
        bindScroll.visibility = if (tab == 0) View.VISIBLE else View.GONE
        testScroll.visibility = if (tab == 1) View.VISIBLE else View.GONE
    }

    private fun startGuidedWizard() {
        wizardQueue = GamepadAction.entries.toMutableList()
        wizardTotalSteps = wizardQueue.size
        wizardUsedAxisCodes.clear()
        wizardUsedKeyCodes.clear()
        waitingForNeutralAxis = -1
        waitingForNeutralTrigger = -1
        cooldownUntilMs = System.currentTimeMillis() + 300L
        advanceWizard()
    }

    private fun beginSingleBind(action: GamepadAction) {
        wizardQueue.clear()
        wizardTotalSteps = 0
        wizardUsedAxisCodes.clear()
        wizardUsedKeyCodes.clear()
        waitingForNeutralAxis = -1
        waitingForNeutralTrigger = -1
        listeningAction = action
        cooldownUntilMs = System.currentTimeMillis() + 250L
        refreshPromptBanner()
        refreshAllBindingViews()
    }

    private fun skipCurrentWizardStep() {
        if (wizardQueue.isNotEmpty()) {
            advanceWizard()
        } else {
            cancelListening()
        }
    }

    private fun cancelListening() {
        listeningAction = null
        wizardQueue.clear()
        wizardTotalSteps = 0
        wizardUsedAxisCodes.clear()
        wizardUsedKeyCodes.clear()
        waitingForNeutralAxis = -1
        waitingForNeutralTrigger = -1
        refreshPromptBanner()
        refreshAllBindingViews()
    }

    private fun advanceWizard() {
        if (wizardQueue.isEmpty()) {
            listeningAction = null
            wizardTotalSteps = 0
            refreshPromptBanner()
            refreshAllBindingViews()
            Toast.makeText(this, "全部绑定完成，可切到「实时测试」验证", Toast.LENGTH_SHORT).show()
            return
        }
        listeningAction = wizardQueue.removeAt(0)
        refreshPromptBanner()
        refreshAllBindingViews()
        // Auto-scroll the listening card into view smoothly
        listeningAction?.let { act ->
            bindingCardViews[act]?.let { card ->
                bindScroll.post {
                    bindScroll.smoothScrollTo(0, (card.top - dp(16)).coerceAtLeast(0))
                }
            }
        }
    }

    private fun refreshPromptBanner() {
        val target = listeningAction
        if (target == null) {
            promptCard.setCardBackgroundColor(Color.parseColor("#162336"))
            promptCard.strokeColor = Md2Ui.CARD_STROKE
            tvPromptTitle.text = "点击下方任意项重绑，或点「一键依次绑定」"
            tvPromptTitle.setTextColor(Md2Ui.TEXT_PRIMARY)
            tvPromptSub.text = "修改立即生效，支持 LT/RT 模拟扳机与摇杆自动纠偏"
        } else {
            val stepPrefix = if (wizardTotalSteps > 0) {
                val cur = wizardTotalSteps - wizardQueue.size
                "[$cur/$wizardTotalSteps] "
            } else ""
            promptCard.setCardBackgroundColor(Color.parseColor("#1C2F4A"))
            promptCard.strokeColor = Md2Ui.PRIMARY
            tvPromptTitle.text = "$stepPrefix${target.promptHint}"
            tvPromptTitle.setTextColor(Md2Ui.WARNING)
            tvPromptSub.text = if (target.isAxis) {
                "推到底并松手，自动识别方向并跳过已用轴"
            } else if (target.isTrigger) {
                "按到底后松手（兼容模拟扳机轴与数字按键）"
            } else {
                "等待按键输入..."
            }
        }
    }

    private fun refreshStatusText() {
        val st = when {
            isGrabbed -> "已独占接管：$grabbedDeviceName"
            privilegeManager.status.value.name.startsWith("CONNECTED") -> "特权已连接，等待蓝牙手柄..."
            else -> "需要 Root 权限以读取原生 evdev（${privilegeManager.status.value}）"
        }
        tvStatusSubtitle.text = st
        tvStatusSubtitle.setTextColor(if (isGrabbed) Md2Ui.SUCCESS else Md2Ui.TEXT_SECONDARY)
    }

    private fun refreshAllBindingViews() {
        for (action in GamepadAction.entries) {
            val b = mapping.getBinding(action)
            bindingValueViews[action]?.text = b.formatLabel()
            val card = bindingCardViews[action] ?: continue
            val isListening = listeningAction == action
            card.strokeColor = if (isListening) Md2Ui.WARNING else Md2Ui.CARD_STROKE
            card.strokeWidth = dp(if (isListening) 2 else 1)
        }
    }

    private fun handleRawKey(linuxCode: Int, value: Int) {
        val isDown = value == 1
        appendRawLog("KEY  code=$linuxCode (${EvdevBinding.linuxKeyName(linuxCode)}) val=$value")

        val target = listeningAction
        if (activeTab == 0 && target != null) {
            if (!isDown) return
            val now = System.currentTimeMillis()
            if (now < cooldownUntilMs) return
            if (target.isAxis) return // Stick/hat axes require ABS_AXIS
            if (wizardTotalSteps > 0 && linuxCode in wizardUsedKeyCodes) return

            mapping.setBinding(target, EvdevBinding(EvdevSourceType.KEY, linuxCode))
            if (wizardTotalSteps > 0) wizardUsedKeyCodes.add(linuxCode)
            onStepCaptured(target, "${target.label} → KEY $linuxCode", isAxisOrTrigger = false)
            return
        }

        if (activeTab == 1) {
            when (linuxCode) {
                544 -> highlightTile("↑", isDown)
                545 -> highlightTile("↓", isDown)
                546 -> highlightTile("←", isDown)
                547 -> highlightTile("→", isDown)
            }
            val action = mapping.findActionForKey(linuxCode) ?: return
            when (action) {
                GamepadAction.BTN_A -> highlightTile("A", isDown)
                GamepadAction.BTN_B -> highlightTile("B", isDown)
                GamepadAction.BTN_X -> highlightTile("X", isDown)
                GamepadAction.BTN_Y -> highlightTile("Y", isDown)
                GamepadAction.BTN_LB -> highlightTile("LB", isDown)
                GamepadAction.BTN_RB -> highlightTile("RB", isDown)
                GamepadAction.BTN_LT -> {
                    highlightTile("LT", isDown)
                    stickRadarView.lt = if (isDown) 1f else 0f
                    stickRadarView.invalidate()
                }
                GamepadAction.BTN_RT -> {
                    highlightTile("RT", isDown)
                    stickRadarView.rt = if (isDown) 1f else 0f
                    stickRadarView.invalidate()
                }
                GamepadAction.BTN_LS -> highlightTile("LS", isDown)
                GamepadAction.BTN_RS -> highlightTile("RS", isDown)
                GamepadAction.BTN_SELECT -> highlightTile("Select", isDown)
                GamepadAction.BTN_START -> highlightTile("Start", isDown)
                GamepadAction.BTN_HOME -> highlightTile("Home", isDown)
                else -> {}
            }
        }
    }

    private fun handleRawAxis(linuxCode: Int, normCentered: Float, normTrigger: Float, rawValue: Int) {
        // Release-to-neutral tracking for wizard
        if (waitingForNeutralAxis == linuxCode && abs(normCentered) < 0.25f) {
            waitingForNeutralAxis = -1
        }
        if (waitingForNeutralTrigger == linuxCode && normTrigger < 0.20f) {
            waitingForNeutralTrigger = -1
        }

        val significant = abs(normCentered) > 0.35f || normTrigger > 0.35f || linuxCode == 16 || linuxCode == 17
        if (significant) {
            appendRawLog(
                String.format(
                    "ABS  code=%d (%s) raw=%d norm=%.2f trig=%.2f",
                    linuxCode, EvdevBinding.linuxAbsName(linuxCode), rawValue, normCentered, normTrigger
                )
            )
        }

        val target = listeningAction
        if (activeTab == 0 && target != null) {
            val now = System.currentTimeMillis()
            if (now < cooldownUntilMs) return
            // During sequential wizard, wait for previous stick/trigger to return near neutral AND ignore duplicate axes
            if (wizardTotalSteps > 0) {
                if (waitingForNeutralAxis >= 0 || waitingForNeutralTrigger >= 0) return
                if (linuxCode in wizardUsedAxisCodes) return
            }

            if (target.isTrigger && normTrigger > 0.72f && linuxCode != 16 && linuxCode != 17) {
                mapping.setBinding(target, EvdevBinding(EvdevSourceType.ABS_AXIS, linuxCode))
                if (wizardTotalSteps > 0) {
                    wizardUsedAxisCodes.add(linuxCode)
                    waitingForNeutralTrigger = linuxCode
                }
                onStepCaptured(target, "${target.label} → ABS $linuxCode", isAxisOrTrigger = true)
                return
            }

            if (target.isAxis) {
                val isHatAction = target == GamepadAction.AXIS_HAT_X || target == GamepadAction.AXIS_HAT_Y
                val threshold = if (isHatAction) 0.50f else 0.78f
                val effectiveVal = if (isHatAction && rawValue != 0) {
                    if (rawValue > 0) 1f else -1f
                } else {
                    normCentered
                }
                if (abs(effectiveVal) > threshold) {
                    val observedSign = if (effectiveVal > 0f) 1 else -1
                    val autoInvert = target.expectedSign != 0 && observedSign != target.expectedSign
                    mapping.setBinding(target, EvdevBinding(EvdevSourceType.ABS_AXIS, linuxCode, autoInvert))
                    if (wizardTotalSteps > 0) {
                        wizardUsedAxisCodes.add(linuxCode)
                        waitingForNeutralAxis = linuxCode
                    }
                    val invLabel = if (autoInvert) " [自动反向]" else ""
                    onStepCaptured(target, "${target.label} → ABS $linuxCode$invLabel", isAxisOrTrigger = true)
                }
            }
            return
        }

        if (activeTab == 1) {
            val matches = mapping.findActionsForAxis(linuxCode)
            for ((action, binding) in matches) {
                val signed = if (binding.inverted) -normCentered else normCentered
                when (action) {
                    GamepadAction.AXIS_LX -> stickRadarView.lx = signed
                    GamepadAction.AXIS_LY -> stickRadarView.ly = signed
                    GamepadAction.AXIS_RX -> stickRadarView.rx = signed
                    GamepadAction.AXIS_RY -> stickRadarView.ry = signed
                    GamepadAction.BTN_LT -> {
                        stickRadarView.lt = normTrigger
                        highlightTile("LT", normTrigger > 0.45f)
                    }
                    GamepadAction.BTN_RT -> {
                        stickRadarView.rt = normTrigger
                        highlightTile("RT", normTrigger > 0.45f)
                    }
                    GamepadAction.AXIS_HAT_X -> {
                        val dir = if (rawValue < 0) -1 else if (rawValue > 0) 1 else 0
                        val d = if (binding.inverted) -dir else dir
                        highlightTile("←", d < 0)
                        highlightTile("→", d > 0)
                    }
                    GamepadAction.AXIS_HAT_Y -> {
                        val dir = if (rawValue < 0) -1 else if (rawValue > 0) 1 else 0
                        val d = if (binding.inverted) -dir else dir
                        highlightTile("↑", d < 0)
                        highlightTile("↓", d > 0)
                    }
                    else -> {}
                }
            }
            stickRadarView.invalidate()
        }
    }

    private fun onStepCaptured(action: GamepadAction, summary: String, isAxisOrTrigger: Boolean) {
        refreshAllBindingViews()
        if (wizardTotalSteps > 0) {
            val delayMs = if (isAxisOrTrigger) 750L else 420L
            cooldownUntilMs = System.currentTimeMillis() + delayMs
            promptCard.setCardBackgroundColor(Color.parseColor("#143326"))
            promptCard.strokeColor = Md2Ui.SUCCESS
            tvPromptTitle.text = "已绑定：$summary"
            tvPromptTitle.setTextColor(Md2Ui.SUCCESS)
            tvPromptSub.text = if (isAxisOrTrigger) "请松手归中，即将进入下一项..." else "即将进入下一项..."
            uiHandler.removeCallbacksAndMessages(null)
            uiHandler.postDelayed({ advanceWizard() }, delayMs)
        } else {
            listeningAction = null
            refreshPromptBanner()
            refreshAllBindingViews()
            Toast.makeText(this, "已绑定：$summary", Toast.LENGTH_SHORT).show()
        }
    }

    private fun highlightTile(name: String, active: Boolean) {
        val tv = testTileViews[name] ?: return
        tv.setBackgroundColor(if (active) Md2Ui.PRIMARY else Color.parseColor("#1E293B"))
        tv.setTextColor(if (active) Md2Ui.ON_PRIMARY else Md2Ui.TEXT_SECONDARY)
    }

    private fun appendRawLog(line: String) {
        if (rawLogLines.isNotEmpty() && rawLogLines.first() == line) return
        rawLogLines.addFirst(line)
        while (rawLogLines.size > 10) rawLogLines.removeLast()
        if (::tvRawLog.isInitialized) {
            tvRawLog.text = rawLogLines.joinToString("\n")
        }
    }

    /** Custom live dual-stick & LT/RT trigger visualizer. */
    private class StickRadarView(context: Context) : View(context) {
        var lx = 0f
        var ly = 0f
        var rx = 0f
        var ry = 0f
        var lt = 0f
        var rt = 0f

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#101724") }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor("#334155")
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            strokeWidth = 2f
            color = Color.parseColor("#1E293B")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Md2Ui.PRIMARY }
        private val barBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#1E293B") }
        private val barFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Md2Ui.SUCCESS }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CBD5E1")
            textSize = 28f
            textAlign = Paint.Align.CENTER
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            canvas.drawRoundRect(RectF(0f, 0f, w, h), 20f, 20f, bgPaint)

            val r = minOf(w * 0.16f, h * 0.30f)
            val cy = h * 0.42f
            drawStick(canvas, w * 0.28f, cy, r, lx, ly, "左摇杆 (L)")
            drawStick(canvas, w * 0.72f, cy, r, rx, ry, "右摇杆 (R)")

            // LT & RT trigger progress bars side-by-side at bottom
            val barTop = h - 54f
            val barBottom = h - 22f
            drawTriggerBar(canvas, 32f, w * 0.48f, barTop, barBottom, lt, "LT")
            drawTriggerBar(canvas, w * 0.52f, w - 32f, barTop, barBottom, rt, "RT")
        }

        private fun drawStick(canvas: Canvas, cx: Float, cy: Float, r: Float, x: Float, y: Float, label: String) {
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawLine(cx - r, cy, cx + r, cy, crossPaint)
            canvas.drawLine(cx, cy - r, cx, cy + r, crossPaint)
            canvas.drawCircle(
                cx + x.coerceIn(-1f, 1f) * r,
                cy + y.coerceIn(-1f, 1f) * r,
                14f,
                dotPaint
            )
            canvas.drawText(label, cx, cy + r + 32f, textPaint)
        }

        private fun drawTriggerBar(
            canvas: Canvas,
            left: Float,
            right: Float,
            top: Float,
            bottom: Float,
            value: Float,
            label: String
        ) {
            canvas.drawRoundRect(RectF(left, top, right, bottom), 10f, 10f, barBgPaint)
            val clamped = value.coerceIn(0f, 1f)
            if (clamped > 0.01f) {
                canvas.drawRoundRect(RectF(left, top, left + (right - left) * clamped, bottom), 10f, 10f, barFillPaint)
            }
            canvas.drawText(String.format("%s %.0f%%", label, clamped * 100f), (left + right) / 2f, bottom - 6f, textPaint)
        }
    }
}
