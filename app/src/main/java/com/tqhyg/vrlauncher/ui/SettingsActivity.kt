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
import com.tqhyg.vrlauncher.vr.CardboardNative

/**
 * 2D Settings Activity reachable via long-pressing the launcher icon shortcut or from Onboarding.
 * Mirrors all configurable settings available in the in-VR Settings panel.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private var cardboardForQr: CardboardNative? = null

    private lateinit var tvResolution: TextView
    private lateinit var tvDpi: TextView
    private lateinit var tvMaxApps: TextView
    private lateinit var tvScrollMode: TextView
    private lateinit var tvPrivBackend: TextView
    private lateinit var tvDistance: TextView
    private lateinit var tvScale: TextView
    private lateinit var tvCurvature: TextView
    private lateinit var tvSensitivity: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VrPreferences(this)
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

        // Resolution cycle
        tvResolution = makeLabel("")
        root.addView(tvResolution)
        root.addView(makeButton("切换虚拟屏分辨率预设") {
            val presets = VrPreferences.RESOLUTION_PRESETS
            val idx = presets.indexOfFirst { it.first == prefs.virtualDisplayWidth && it.second == prefs.virtualDisplayHeight }
            val next = presets[(idx + 1) % presets.size]
            prefs.virtualDisplayWidth = next.first
            prefs.virtualDisplayHeight = next.second
            refreshLabels()
        })

        // DPI cycle
        tvDpi = makeLabel("")
        root.addView(tvDpi)
        root.addView(makeButton("切换虚拟屏 DPI 预设") {
            val presets = VrPreferences.DPI_PRESETS
            val idx = presets.indexOf(prefs.virtualDisplayDpi)
            prefs.virtualDisplayDpi = presets[(idx + 1) % presets.size]
            refreshLabels()
        })

        // Max active apps SeekBar (1..8)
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

        root.addView(makeSection("Xbox 手柄与输入设置"))

        // Xbox A/B swap switch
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
            max = 22 // 0.3 .. 2.5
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
            max = 33 // 1.2 .. 4.5
            progress = ((prefs.panelDistance - 1.2f) * 10f).toInt().coerceIn(0, 33)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.panelDistance = 1.2f + p / 10f
                refreshLabels()
            })
        })

        tvScale = makeLabel("")
        root.addView(tvScale)
        root.addView(SeekBar(this).apply {
            max = 12 // 0.6 .. 1.8
            progress = ((prefs.panelScale - 0.6f) * 10f).toInt().coerceIn(0, 12)
            setOnSeekBarChangeListener(simpleSeekListener { p ->
                prefs.panelScale = 0.6f + p / 10f
                refreshLabels()
            })
        })

        tvCurvature = makeLabel("")
        root.addView(tvCurvature)
        root.addView(SeekBar(this).apply {
            max = 16 // 0.00 .. 0.80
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
            setBackgroundColor(Color.parseColor("#1E88E5"))
            setTextColor(Color.WHITE)
        })

        setContentView(scroll)
        refreshLabels()
    }

    private fun refreshLabels() {
        tvResolution.text = "虚拟屏分辨率：${prefs.virtualDisplayWidth} x ${prefs.virtualDisplayHeight}"
        tvDpi.text = "虚拟屏 DPI：${prefs.virtualDisplayDpi} dpi"
        tvMaxApps.text = "同时运行应用数量上限：${prefs.maxActiveApps} 个（超出后自动收纳至应用切换器）"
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
