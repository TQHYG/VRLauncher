package com.tqhyg.vrlauncher.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.notification.VrNotificationListener
import com.tqhyg.vrlauncher.privileged.PrivilegeManager
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class OnboardingActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var privilegeManager: PrivilegeManager

    private lateinit var tvPrivStatus: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var tvCameraStatus: TextView

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku 授权成功", Toast.LENGTH_SHORT).show()
                privilegeManager.connect()
            } else {
                Toast.makeText(this, "Shizuku 授权被拒绝", Toast.LENGTH_SHORT).show()
            }
            refreshStatuses()
        }

    private val cameraPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            refreshStatuses()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = VrPreferences(this)
        privilegeManager = PrivilegeManager(this)
        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        buildUi()

        lifecycleScope.launch {
            privilegeManager.status.collect {
                refreshStatuses()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        privilegeManager.disconnect(releaseDisplaysKeepApps = false)
        super.onDestroy()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0A0E1A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 64, 48, 64)
        }
        scroll.addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(makeTitle("VRLauncher 首次引导"))
        root.addView(
            makeBody(
                "本应用通过 Magisk / KernelSU (Root) 或 Shizuku / Sui 创建 VirtualDisplay 虚拟屏，并结合 Google Cardboard OSS SDK 渲染端侧 3D VR 桌面。"
            )
        )

        // Step 1: Privilege
        root.addView(makeSectionHeader("1. 提权服务 (必需)"))
        tvPrivStatus = makeBody("正在检测...")
        root.addView(tvPrivStatus)
        root.addView(makeButton("检测并连接 Root (Magisk / KernelSU) 或 Shizuku") {
            privilegeManager.connect()
            refreshStatuses()
        })
        root.addView(makeButton("请求 Shizuku / Sui 授权") {
            if (!privilegeManager.isShizukuAvailable()) {
                Toast.makeText(this, "未检测到运行中的 Shizuku / Sui 服务", Toast.LENGTH_LONG).show()
            } else {
                privilegeManager.requestShizukuPermission()
            }
        })

        // Step 2: Notification Listener
        root.addView(makeSectionHeader("2. 通知读取权限 (控制中心显示通知)"))
        tvNotifStatus = makeBody("检测中...")
        root.addView(tvNotifStatus)
        root.addView(makeButton("前往授予通知读取权限") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })

        // Step 3: Camera (optional for Cardboard QR)
        root.addView(makeSectionHeader("3. 相机权限 (可选，用于扫描 Cardboard 二维码)"))
        tvCameraStatus = makeBody("检测中...")
        root.addView(tvCameraStatus)
        root.addView(makeButton("授予相机权限") {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        })

        // Bottom actions
        root.addView(makeSectionHeader("准备就绪"))
        root.addView(makeButton("手柄按键绑定与实时测试（如按键错位请先校准）") {
            startActivity(Intent(this, GamepadConfigActivity::class.java))
        })
        root.addView(makeButton("打开 2D 参数设置（分辨率 / DPI / Xbox 按键布局）") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        root.addView(makePrimaryButton("完成引导，直接进入 VR 空间") {
            prefs.onboardingCompleted = true
            startActivity(Intent(this, VrSpaceActivity::class.java))
            finish()
        })

        setContentView(scroll)
    }

    private fun refreshStatuses() {
        val hasRoot = privilegeManager.isRootAvailable()
        val hasShizuku = privilegeManager.isShizukuAvailable()
        val shizukuGranted = privilegeManager.hasShizukuPermission()
        val statusText = when (privilegeManager.status.value) {
            PrivilegeStatus.CONNECTED_ROOT -> "已连接：Root (Magisk/KernelSU)"
            PrivilegeStatus.CONNECTED_SHIZUKU_ROOT -> "已连接：Shizuku/Sui (Root 模式)"
            PrivilegeStatus.CONNECTED_SHIZUKU_SHELL -> "已连接：Shizuku/Sui (Shell 模式)"
            PrivilegeStatus.CONNECTING -> "正在连接特权服务..."
            PrivilegeStatus.ERROR -> "连接失败：${privilegeManager.lastError.value.orEmpty()}"
            PrivilegeStatus.DISCONNECTED -> "尚未连接"
        }
        tvPrivStatus.text = buildString {
            appendLine("当前状态：$statusText")
            appendLine("Root (su)：${if (hasRoot) "可用" else "未检测到"}")
            append("Shizuku/Sui：${if (!hasShizuku) "未运行" else if (shizukuGranted) "已授权" else "运行中（待授权）"}")
        }

        val notifGranted = VrNotificationListener.isPermissionGranted(this)
        tvNotifStatus.text = if (notifGranted) "状态：已授予通知读取权限" else "状态：未授予（长按 Start 控制中心将无法显示系统通知）"

        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        tvCameraStatus.text = if (camGranted) "状态：已授予相机权限" else "状态：未授予（默认使用 Cardboard V1 参数）"
    }

    private fun makeTitle(text: String) = TextView(this).apply {
        this.text = text
        textSize = 26f
        setTextColor(Color.WHITE)
        setPadding(0, 0, 0, 16)
    }

    private fun makeSectionHeader(text: String) = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTextColor(Color.parseColor("#64B5F6"))
        setPadding(0, 36, 0, 10)
    }

    private fun makeBody(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.parseColor("#CFD8DC"))
        setPadding(0, 0, 0, 16)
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

    private fun makePrimaryButton(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setBackgroundColor(Color.parseColor("#1E88E5"))
        setTextColor(Color.WHITE)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = 12; bottomMargin = 24 }
    }
}
