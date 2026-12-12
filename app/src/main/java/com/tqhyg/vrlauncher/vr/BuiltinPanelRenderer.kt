package com.tqhyg.vrlauncher.vr

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.notification.VrNotificationItem
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus

/**
 * Renders crisp glassmorphic UI onto built-in VR panels (App List, App Switcher, VR Settings, Control Center)
 * and handles hit-testing + D-pad focus navigation.
 */
class BuiltinPanelRenderer(
    private val prefs: VrPreferences
) {
    data class ClickableRegion(
        val id: String,
        val rect: RectF,
        val onClick: () -> Unit
    )

    private val regionsByPanel = HashMap<String, List<ClickableRegion>>()
    private val selectedIndexByPanel = HashMap<String, Int>()
    private val scrollOffsetByPanel = HashMap<String, Float>()

    // Reusable paints
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 42f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#90CAF9")
        textSize = 24f
    }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 24f
    }
    private val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0BEC5")
        textSize = 20f
    }

    fun getSelectedIndex(panelId: String): Int = selectedIndexByPanel[panelId] ?: 0

    fun moveFocus(panel: VrPanel, dCol: Int, dRow: Int) {
        val regions = regionsByPanel[panel.id].orEmpty()
        if (regions.isEmpty()) return
        val cols = when (panel.type) {
            PanelType.APP_LIST -> 4
            PanelType.CONTROL_CENTER -> 3
            else -> 2
        }
        val cur = (selectedIndexByPanel[panel.id] ?: 0).coerceIn(0, regions.lastIndex)
        val next = (cur + dCol + dRow * cols).coerceIn(0, regions.lastIndex)
        selectedIndexByPanel[panel.id] = next
        // Keep selected item scrolled into view
        val rect = regions[next].rect
        val curScroll = scrollOffsetByPanel[panel.id] ?: 0f
        if (rect.bottom > panel.heightPx - 40f) {
            scrollOffsetByPanel[panel.id] = curScroll + (rect.bottom - (panel.heightPx - 80f))
        } else if (rect.top < 110f) {
            scrollOffsetByPanel[panel.id] = (curScroll - (140f - rect.top)).coerceAtLeast(0f)
        }
        panel.needsCanvasRedraw = true
    }

    fun scrollPanel(panel: VrPanel, deltaPx: Float) {
        val cur = scrollOffsetByPanel[panel.id] ?: 0f
        scrollOffsetByPanel[panel.id] = (cur + deltaPx).coerceAtLeast(0f)
        panel.needsCanvasRedraw = true
    }

    fun activateFocusedItem(panel: VrPanel): Boolean {
        val regions = regionsByPanel[panel.id].orEmpty()
        val idx = selectedIndexByPanel[panel.id] ?: return false
        val target = regions.getOrNull(idx) ?: return false
        target.onClick()
        panel.needsCanvasRedraw = true
        return true
    }

    fun clickAtNormalized(panel: VrPanel, u: Float, v: Float): Boolean {
        val x = u * panel.widthPx
        val y = v * panel.heightPx
        val regions = regionsByPanel[panel.id].orEmpty()
        for ((idx, region) in regions.withIndex()) {
            if (region.rect.contains(x, y)) {
                selectedIndexByPanel[panel.id] = idx
                region.onClick()
                panel.needsCanvasRedraw = true
                return true
            }
        }
        return false
    }

    fun renderAppList(
        panel: VrPanel,
        apps: List<AppInfo>,
        activeAppCount: Int,
        parkedAppCount: Int,
        privilegeStatus: PrivilegeStatus,
        hudToast: String?,
        onLaunchApp: (AppInfo) -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            drawPanelBackground(canvas, panel.widthPx, panel.heightPx, "#0C1529")
            val privBadge = when (privilegeStatus) {
                PrivilegeStatus.CONNECTED_ROOT -> "ROOT (Magisk/KSU)"
                PrivilegeStatus.CONNECTED_SHIZUKU_ROOT -> "SHIZUKU (ROOT)"
                PrivilegeStatus.CONNECTED_SHIZUKU_SHELL -> "SHIZUKU (SHELL)"
                PrivilegeStatus.CONNECTING -> "正在连接特权服务..."
                else -> "未提权 (部分功能受限)"
            }
            drawHeader(
                canvas,
                panel.widthPx,
                "应用桌面",
                "$privBadge  |  活跃 $activeAppCount/${prefs.maxActiveApps}  收纳 $parkedAppCount"
            )

            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f
            val selected = selectedIndexByPanel[panel.id] ?: 0
            val cols = 4
            val pad = 32f
            val gap = 22f
            val topStart = 128f - scrollY
            val cardW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
            val cardH = 156f

            canvas.save()
            canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 54f)

            apps.forEachIndexed { idx, app ->
                val row = idx / cols
                val col = idx % cols
                val left = pad + col * (cardW + gap)
                val top = topStart + row * (cardH + gap)
                val rect = RectF(left, top, left + cardW, top + cardH)
                regions.add(ClickableRegion("app_${app.packageName}", rect) { onLaunchApp(app) })

                if (rect.bottom < 100f || rect.top > panel.heightPx) return@forEachIndexed

                val isSel = idx == selected
                cardPaint.color = if (isSel) Color.parseColor("#234375") else Color.parseColor("#16233D")
                canvas.drawRoundRect(rect, 20f, 20f, cardPaint)
                borderPaint.color = if (isSel) Color.parseColor("#64B5F6") else Color.parseColor("#2B3D60")
                canvas.drawRoundRect(rect, 20f, 20f, borderPaint)

                // App icon
                val iconSize = 72f
                val iconLeft = rect.centerX() - iconSize / 2f
                val iconTop = rect.top + 20f
                val iconRect = RectF(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                if (app.icon != null) {
                    canvas.drawBitmap(app.icon, null, iconRect, null)
                } else {
                    cardPaint.color = Color.parseColor("#3B5998")
                    canvas.drawRoundRect(iconRect, 16f, 16f, cardPaint)
                }

                // App label
                val ellipsized = TextUtils.ellipsize(app.label, labelPaint, cardW - 20f, TextUtils.TruncateAt.END).toString()
                val tw = labelPaint.measureText(ellipsized)
                canvas.drawText(ellipsized, rect.centerX() - tw / 2f, rect.bottom - 24f, labelPaint)
            }
            canvas.restore()

            val footer = hudToast ?: "LB/RB 切面板  |  左摇杆+RT 点击  |  十字键导航  |  RS 回正  |  长按Start 控制中心"
            drawFooter(canvas, panel.widthPx, panel.heightPx, footer)
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    fun renderAppSwitcher(
        panel: VrPanel,
        runningApps: List<VrPanel>,
        onFocusOrRestore: (VrPanel) -> Unit,
        onCloseAndKill: (VrPanel) -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            drawPanelBackground(canvas, panel.widthPx, panel.heightPx, "#10162B")
            drawHeader(
                canvas,
                panel.widthPx,
                "已打开的应用切换器",
                "活跃上限 ${prefs.maxActiveApps} | 超限自动收纳暂停渲染，仅在此手动关闭才回收虚拟屏与进程"
            )

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f

            if (runningApps.isEmpty()) {
                val msg = "暂无已打开的第三方应用，请在“应用桌面”中启动"
                val tw = subtitlePaint.measureText(msg)
                canvas.drawText(msg, (panel.widthPx - tw) / 2f, panel.heightPx / 2f, subtitlePaint)
            } else {
                canvas.save()
                canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 54f)
                var y = 132f - scrollY
                val rowH = 112f
                runningApps.forEach { appPanel ->
                    val rowRect = RectF(36f, y, panel.widthPx - 36f, y + rowH)
                    cardPaint.color = if (appPanel.isParked) Color.parseColor("#1D1E34") else Color.parseColor("#162B47")
                    canvas.drawRoundRect(rowRect, 18f, 18f, cardPaint)
                    borderPaint.color = if (appPanel.isParked) Color.parseColor("#7E57C2") else Color.parseColor("#4FC3F7")
                    canvas.drawRoundRect(rowRect, 18f, 18f, borderPaint)

                    val statusTag = if (appPanel.isParked) "[已收纳 · 暂停渲染]" else "[运行中 · Display #${appPanel.displayId}]"
                    canvas.drawText(appPanel.title, rowRect.left + 26f, rowRect.top + 46f, titlePaint.apply { textSize = 30f })
                    titlePaint.textSize = 42f
                    canvas.drawText(statusTag, rowRect.left + 26f, rowRect.top + 84f, subtitlePaint)

                    // Restore/Focus button
                    val btnRestore = RectF(rowRect.right - 370f, rowRect.top + 22f, rowRect.right - 200f, rowRect.bottom - 22f)
                    val restoreIdx = regions.size
                    regions.add(ClickableRegion("restore_${appPanel.id}", btnRestore) { onFocusOrRestore(appPanel) })
                    drawButton(canvas, btnRestore, if (appPanel.isParked) "恢复前台" else "聚焦面板", restoreIdx == selected, "#1E88E5")

                    // Close & Kill button
                    val btnClose = RectF(rowRect.right - 180f, rowRect.top + 22f, rowRect.right - 20f, rowRect.bottom - 22f)
                    val closeIdx = regions.size
                    regions.add(ClickableRegion("close_${appPanel.id}", btnClose) { onCloseAndKill(appPanel) })
                    drawButton(canvas, btnClose, "关闭回收", closeIdx == selected, "#D32F2F")

                    y += rowH + 18f
                }
                canvas.restore()
            }

            drawFooter(canvas, panel.widthPx, panel.heightPx, "退出 VRLauncher 时会自动释放虚拟屏但保留应用在后台运行")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    fun renderSettings(
        panel: VrPanel,
        onSettingsChanged: () -> Unit,
        onScanCardboardQr: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            drawPanelBackground(canvas, panel.widthPx, panel.heightPx, "#0E1A26")
            drawHeader(canvas, panel.widthPx, "VRLauncher 动态设置", "修改后实时生效（分辨率/DPI 对新打开的应用生效）")

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f

            data class SettingRow(val title: String, val value: String, val onDec: () -> Unit, val onInc: () -> Unit)

            val resList = VrPreferences.RESOLUTION_PRESETS
            val curResIdx = resList.indexOfFirst { it.first == prefs.virtualDisplayWidth && it.second == prefs.virtualDisplayHeight }
                .let { if (it < 0) 1 else it }
            val dpiList = VrPreferences.DPI_PRESETS
            val curDpiIdx = dpiList.indexOf(prefs.virtualDisplayDpi).let { if (it < 0) 2 else it }
            val backends = PrivilegeBackend.entries
            val curBackendIdx = backends.indexOf(prefs.privilegeBackend)

            val rows = listOf(
                SettingRow(
                    "虚拟屏分辨率",
                    "${prefs.virtualDisplayWidth} x ${prefs.virtualDisplayHeight}",
                    {
                        val next = resList[(curResIdx - 1 + resList.size) % resList.size]
                        prefs.virtualDisplayWidth = next.first
                        prefs.virtualDisplayHeight = next.second
                        onSettingsChanged()
                    },
                    {
                        val next = resList[(curResIdx + 1) % resList.size]
                        prefs.virtualDisplayWidth = next.first
                        prefs.virtualDisplayHeight = next.second
                        onSettingsChanged()
                    }
                ),
                SettingRow(
                    "虚拟屏 DPI",
                    "${prefs.virtualDisplayDpi} dpi",
                    {
                        prefs.virtualDisplayDpi = dpiList[(curDpiIdx - 1 + dpiList.size) % dpiList.size]
                        onSettingsChanged()
                    },
                    {
                        prefs.virtualDisplayDpi = dpiList[(curDpiIdx + 1) % dpiList.size]
                        onSettingsChanged()
                    }
                ),
                SettingRow(
                    "Xbox A/B 键位布局",
                    if (prefs.xboxABackBConfirm) "A 返回 / B 确认" else "A 确认 / B 返回",
                    { prefs.xboxABackBConfirm = !prefs.xboxABackBConfirm; onSettingsChanged() },
                    { prefs.xboxABackBConfirm = !prefs.xboxABackBConfirm; onSettingsChanged() }
                ),
                SettingRow(
                    "同时运行应用数量上限",
                    "${prefs.maxActiveApps} 个",
                    { prefs.maxActiveApps = prefs.maxActiveApps - 1; onSettingsChanged() },
                    { prefs.maxActiveApps = prefs.maxActiveApps + 1; onSettingsChanged() }
                ),
                SettingRow(
                    "右摇杆滚动模式",
                    prefs.scrollMode.label,
                    {
                        prefs.scrollMode = if (prefs.scrollMode == ScrollMode.TOUCH_SWIPE) ScrollMode.MOUSE_WHEEL else ScrollMode.TOUCH_SWIPE
                        onSettingsChanged()
                    },
                    {
                        prefs.scrollMode = if (prefs.scrollMode == ScrollMode.TOUCH_SWIPE) ScrollMode.MOUSE_WHEEL else ScrollMode.TOUCH_SWIPE
                        onSettingsChanged()
                    }
                ),
                SettingRow(
                    "VR 面板视距",
                    String.format("%.1f m", prefs.panelDistance),
                    { prefs.panelDistance = prefs.panelDistance - 0.2f; onSettingsChanged() },
                    { prefs.panelDistance = prefs.panelDistance + 0.2f; onSettingsChanged() }
                ),
                SettingRow(
                    "VR 面板缩放",
                    String.format("%.0f%%", prefs.panelScale * 100f),
                    { prefs.panelScale = prefs.panelScale - 0.1f; onSettingsChanged() },
                    { prefs.panelScale = prefs.panelScale + 0.1f; onSettingsChanged() }
                ),
                SettingRow(
                    "面板曲面弧度",
                    String.format("%.2f", prefs.panelCurvature),
                    { prefs.panelCurvature = prefs.panelCurvature - 0.05f; onSettingsChanged() },
                    { prefs.panelCurvature = prefs.panelCurvature + 0.05f; onSettingsChanged() }
                ),
                SettingRow(
                    "提权后端偏好",
                    prefs.privilegeBackend.label,
                    {
                        prefs.privilegeBackend = backends[(curBackendIdx - 1 + backends.size) % backends.size]
                        onSettingsChanged()
                    },
                    {
                        prefs.privilegeBackend = backends[(curBackendIdx + 1) % backends.size]
                        onSettingsChanged()
                    }
                )
            )

            canvas.save()
            canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 54f)
            var y = 126f - scrollY
            val rowH = 74f
            rows.forEach { row ->
                val rect = RectF(36f, y, panel.widthPx - 36f, y + rowH)
                cardPaint.color = Color.parseColor("#16283B")
                canvas.drawRoundRect(rect, 14f, 14f, cardPaint)
                canvas.drawText(row.title, rect.left + 22f, rect.centerY() + 9f, labelPaint)

                val valW = subtitlePaint.measureText(row.value)
                canvas.drawText(row.value, rect.right - 220f - valW, rect.centerY() + 9f, subtitlePaint)

                val btnDec = RectF(rect.right - 196f, rect.top + 12f, rect.right - 114f, rect.bottom - 12f)
                val decIdx = regions.size
                regions.add(ClickableRegion("dec_${row.title}", btnDec, row.onDec))
                drawButton(canvas, btnDec, "-", decIdx == selected, "#294866")

                val btnInc = RectF(rect.right - 102f, rect.top + 12f, rect.right - 20f, rect.bottom - 12f)
                val incIdx = regions.size
                regions.add(ClickableRegion("inc_${row.title}", btnInc, row.onInc))
                drawButton(canvas, btnInc, "+", incIdx == selected, "#1E88E5")

                y += rowH + 12f
            }

            // Cardboard QR Code button at bottom of list
            val qrRect = RectF(36f, y + 6f, panel.widthPx - 36f, y + 76f)
            val qrIdx = regions.size
            regions.add(ClickableRegion("scan_cardboard_qr", qrRect, onScanCardboardQr))
            drawButton(canvas, qrRect, "扫描 Google Cardboard 眼镜参数二维码", qrIdx == selected, "#00897B")
            canvas.restore()

            drawFooter(canvas, panel.widthPx, panel.heightPx, "长按桌面图标也可在普通 2D 屏幕进入此设置页")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    fun renderControlCenter(
        panel: VrPanel,
        notifications: List<VrNotificationItem>,
        wifiOn: Boolean,
        btOn: Boolean,
        onToggleWifi: () -> Unit,
        onToggleBluetooth: () -> Unit,
        onVolumeDown: () -> Unit,
        onVolumeUp: () -> Unit,
        onScanQr: () -> Unit,
        onExitVr: () -> Unit,
        onDismissNotification: (String) -> Unit,
        onClearAllNotifications: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            drawPanelBackground(canvas, panel.widthPx, panel.heightPx, "#121324")
            drawHeader(canvas, panel.widthPx, "通知与控制中心", "长按 Start 键随时唤出或隐藏")

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val pad = 32f
            val gap = 18f
            val cols = 3
            val btnW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
            val btnH = 74f

            val toggles = listOf(
                Triple(if (wifiOn) "Wi-Fi: 开" else "Wi-Fi: 关", if (wifiOn) "#1E88E5" else "#37474F", onToggleWifi),
                Triple(if (btOn) "蓝牙: 开" else "蓝牙: 关", if (btOn) "#1E88E5" else "#37474F", onToggleBluetooth),
                Triple("音量 -", "#455A64", onVolumeDown),
                Triple("音量 +", "#455A64", onVolumeUp),
                Triple("Cardboard 扫码", "#00897B", onScanQr),
                Triple("退出 VR (保留应用)", "#C62828", onExitVr)
            )

            toggles.forEachIndexed { idx, (label, color, action) ->
                val r = idx / cols
                val c = idx % cols
                val rect = RectF(
                    pad + c * (btnW + gap),
                    124f + r * (btnH + 14f),
                    pad + c * (btnW + gap) + btnW,
                    124f + r * (btnH + 14f) + btnH
                )
                val regIdx = regions.size
                regions.add(ClickableRegion("toggle_$idx", rect, action))
                drawButton(canvas, rect, label, regIdx == selected, color)
            }

            // Notifications Section
            val notifHeaderY = 310f
            canvas.drawText("通知 (${notifications.size})", pad, notifHeaderY, titlePaint.apply { textSize = 28f })
            titlePaint.textSize = 42f

            val clearRect = RectF(panel.widthPx - 200f, notifHeaderY - 34f, panel.widthPx - pad, notifHeaderY + 12f)
            val clearIdx = regions.size
            regions.add(ClickableRegion("clear_all_notif", clearRect, onClearAllNotifications))
            drawButton(canvas, clearRect, "全部清除", clearIdx == selected, "#546E7A")

            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f
            canvas.save()
            canvas.clipRect(0f, notifHeaderY + 22f, panel.widthPx.toFloat(), panel.heightPx - 54f)
            var y = notifHeaderY + 32f - scrollY
            if (notifications.isEmpty()) {
                canvas.drawText("暂无通知（请确认已在引导页授予通知读取权限）", pad, y + 40f, smallPaint)
            } else {
                notifications.forEach { n ->
                    val rect = RectF(pad, y, panel.widthPx - pad, y + 88f)
                    val regIdx = regions.size
                    regions.add(ClickableRegion("notif_${n.key}", rect) { onDismissNotification(n.key) })

                    cardPaint.color = if (regIdx == selected) Color.parseColor("#2A3A5E") else Color.parseColor("#1A2238")
                    canvas.drawRoundRect(rect, 14f, 14f, cardPaint)
                    borderPaint.color = if (regIdx == selected) Color.parseColor("#64B5F6") else Color.parseColor("#2C3854")
                    canvas.drawRoundRect(rect, 14f, 14f, borderPaint)

                    val titleText = TextUtils.ellipsize("${n.appName} · ${n.title}", labelPaint, rect.width() - 36f, TextUtils.TruncateAt.END).toString()
                    val bodyText = TextUtils.ellipsize(n.text, smallPaint, rect.width() - 36f, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(titleText, rect.left + 18f, rect.top + 36f, labelPaint)
                    canvas.drawText(bodyText, rect.left + 18f, rect.top + 68f, smallPaint)
                    y += 100f
                }
            }
            canvas.restore()

            drawFooter(canvas, panel.widthPx, panel.heightPx, "点击通知条目可清除该通知")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    private fun drawPanelBackground(canvas: Canvas, w: Int, h: Int, hex: String) {
        bgPaint.color = Color.parseColor(hex)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)
    }

    private fun drawHeader(canvas: Canvas, w: Int, title: String, subtitle: String) {
        bgPaint.color = Color.parseColor("#14223D")
        canvas.drawRect(0f, 0f, w.toFloat(), 108f, bgPaint)
        canvas.drawText(title, 34f, 52f, titlePaint)
        canvas.drawText(subtitle, 34f, 88f, subtitlePaint)
    }

    private fun drawFooter(canvas: Canvas, w: Int, h: Int, text: String) {
        bgPaint.color = Color.parseColor("#0A1120")
        canvas.drawRect(0f, h - 50f, w.toFloat(), h.toFloat(), bgPaint)
        val trimmed = TextUtils.ellipsize(text, smallPaint, w - 48f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(trimmed, 24f, h - 18f, smallPaint)
    }

    private fun drawButton(canvas: Canvas, rect: RectF, text: String, focused: Boolean, fillHex: String) {
        cardPaint.color = Color.parseColor(fillHex)
        canvas.drawRoundRect(rect, 14f, 14f, cardPaint)
        if (focused) {
            borderPaint.color = Color.WHITE
            borderPaint.strokeWidth = 4f
            canvas.drawRoundRect(rect, 14f, 14f, borderPaint)
            borderPaint.strokeWidth = 3f
        }
        val bounds = Rect()
        labelPaint.getTextBounds(text, 0, text.length, bounds)
        canvas.drawText(
            text,
            rect.centerX() - bounds.width() / 2f,
            rect.centerY() + bounds.height() / 2f,
            labelPaint
        )
    }
}
