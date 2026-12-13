package com.tqhyg.vrlauncher.ui

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.ui.Md2Ui.dp
import com.tqhyg.vrlauncher.ui.Md2Ui.makeBodyText
import com.tqhyg.vrlauncher.ui.Md2Ui.makeCard
import com.tqhyg.vrlauncher.ui.Md2Ui.makeFilledButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeOptionRow
import com.tqhyg.vrlauncher.ui.Md2Ui.makeOutlinedButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeScrollContainer
import com.tqhyg.vrlauncher.ui.Md2Ui.makeSectionTitle
import com.tqhyg.vrlauncher.ui.Md2Ui.makeSlider
import com.tqhyg.vrlauncher.ui.Md2Ui.makeSwitch
import com.tqhyg.vrlauncher.vr.CardboardNative

/**
 * 2D Settings Activity (Material Design 2, inset-safe).
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var vrTheme: VrTheme
    private var cardboardForQr: CardboardNative? = null

    private var supportedRates: List<Int> = listOf(60)
    private lateinit var tvAppRefreshRate: TextView
    private lateinit var tvResolution: TextView
    private lateinit var tvDpi: TextView
    private lateinit var tvVdRefreshRate: TextView
    private lateinit var tvImePolicy: TextView
    private lateinit var tvMaxApps: TextView
    private lateinit var tvAccent: TextView
    private lateinit var tvScrollMode: TextView
    private lateinit var tvPrivBackend: TextView
    private lateinit var tvDistance: TextView
    private lateinit var tvScale: TextView
    private lateinit var tvCurvature: TextView
    private lateinit var tvSensitivity: TextView
    private lateinit var tvFollowMode: TextView
    private lateinit var tvIpd: TextView
    private lateinit var tvVertOffset: TextView
    private lateinit var tvK1: TextView
    private lateinit var tvK2: TextView
    private lateinit var tvScreenToLens: TextView
    private lateinit var tvViewportScale: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VrPreferences(this)
        vrTheme = VrTheme(this, prefs)
        supportedRates = DisplayRefreshHelper.getSupportedRefreshRates(this)
        buildUi()
    }

    override fun onDestroy() {
        cardboardForQr?.destroy()
        cardboardForQr = null
        super.onDestroy()
    }

    private fun buildUi() {
        val (root, _, bodyHost) = Md2Ui.createScaffold(this, "VRLauncher 设置", showBack = !isTaskRoot)
        val (scroll, content) = makeScrollContainer()
        bodyHost.addView(scroll)

        // 0. Refresh Rate & FPS Telemetry
        content.addView(makeSectionTitle("高刷与帧率监控"))
        val (fpsCard, fpsBox) = makeCard()
        tvAppRefreshRate = TextView(this)
        fpsBox.addView(makeOptionRow("本应用刷新率锁定", tvAppRefreshRate, "切换") {
            val choices = listOf(0) + supportedRates.distinct().sorted()
            val idx = choices.indexOf(prefs.appRefreshRateHz).let { if (it < 0) 0 else it }
            prefs.appRefreshRateHz = choices[(idx + 1) % choices.size]
            refreshLabels()
        })
        fpsBox.addView(makeSwitch("在 VR 顶栏显示实时帧率（本应用 + 聚焦应用）", prefs.showFpsInTopBar) { checked ->
            prefs.showFpsInTopBar = checked
        }.apply { setPadding(0, dp(6), 0, dp(4)) })
        fpsBox.addView(makeBodyText("系统检测可用刷新率：${supportedRates.joinToString(" / ") { "${it}Hz" }}", secondary = true))
        content.addView(fpsCard)

        // 1. Virtual Display
        content.addView(makeSectionTitle("虚拟屏默认配置"))
        val (vdCard, vdBox) = makeCard()
        tvResolution = TextView(this)
        vdBox.addView(makeOptionRow("分辨率档位", tvResolution, "切换") {
            val tiers = VrPreferences.RESOLUTION_TIERS
            val idx = tiers.indexOfFirst { it.id == prefs.resolutionTierId }.let { if (it < 0) 1 else it }
            prefs.resolutionTierId = tiers[(idx + 1) % tiers.size].id
            refreshLabels()
        })
        tvDpi = TextView(this)
        vdBox.addView(makeOptionRow("虚拟屏 DPI", tvDpi, "切换") {
            val presets = VrPreferences.DPI_PRESETS
            val idx = presets.indexOf(prefs.virtualDisplayDpi).let { if (it < 0) 2 else it }
            prefs.virtualDisplayDpi = presets[(idx + 1) % presets.size]
            refreshLabels()
        })
        tvVdRefreshRate = TextView(this)
        vdBox.addView(makeOptionRow("虚拟屏默认帧率", tvVdRefreshRate, "切换") {
            val choices = VrPreferences.buildVirtualDisplayFpsOptions(supportedRates)
            val idx = choices.indexOf(prefs.virtualDisplayRefreshRateHz).let { if (it < 0) 0 else it }
            prefs.virtualDisplayRefreshRateHz = choices[(idx + 1) % choices.size]
            refreshLabels()
        })
        tvImePolicy = TextView(this)
        vdBox.addView(makeOptionRow("系统输入法策略", tvImePolicy, "切换") {
            prefs.imeDisplayPolicy = if (prefs.imeDisplayPolicy == 0) 2 else 0
            refreshLabels()
        })
        tvMaxApps = makeBodyText("", secondary = true).apply { setPadding(0, dp(8), 0, 0) }
        vdBox.addView(tvMaxApps)
        vdBox.addView(makeSlider(1f, 8f, 1f, prefs.maxActiveApps.toFloat()) { v ->
            prefs.maxActiveApps = v.toInt()
            refreshLabels()
        })
        vdBox.addView(makeBodyText("横竖屏自动读取应用默认；在 VR 桌面按 X 翻转进入设置，按 Y 配置单应用或轮盘常用", secondary = true))
        content.addView(vdCard)

        // 2. Gamepad
        content.addView(makeSectionTitle("Xbox 手柄"))
        val (padCard, padBox) = makeCard()
        padBox.addView(makeFilledButton("手柄按键校准与实时测试") {
            startActivity(Intent(this, GamepadConfigActivity::class.java))
        })
        padBox.addView(makeSwitch("A 返回 / B 确认", prefs.xboxABackBConfirm) { checked ->
            prefs.xboxABackBConfirm = checked
        }.apply { setPadding(0, dp(8), 0, dp(4)) })
        tvScrollMode = TextView(this)
        padBox.addView(makeOptionRow("右摇杆滚动模式", tvScrollMode, "切换") {
            prefs.scrollMode = if (prefs.scrollMode == ScrollMode.TOUCH_SWIPE) {
                ScrollMode.MOUSE_WHEEL
            } else {
                ScrollMode.TOUCH_SWIPE
            }
            refreshLabels()
        })
        tvSensitivity = makeBodyText("", secondary = true).apply { setPadding(0, dp(8), 0, 0) }
        padBox.addView(tvSensitivity)
        padBox.addView(makeSlider(0.3f, 2.5f, 0.1f, prefs.cursorSensitivity) { v ->
            prefs.cursorSensitivity = v
            refreshLabels()
        })
        content.addView(padCard)

        // 3. Appearance & VR Geometry
        content.addView(makeSectionTitle("外观与空间"))
        val (vrCard, vrBox) = makeCard()
        tvAccent = TextView(this)
        vrBox.addView(makeOptionRow("强调色", tvAccent, "切换") {
            if (prefs.useDynamicColor) {
                prefs.useDynamicColor = false
                prefs.customAccentIndex = 0
            } else if (prefs.customAccentIndex >= VrPreferences.CUSTOM_ACCENTS.lastIndex) {
                prefs.useDynamicColor = true
            } else {
                prefs.customAccentIndex = prefs.customAccentIndex + 1
            }
            refreshLabels()
        })
        tvDistance = makeBodyText("", secondary = true).apply { setPadding(0, dp(8), 0, 0) }
        vrBox.addView(tvDistance)
        vrBox.addView(makeSlider(1.2f, 4.5f, 0.1f, prefs.panelDistance) { v ->
            prefs.panelDistance = v
            refreshLabels()
        })
        tvScale = makeBodyText("", secondary = true)
        vrBox.addView(tvScale)
        vrBox.addView(makeSlider(0.6f, 1.8f, 0.1f, prefs.panelScale) { v ->
            prefs.panelScale = v
            refreshLabels()
        })
        tvCurvature = makeBodyText("", secondary = true)
        vrBox.addView(tvCurvature)
        vrBox.addView(makeSlider(0.0f, 0.8f, 0.05f, prefs.panelCurvature) { v ->
            prefs.panelCurvature = v
            refreshLabels()
        })
        content.addView(vrCard)

        // 4. Optics & VR Headset Calibration
        content.addView(makeSectionTitle("光学与 VR 盒子校准"))
        val (optCard, optBox) = makeCard()
        optBox.addView(makeSwitch("启用自定义光学参数（适配无二维码 VR 盒）", prefs.useCustomOptics) { checked ->
            prefs.useCustomOptics = checked
            refreshLabels()
        }.apply { setPadding(0, dp(4), 0, dp(6)) })

        tvIpd = makeBodyText("", secondary = true)
        optBox.addView(tvIpd)
        optBox.addView(makeSlider(55f, 75f, 0.5f, prefs.opticsIpdMm) { v ->
            prefs.useCustomOptics = true
            prefs.opticsIpdMm = v
            refreshLabels()
        })

        tvVertOffset = makeBodyText("", secondary = true)
        optBox.addView(tvVertOffset)
        optBox.addView(makeSlider(-10f, 10f, 0.5f, prefs.opticsVerticalOffsetMm) { v ->
            prefs.opticsVerticalOffsetMm = v
            refreshLabels()
        })

        tvK1 = makeBodyText("", secondary = true)
        optBox.addView(tvK1)
        optBox.addView(makeSlider(0f, 80f, 2f, kotlin.math.round(prefs.opticsDistortionK1 * 100f / 2f) * 2f) { v ->
            prefs.useCustomOptics = true
            prefs.opticsDistortionK1 = v / 100f
            refreshLabels()
        })

        tvK2 = makeBodyText("", secondary = true)
        optBox.addView(tvK2)
        optBox.addView(makeSlider(0f, 80f, 2f, kotlin.math.round(prefs.opticsDistortionK2 * 100f / 2f) * 2f) { v ->
            prefs.useCustomOptics = true
            prefs.opticsDistortionK2 = v / 100f
            refreshLabels()
        })

        tvScreenToLens = makeBodyText("", secondary = true)
        optBox.addView(tvScreenToLens)
        optBox.addView(makeSlider(30f, 65f, 1f, kotlin.math.round(prefs.opticsScreenToLensMm)) { v ->
            prefs.useCustomOptics = true
            prefs.opticsScreenToLensMm = v
            refreshLabels()
        })

        tvViewportScale = makeBodyText("", secondary = true)
        optBox.addView(tvViewportScale)
        optBox.addView(makeSlider(75f, 100f, 1f, kotlin.math.round(prefs.opticsViewportScale * 100f)) { v ->
            prefs.opticsViewportScale = v / 100f
            refreshLabels()
        })

        tvFollowMode = TextView(this)
        optBox.addView(makeOptionRow("屏幕跟随模式", tvFollowMode, "切换") {
            prefs.headFollowMode = prefs.headFollowMode.next()
            refreshLabels()
        })

        optBox.addView(makeFilledButton("保存当前参数为「我的盒子预设」") {
            prefs.saveCustomOpticsPreset()
            Toast.makeText(this, "已保存为「我的盒子预设」", Toast.LENGTH_SHORT).show()
        })
        optBox.addView(makeOutlinedButton("加载「我的盒子预设」") {
            if (prefs.loadCustomOpticsPreset()) {
                Toast.makeText(this, "已加载「我的盒子预设」，重新打开设置页生效滑条", Toast.LENGTH_SHORT).show()
                recreate()
            } else {
                Toast.makeText(this, "尚未保存过自定义预设", Toast.LENGTH_SHORT).show()
            }
        })
        optBox.addView(makeBodyText("提示：在 VR 内按 X 翻转到设置背面，可开启「畸变校准网格图」边看网格边实时微调", secondary = true))
        content.addView(optCard)

        // 5. System & Cardboard
        content.addView(makeSectionTitle("系统与 Cardboard"))
        val (sysCard, sysBox) = makeCard()
        tvPrivBackend = TextView(this)
        sysBox.addView(makeOptionRow("提权后端", tvPrivBackend, "切换") {
            val list = PrivilegeBackend.entries
            val next = list[(list.indexOf(prefs.privilegeBackend) + 1) % list.size]
            prefs.privilegeBackend = next
            refreshLabels()
        })
        sysBox.addView(makeOutlinedButton("扫描 Cardboard 二维码") {
            if (cardboardForQr == null) cardboardForQr = CardboardNative(this)
            CardboardNative.launchQrCodeScanner()
        })
        sysBox.addView(makeOutlinedButton("打开首次引导页") {
            startActivity(Intent(this, OnboardingActivity::class.java))
        })
        sysBox.addView(makeFilledButton("进入 VR 空间") {
            prefs.onboardingCompleted = true
            startActivity(Intent(this, VrSpaceActivity::class.java))
            Toast.makeText(this, "正在启动 VR 空间...", Toast.LENGTH_SHORT).show()
            finish()
        })
        content.addView(sysCard)

        setContentView(root)
        refreshLabels()
    }

    private fun refreshLabels() {
        val maxHz = supportedRates.maxOrNull() ?: 60
        tvAppRefreshRate.text = if (prefs.appRefreshRateHz <= 0) "自动最高 (${maxHz} Hz)" else "锁定 ${prefs.appRefreshRateHz} Hz"
        tvResolution.text = prefs.currentResolutionTier.label
        tvDpi.text = "${prefs.virtualDisplayDpi} dpi"
        tvVdRefreshRate.text = if (prefs.virtualDisplayRefreshRateHz <= 0) "跟随主屏 (${maxHz} Hz)" else "${prefs.virtualDisplayRefreshRateHz} Hz"
        tvImePolicy.text = if (prefs.imeDisplayPolicy == 0) "虚拟屏内显示" else "隐藏系统输入法 (推荐)"
        tvMaxApps.text = "同时渲染上限：${prefs.maxActiveApps} 个"
        tvAccent.text = vrTheme.accentLabel
        tvScrollMode.text = prefs.scrollMode.label
        tvSensitivity.text = String.format("左摇杆鼠标灵敏度：%.1fx", prefs.cursorSensitivity)
        tvDistance.text = String.format("面板视距：%.1f m", prefs.panelDistance)
        tvScale.text = String.format("面板缩放：%.0f%%", prefs.panelScale * 100f)
        tvCurvature.text = String.format("曲面弧度：%.2f", prefs.panelCurvature)
        tvPrivBackend.text = prefs.privilegeBackend.label
        tvFollowMode.text = prefs.headFollowMode.label
        tvIpd.text = String.format("瞳距 / 镜片中心距 (IPD)：%.1f mm", prefs.opticsIpdMm)
        tvVertOffset.text = String.format("垂直中心偏移：%+.1f mm", prefs.opticsVerticalOffsetMm)
        tvK1.text = String.format("桶形畸变系数 k1：%.2f", prefs.opticsDistortionK1)
        tvK2.text = String.format("桶形畸变系数 k2：%.2f", prefs.opticsDistortionK2)
        tvScreenToLens.text = String.format("屏镜距离：%.0f mm", prefs.opticsScreenToLensMm)
        tvViewportScale.text = String.format("视口整体缩放：%.0f%%", prefs.opticsViewportScale * 100f)
    }
}
