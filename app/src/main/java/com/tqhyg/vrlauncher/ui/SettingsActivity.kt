package com.tqhyg.vrlauncher.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.vr.CardboardNative

/**
 * 2D Settings Activity reachable via long-pressing the launcher icon shortcut or from Onboarding.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var vrTheme: VrTheme
    private var cardboardForQr: CardboardNative? = null

    private lateinit var tvResolution: TextView
    private lateinit var tvDpi: TextView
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
        title = "VRLauncher 设置"
        buildUi()
    }

    override fun onDestroy() {
        cardboardForQr?.destroy()
        cardboardForQr = null
        super.onDestroy()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0E1A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(44, 48, 44, 64)
        }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(makeSection("虚拟屏渲染参数"))

        root.addView(Switch(this).apply {
            text = "默认竖屏启动应用（推荐，关闭则默认横屏）"
            setTextColor(Color.WHITE)
            isChecked = prefs.virtualDisplayPortrait
            setPadding(0, 10, 0, 16)
            setOnCheckedChangeListener { _, checked ->
                prefs.virtualDisplayPortrait = checked
                refreshLabels()
            }
        })

        tvResolution = makeLabel("")
        root.addView(tvResolution)
        root.addView(makeButton("切换虚拟屏分辨率档位") {
            val tiers = VrPreferences.RESOLUTION_TIERS
            val idx = tiers.indexOfFirst { it.id == prefs.resolutionTierId }.let { if (it < 0) 1 else it }
            prefs.resolutionTierId = tiers[(idx + 1) % tiers.size].id
            refreshLabels()
        })

        tvDpi = makeLabel("")
        root.addView(tvDpi)
        root.addView(makeButton("切换虚拟屏 DPI 预设") {
            val presets = VrPreferences.DPI_PRESETS
            val idx = presets.indexOf(prefs.virtualDisplayDpi)
            prefs.virtualDisplayDpi = presets[(idx + 1) % presets.size]
            refreshLabels()
        })

        tvMaxApps = makeLabel("")
        root.addView(tvMaxApps)
        root.addView(SeekBar(this).apply {
            max = 7 // 1..8
            progress = (prefs.maxActiveApps - 1).coerceIn(0, 7)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.maxActiveApps = p + 1
                refreshLabels()
            })
        })

        root.addView(makeSection("视觉色调与主题强调色"))

        tvAccent = makeLabel("")
        root.addView(tvAccent)
        root.addView(makeButton("切换主题强调色（系统动态取色 / 自定义预设）") {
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

        root.addView(makeSection("Xbox 手柄与输入设置"))

        root.addView(makeButton("手柄按键绑定与实时测试（校准错位按键）") {
            startActivity(Intent(this, GamepadConfigActivity::class.java))
        }.apply {
            setBackgroundColor(Color.parseColor("#1976D2"))
            setTextColor(Color.WHITE)
        })

        root.addView(Switch(this).apply {
            text = "A 返回 / B 确认（关闭则为标准 Xbox：A 确认 / B 返回）"
            setTextColor(Color.WHITE)
            isChecked = prefs.xboxABackBConfirm
            setPadding(0, 12, 0, 20)
            setOnCheckedChangeListener { _, checked ->
                prefs.xboxABackBConfirm = checked
            }
        })

        tvScrollMode = makeLabel("")
        root.addView(tvScrollMode)
        root.addView(makeButton("切换右摇杆滚动模式") {
            prefs.scrollMode = if (prefs.scrollMode == ScrollMode.TOUCH_SWIPE) {
                ScrollMode.MOUSE_WHEEL
            } else {
                ScrollMode.TOUCH_SWIPE
            }
            refreshLabels()
        })

        tvSensitivity = makeLabel("")
        root.addView(tvSensitivity)
        root.addView(SeekBar(this).apply {
            max = 22
            progress = ((prefs.cursorSensitivity - 0.3f) * 10f).toInt().coerceIn(0, 22)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.cursorSensitivity = 0.3f + p / 10f
                refreshLabels()
            })
        })

        root.addView(makeSection("VR 空间与面板几何"))

        tvDistance = makeLabel("")
        root.addView(tvDistance)
        root.addView(SeekBar(this).apply {
            max = 33
            progress = ((prefs.panelDistance - 1.2f) * 10f).toInt().coerceIn(0, 33)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.panelDistance = 1.2f + p / 10f
                refreshLabels()
            })
        })

        tvScale = makeLabel("")
        root.addView(tvScale)
        root.addView(SeekBar(this).apply {
            max = 12
            progress = ((prefs.panelScale - 0.6f) * 10f).toInt().coerceIn(0, 12)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.panelScale = 0.6f + p / 10f
                refreshLabels()
            })
        })

        tvCurvature = makeLabel("")
        root.addView(tvCurvature)
        root.addView(SeekBar(this).apply {
            max = 16
            progress = (prefs.panelCurvature * 20f).toInt().coerceIn(0, 16)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.panelCurvature = p / 20f
                refreshLabels()
            })
        })

        root.addView(makeSection("提权后端与 Cardboard 眼镜配置"))

        tvPrivBackend = makeLabel("")
        root.addView(tvPrivBackend)
        root.addView(makeButton("切换提权后端偏好") {
            val list = PrivilegeBackend.entries
            val next = list[(list.indexOf(prefs.privilegeBackend) + 1) % list.size]
            prefs.privilegeBackend = next
            refreshLabels()
        })

        root.addView(makeButton("扫描 Google Cardboard 眼镜参数二维码") {
            if (cardboardForQr == null) {
                cardboardForQr = CardboardNative(this)
            }
            CardboardNative.launchQrCodeScanner()
        })

        root.addView(makeButton("重新打开首次提权引导页") {
            startActivity(Intent(this, OnboardingActivity::class.java))
        })

        root.addView(makeButton("进入 VR 空间") {
            prefs.onboardingCompleted = true
            startActivity(Intent(this, VrSpaceActivity::class.java))
            Toast.makeText(this, "正在启动 VR 空间...", Toast.LENGTH_SHORT).show()
            finish()
        }.apply {
            setBackgroundColor(vrTheme.accentColor)
            setTextColor(Color.WHITE)
        })

        setContentView(scroll)
        refreshLabels()
    }

    private fun refreshLabels() {
        val orientStr = if (prefs.virtualDisplayPortrait) "竖屏" else "横屏"
        tvResolution.text = "当前虚拟屏分辨率：${prefs.virtualDisplayWidth} x ${prefs.virtualDisplayHeight} ($orientStr)"
        tvDpi.text = "虚拟屏 DPI：${prefs.virtualDisplayDpi} dpi"
        tvMaxApps.text = "同时渲染应用数量上限：${prefs.maxActiveApps} 个（超出后置灰保留在 Tile 中，切回自动恢复）"
        tvAccent.text = "当前强调色：${vrTheme.accentLabel}"
        tvScrollMode.text = "右摇杆滚动模式：${prefs.scrollMode.label}"
        tvSensitivity.text = String.format("左摇杆虚拟鼠标灵敏度：%.1fx", prefs.cursorSensitivity)
        tvDistance.text = String.format("VR 面板视距：%.1f m", prefs.panelDistance)
        tvScale.text = String.format("VR 面板缩放：%.0f%%", prefs.panelScale * 100f)
        tvCurvature.text = String.format("面板曲面弧度：%.2f", prefs.panelCurvature)
        tvPrivBackend.text = "提权后端偏好：${prefs.privilegeBackend.label}"
    }

    private fun makeSection(title: String) = TextView(this).apply {
        text = title
        textSize = 18f
        setTextColor(Color.parseColor("#64B5F6"))
        setPadding(0, 32, 0, 12)
    }

    private fun makeLabel(text: String) = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(Color.WHITE)
        setPadding(0, 10, 0, 8)
    }

    private fun makeButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = 16 }
    }

    private fun simpleSeekListener(onChange: (Int) -> Unit) = object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
            if (fromUser) onChange(progress)
        }
        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
    }
}
