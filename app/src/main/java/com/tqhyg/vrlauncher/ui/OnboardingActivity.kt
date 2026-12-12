package com.tqhyg.vrlauncher.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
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
import com.tqhyg.vrlauncher.xposed.VrToastContract
import com.tqhyg.vrlauncher.ui.Md2Ui.dp
import com.tqhyg.vrlauncher.ui.Md2Ui.makeBodyText
import com.tqhyg.vrlauncher.ui.Md2Ui.makeCard
import com.tqhyg.vrlauncher.ui.Md2Ui.makeFilledButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeOutlinedButton
import com.tqhyg.vrlauncher.ui.Md2Ui.makeScrollContainer
import com.tqhyg.vrlauncher.ui.Md2Ui.makeSectionTitle
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

class OnboardingActivity : AppCompatActivity() {

    private lateinit var prefs: VrPreferences
    private lateinit var privilegeManager: PrivilegeManager

    private lateinit var tvPrivStatus: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var tvCameraStatus: TextView
    private lateinit var tvXposedStatus: TextView

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku 已授权", Toast.LENGTH_SHORT).show()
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
            privilegeManager.status.collect { refreshStatuses() }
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
        val (root, _, bodyHost) = Md2Ui.createScaffold(this, "VRLauncher 初始化")
        val (scroll, content) = makeScrollContainer()
        bodyHost.addView(scroll)

        // 1. Privilege
        content.addView(makeSectionTitle("1. 提权服务（必需）"))
        val (privCard, privBox) = makeCard()
        tvPrivStatus = makeBodyText("检测中...", secondary = true)
        privBox.addView(tvPrivStatus)
        privBox.addView(makeFilledButton("连接 Root / Shizuku") {
            privilegeManager.connect()
            refreshStatuses()
        })
        privBox.addView(makeOutlinedButton("请求 Shizuku / Sui 授权") {
            if (!privilegeManager.isShizukuAvailable()) {
                Toast.makeText(this, "未检测到运行中的 Shizuku / Sui", Toast.LENGTH_SHORT).show()
            } else {
                privilegeManager.requestShizukuPermission()
            }
        })
        content.addView(privCard)

        // 2. Notification
        content.addView(makeSectionTitle("2. 通知读取（可选）"))
        val (notifCard, notifBox) = makeCard()
        tvNotifStatus = makeBodyText("检测中...", secondary = true)
        notifBox.addView(tvNotifStatus)
        notifBox.addView(makeOutlinedButton("授予通知权限") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        })
        content.addView(notifCard)

        // 3. Camera
        content.addView(makeSectionTitle("3. 相机权限（可选，Cardboard 扫码）"))
        val (camCard, camBox) = makeCard()
        tvCameraStatus = makeBodyText("检测中...", secondary = true)
        camBox.addView(tvCameraStatus)
        camBox.addView(makeOutlinedButton("授予相机权限") {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        })
        content.addView(camCard)

        // 4. LSPosed Toast Hook (optional)
        content.addView(makeSectionTitle("4. Toast 转发模块（可选，LSPosed）"))
        val (xpCard, xpBox) = makeCard()
        tvXposedStatus = makeBodyText("检测中...", secondary = true)
        xpBox.addView(tvXposedStatus)
        content.addView(xpCard)

        // 5. Quick actions
        content.addView(makeSectionTitle("5. 配置与启动"))
        val (actCard, actBox) = makeCard()
        actBox.addView(makeOutlinedButton("手柄按键校准与测试") {
            startActivity(Intent(this, GamepadConfigActivity::class.java))
        })
        actBox.addView(makeOutlinedButton("2D 设置") {
            startActivity(Intent(this, SettingsActivity::class.java))
        })
        actBox.addView(makeFilledButton("进入 VR 空间") {
            prefs.onboardingCompleted = true
            startActivity(Intent(this, VrSpaceActivity::class.java))
            finish()
        }.apply {
            setPadding(0, dp(12), 0, dp(12))
        })
        content.addView(actCard)

        setContentView(root)
    }

    private fun refreshStatuses() {
        val hasRoot = privilegeManager.isRootAvailable()
        val hasShizuku = privilegeManager.isShizukuAvailable()
        val shizukuGranted = privilegeManager.hasShizukuPermission()
        val statusText = when (privilegeManager.status.value) {
            PrivilegeStatus.CONNECTED_ROOT -> "已连接：Root"
            PrivilegeStatus.CONNECTED_SHIZUKU_ROOT -> "已连接：Shizuku (Root)"
            PrivilegeStatus.CONNECTED_SHIZUKU_SHELL -> "已连接：Shizuku (Shell)"
            PrivilegeStatus.CONNECTING -> "连接中..."
            PrivilegeStatus.ERROR -> "失败：${privilegeManager.lastError.value.orEmpty()}"
            PrivilegeStatus.DISCONNECTED -> "未连接"
        }
        tvPrivStatus.text = "$statusText  ·  Root: ${if (hasRoot) "可用" else "无"}  ·  Shizuku: ${if (!hasShizuku) "未运行" else if (shizukuGranted) "已授权" else "待授权"}"
        tvPrivStatus.setTextColor(
            if (privilegeManager.status.value.name.startsWith("CONNECTED")) Md2Ui.SUCCESS else Md2Ui.TEXT_SECONDARY
        )

        val notifGranted = VrNotificationListener.isPermissionGranted(this)
        tvNotifStatus.text = if (notifGranted) "已授权" else "未授权（控制中心不显示通知）"
        tvNotifStatus.setTextColor(if (notifGranted) Md2Ui.SUCCESS else Md2Ui.TEXT_SECONDARY)

        val camGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        tvCameraStatus.text = if (camGranted) "已授权" else "未授权（使用默认 Cardboard 参数）"
        tvCameraStatus.setTextColor(if (camGranted) Md2Ui.SUCCESS else Md2Ui.TEXT_SECONDARY)

        val hookTs = runCatching {
            Settings.Global.getLong(contentResolver, VrToastContract.SETTINGS_KEY_HOOK_ACTIVE_TS, 0L)
        }.getOrDefault(0L)
        if (hookTs > 0L) {
            tvXposedStatus.text = "已激活（系统框架 Toast 拦截就绪，仅在 VR 运行时生效）"
            tvXposedStatus.setTextColor(Md2Ui.SUCCESS)
        } else {
            tvXposedStatus.text = "未激活（如需在 VR 中转发应用 Toast，请在 LSPosed 中启用本模块并仅勾选「系统框架」）"
            tvXposedStatus.setTextColor(Md2Ui.TEXT_SECONDARY)
        }
    }
}
