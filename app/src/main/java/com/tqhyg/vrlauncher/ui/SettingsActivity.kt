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

    private lateinit var tvResolution: TextView
    private lateinit var tvDpi: TextView
    private lateinit var tvImePolicy: TextView
    private lateinit var tvMaxApps: TextView
    private lateinit var tvAccent: TextView
    private lateinit var tvScrollMode: TextView
    private lateinit var tvPrivBackend: TextView
    private lateinit var tvDistance: TextView
    private lateinit var tvScale: TextView
    private lateinit var tvCurvature: TextView
    private lateinit var tvSensitivity: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VrPreferences(this)
        vrTheme = VrTheme(this, prefs)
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

        // 1. Virtual Display
        content.addView(makeSectionTitle("虚拟屏"))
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

        // 4. System & Cardboard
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
        tvResolution.text = prefs.currentResolutionTier.label
        tvDpi.text = "${prefs.virtualDisplayDpi} dpi"
        tvImePolicy.text = if (prefs.imeDisplayPolicy == 0) "虚拟屏内显示" else "隐藏系统输入法 (推荐)"
        tvMaxApps.text = "同时渲染上限：${prefs.maxActiveApps} 个"
        tvAccent.text = vrTheme.accentLabel
        tvScrollMode.text = prefs.scrollMode.label
        tvSensitivity.text = String.format("左摇杆鼠标灵敏度：%.1fx", prefs.cursorSensitivity)
        tvDistance.text = String.format("面板视距：%.1f m", prefs.panelDistance)
        tvScale.text = String.format("面板缩放：%.0f%%", prefs.panelScale * 100f)
        tvCurvature.text = String.format("曲面弧度：%.2f", prefs.panelCurvature)
        tvPrivBackend.text = prefs.privilegeBackend.label
    }
}
