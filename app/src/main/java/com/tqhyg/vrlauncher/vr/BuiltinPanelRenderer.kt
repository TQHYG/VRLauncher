package com.tqhyg.vrlauncher.vr

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.OrientationOverride
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.notification.VrNotificationItem
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Renders frosted white translucent glass UI with Material You dynamic (or custom) accent colors,
 * Android-style vector status/quick-setting icons, Xbox button badges,
 * wide LT Radial Wheel with separate D-Pad & ABXY wings, left/right Control Center with Volume Slider,
 * and virtual hardware-emulating Soft Keyboard.
 */
class BuiltinPanelRenderer(
    private val prefs: VrPreferences,
    private val theme: VrTheme
) {
    data class HintChip(val badge: String, val label: String)

    data class ClickableRegion(
        val id: String,
        val rect: RectF,
        val col: Int = 0,
        val row: Int = 0,
        val payload: Any? = null,
        val onClick: () -> Unit
    )

    private val regionsByPanel = HashMap<String, List<ClickableRegion>>()
    private val selectedIndexByPanel = HashMap<String, Int>()
    private val scrollOffsetByPanel = HashMap<String, Float>()

    // App List overlays
    @Volatile
    var alphabetPickerOpen: Boolean = false
    @Volatile
    var activeLetterFilter: Char? = null // null = ALL, 'A'..'Z' or '#'
    @Volatile
    var appMenuTarget: AppInfo? = null
    @Volatile
    var settingsOpticsSubmenuOpen: Boolean = false

    // Soft Keyboard state
    @Volatile
    var keyboardShiftOn: Boolean = false

    // Paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 38f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val subtitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 22f
    }
    private val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 23f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val smallPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 19f
    }
    private val badgeTextPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 18f
        typeface = Typeface.DEFAULT_BOLD
    }

    fun getSelectedPayload(panelId: String): Any? {
        val regions = regionsByPanel[panelId].orEmpty()
        if (regions.isEmpty()) return null
        val idx = (selectedIndexByPanel[panelId] ?: 0).coerceIn(0, regions.lastIndex)
        return regions.getOrNull(idx)?.payload
    }

    fun getSelectedRegionId(panelId: String): String? {
        val regions = regionsByPanel[panelId].orEmpty()
        if (regions.isEmpty()) return null
        val idx = (selectedIndexByPanel[panelId] ?: 0).coerceIn(0, regions.lastIndex)
        return regions.getOrNull(idx)?.id
    }

    fun resetSelection(panelId: String) {
        selectedIndexByPanel[panelId] = 0
        scrollOffsetByPanel[panelId] = 0f
    }

    fun moveFocus(panel: VrPanel, dCol: Int, dRow: Int) {
        val regions = regionsByPanel[panel.id].orEmpty()
        if (regions.isEmpty()) return
        val curIdx = (selectedIndexByPanel[panel.id] ?: 0).coerceIn(0, regions.lastIndex)
        val cur = regions[curIdx]

        val targetRow = cur.row + dRow
        val targetCol = cur.col + dCol
        var bestIdx = curIdx

        if (dRow != 0) {
            val candidates = regions.withIndex().filter { it.value.row == targetRow }
            if (candidates.isNotEmpty()) {
                bestIdx = candidates.minByOrNull { kotlin.math.abs(it.value.col - cur.col) }?.index ?: curIdx
            }
        } else if (dCol != 0) {
            val sameRow = regions.withIndex().filter { it.value.row == cur.row }
            val nextInRow = sameRow.firstOrNull { it.value.col == targetCol }
            if (nextInRow != null) {
                bestIdx = nextInRow.index
            } else {
                // Allow jumping across columns (e.g. Control Center left notifications <-> right tiles)
                val targetColItems = regions.withIndex().filter { it.value.col == targetCol }
                bestIdx = if (targetColItems.isNotEmpty()) {
                    targetColItems.minByOrNull { kotlin.math.abs(it.value.row - cur.row) }?.index ?: curIdx
                } else {
                    (curIdx + dCol).coerceIn(0, regions.lastIndex)
                }
            }
        }

        selectedIndexByPanel[panel.id] = bestIdx
        val rect = regions[bestIdx].rect
        val curScroll = scrollOffsetByPanel[panel.id] ?: 0f
        if (rect.bottom > panel.heightPx - 36f) {
            scrollOffsetByPanel[panel.id] = curScroll + (rect.bottom - (panel.heightPx - 72f))
        } else if (rect.top < 116f && panel.type != PanelType.SOFT_KEYBOARD) {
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
        val idx = (selectedIndexByPanel[panel.id] ?: 0).coerceIn(0, regions.lastIndex.coerceAtLeast(0))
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

    // ==================== 1. APP LIST (Back=Alphabet Picker, X=Flip Settings, Y=Per-App Menu) ====================

    fun renderAppList(
        panel: VrPanel,
        allApps: List<AppInfo>,
        isAppsLoading: Boolean,
        activeAppCount: Int,
        pausedAppCount: Int,
        privilegeStatus: PrivilegeStatus,
        hudToast: String?,
        supportedRefreshRates: List<Int> = listOf(60),
        onLaunchApp: (AppInfo) -> Unit,
        onPinFavorite: (Int, AppInfo) -> Unit,
        onAlphabetChanged: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            val accent = theme.accentColor
            val filterTag = activeLetterFilter?.let { "筛选: $it" } ?: "全部 (${allApps.size})"
            val privTag = when (privilegeStatus) {
                PrivilegeStatus.CONNECTED_ROOT -> "ROOT"
                PrivilegeStatus.CONNECTED_SHIZUKU_ROOT -> "Sui/ROOT"
                PrivilegeStatus.CONNECTED_SHIZUKU_SHELL -> "Shizuku"
                else -> "未提权"
            }
            drawHeader(
                canvas,
                panel.widthPx,
                "应用桌面 · $filterTag",
                "$privTag  |  活跃 $activeAppCount/${prefs.maxActiveApps}  暂停 $pausedAppCount  |  分辨率 ${prefs.currentResolutionTier.id}"
            )

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val backKey = if (prefs.xboxABackBConfirm) "A" else "B"

            val menuApp = appMenuTarget
            if (menuApp != null) {
                renderAppMenuOverlay(canvas, panel, menuApp, selected, supportedRefreshRates, regions, onLaunchApp, onPinFavorite)
                regionsByPanel[panel.id] = regions
                return
            }

            if (alphabetPickerOpen) {
                renderAlphabetOverlay(canvas, panel, selected, regions, backKey, onAlphabetChanged)
                regionsByPanel[panel.id] = regions
                return
            }

            val filtered = if (activeLetterFilter == null) {
                allApps
            } else {
                allApps.filter { it.initialLetter == activeLetterFilter }
            }

            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f
            val cols = 4
            val pad = 32f
            val gap = 20f
            val topStart = 126f - scrollY
            val cardW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
            val cardH = 152f

            canvas.save()
            canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 46f)

            if (isAppsLoading) {
                subtitlePaint.color = theme.textSecondary
                canvas.drawText("应用列表加载中...", 48f, 220f, subtitlePaint)
            } else if (filtered.isEmpty()) {
                subtitlePaint.color = theme.textSecondary
                val msg = if (activeLetterFilter != null) {
                    "没有匹配“${activeLetterFilter}”的应用（按 $backKey 重新筛选）"
                } else {
                    "未找到可启动的应用"
                }
                canvas.drawText(msg, 48f, 220f, subtitlePaint)
            } else {
                filtered.forEachIndexed { idx, app ->
                    val row = idx / cols
                    val col = idx % cols
                    val left = pad + col * (cardW + gap)
                    val top = topStart + row * (cardH + gap)
                    val rect = RectF(left, top, left + cardW, top + cardH)
                    regions.add(ClickableRegion("app_${app.packageName}", rect, col, row, app) {
                        onLaunchApp(app)
                    })

                    if (rect.bottom < 100f || rect.top > panel.heightPx) return@forEachIndexed

                    val isSel = idx == selected
                    fillPaint.color = if (isSel) theme.accentSoftBg else theme.cardBg
                    canvas.drawRoundRect(rect, 20f, 20f, fillPaint)
                    strokePaint.color = if (isSel) accent else theme.dividerColor
                    strokePaint.strokeWidth = if (isSel) 4.5f else 2f
                    canvas.drawRoundRect(rect, 20f, 20f, strokePaint)

                    val iconSize = 68f
                    val iconRect = RectF(
                        rect.centerX() - iconSize / 2f,
                        rect.top + 18f,
                        rect.centerX() + iconSize / 2f,
                        rect.top + 18f + iconSize
                    )
                    if (app.icon != null) {
                        canvas.drawBitmap(app.icon, null, iconRect, null)
                    } else {
                        fillPaint.color = accent
                        canvas.drawRoundRect(iconRect, 16f, 16f, fillPaint)
                    }

                    val cfg = prefs.getAppLaunchConfig(app.packageName)
                    val isFav = app.packageName == prefs.favoriteApp1Pkg || app.packageName == prefs.favoriteApp2Pkg
                    if (isFav || cfg.orientation != OrientationOverride.DEFAULT ||
                        cfg.resolutionTierId != "default" || !cfg.showCursor
                    ) {
                        fillPaint.color = if (isFav) Color.parseColor("#EAB308") else accent
                        canvas.drawCircle(rect.right - 20f, rect.top + 20f, 7f, fillPaint)
                    }

                    labelPaint.color = theme.textPrimary
                    val ellipsized = TextUtils.ellipsize(app.label, labelPaint, cardW - 22f, TextUtils.TruncateAt.END).toString()
                    val tw = labelPaint.measureText(ellipsized)
                    canvas.drawText(ellipsized, rect.centerX() - tw / 2f, rect.bottom - 22f, labelPaint)
                }
            }
            canvas.restore()

            drawFooter(
                canvas,
                panel.widthPx,
                panel.heightPx,
                hudToast ?: "$backKey 键：26字母/拼音筛选  |  X 键：翻转设置  |  Y 键：应用与指针配置"
            )
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    private fun renderAlphabetOverlay(
        canvas: Canvas,
        panel: VrPanel,
        selected: Int,
        regions: MutableList<ClickableRegion>,
        backKey: String,
        onAlphabetChanged: () -> Unit
    ) {
        val letters = listOf("全部") + ('A'..'Z').map { it.toString() } + listOf("#")
        val cols = 7
        val pad = 42f
        val gap = 16f
        val btnW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
        val btnH = 104f
        val startY = 148f

        letters.forEachIndexed { idx, letter ->
            val r = idx / cols
            val c = idx % cols
            val rect = RectF(
                pad + c * (btnW + gap),
                startY + r * (btnH + gap),
                pad + c * (btnW + gap) + btnW,
                startY + r * (btnH + gap) + btnH
            )
            val isCurrentFilter = (letter == "全部" && activeLetterFilter == null) ||
                (letter.length == 1 && activeLetterFilter == letter[0])
            regions.add(ClickableRegion("alpha_$letter", rect, c, r, letter) {
                activeLetterFilter = if (letter == "全部") null else letter[0]
                alphabetPickerOpen = false
                resetSelection(panel.id)
                onAlphabetChanged()
            })
            val isSel = idx == selected
            val fill = when {
                isSel -> theme.accentColor
                isCurrentFilter -> theme.accentSoftBg
                else -> theme.cardBg
            }
            drawStyledButton(canvas, rect, letter, isSel, fill, isSel)
        }
        drawFooter(canvas, panel.widthPx, panel.heightPx, "按英文首字母或中文拼音首字母筛选应用（再按 $backKey 键关闭）")
    }

    private fun renderAppMenuOverlay(
        canvas: Canvas,
        panel: VrPanel,
        app: AppInfo,
        selected: Int,
        supportedRefreshRates: List<Int>,
        regions: MutableList<ClickableRegion>,
        onLaunchApp: (AppInfo) -> Unit,
        onPinFavorite: (Int, AppInfo) -> Unit
    ) {
        val cfg = prefs.getAppLaunchConfig(app.packageName)
        val box = RectF(76f, 108f, panel.widthPx - 76f, panel.heightPx - 52f)
        fillPaint.color = theme.cardBg
        canvas.drawRoundRect(box, 26f, 26f, fillPaint)
        strokePaint.color = theme.accentColor
        strokePaint.strokeWidth = 4f
        canvas.drawRoundRect(box, 26f, 26f, strokePaint)

        titlePaint.color = theme.textPrimary
        titlePaint.textSize = 28f
        canvas.drawText("${app.label} · 应用独立配置", box.left + 28f, box.top + 42f, titlePaint)
        titlePaint.textSize = 38f

        subtitlePaint.color = theme.textSecondary
        val resolvedSize = prefs.resolveAppDisplaySize(app)
        val resolvedDpi = prefs.resolveAppDpi(app)
        val resolvedFps = if (cfg.refreshRateHz > 0) "${cfg.refreshRateHz}Hz" else if (prefs.virtualDisplayRefreshRateHz > 0) "${prefs.virtualDisplayRefreshRateHz}Hz(全局)" else "跟随主屏"
        val resolvedOri = if (resolvedSize.first <= resolvedSize.second) "竖屏" else "横屏"
        canvas.drawText(
            "生效参数：${resolvedSize.first}×${resolvedSize.second} ($resolvedOri) · ${resolvedDpi}dpi · $resolvedFps",
            box.left + 28f,
            box.top + 74f,
            subtitlePaint
        )

        // Subtle horizontal divider under header
        fillPaint.color = theme.dividerColor
        canvas.drawRect(box.left + 24f, box.top + 90f, box.right - 24f, box.top + 92f, fillPaint)

        // Two-column split: Left = Display & Input Params (col=0), Right = Action Buttons (col=1)
        val splitX = box.left + (box.width() * 0.59f)
        canvas.drawRect(splitX, box.top + 104f, splitX + 2f, box.bottom - 22f, fillPaint)

        val leftX = box.left + 28f
        val leftR = splitX - 24f
        val rightX = splitX + 24f
        val rightR = box.right - 28f

        smallPaint.color = theme.textSecondary
        canvas.drawText("显示与输入设置（按确认键循环切换）", leftX, box.top + 122f, smallPaint)
        canvas.drawText("操作", rightX, box.top + 122f, smallPaint)

        val fpsOptions = VrPreferences.buildVirtualDisplayFpsOptions(supportedRefreshRates)
        val dpiOptions = listOf(0) + VrPreferences.DPI_PRESETS

        val leftOptions = listOf(
            Pair("分辨率：${if (cfg.resolutionTierId == "default") "跟随全局 (${prefs.resolutionTierId})" else cfg.resolutionTierId}") {
                val ids = listOf("default") + VrPreferences.RESOLUTION_TIERS.map { it.id }
                val next = ids[(ids.indexOf(cfg.resolutionTierId) + 1) % ids.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(resolutionTierId = next))
            },
            Pair("DPI 密度：${if (cfg.dpi <= 0) "跟随全局 (${prefs.virtualDisplayDpi})" else "${cfg.dpi} dpi"}") {
                val idx = dpiOptions.indexOf(cfg.dpi).let { if (it < 0) 0 else it }
                val next = dpiOptions[(idx + 1) % dpiOptions.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(dpi = next))
            },
            Pair("帧率：${if (cfg.refreshRateHz <= 0) "跟随全局" else "${cfg.refreshRateHz} Hz"}") {
                val idx = fpsOptions.indexOf(cfg.refreshRateHz).let { if (it < 0) 0 else it }
                val next = fpsOptions[(idx + 1) % fpsOptions.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(refreshRateHz = next))
            },
            Pair("横竖屏：${cfg.orientation.label}") {
                val all = OrientationOverride.entries
                val next = all[(all.indexOf(cfg.orientation) + 1) % all.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(orientation = next))
            },
            Pair("虚拟鼠标：${if (cfg.showCursor) "显示（默认）" else "隐藏（TV/遥控器）"}") {
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(showCursor = !cfg.showCursor))
            }
        )

        var ly = box.top + 138f
        val leftBtnH = 64f
        leftOptions.forEachIndexed { idx, (label, action) ->
            val rect = RectF(leftX, ly, leftR, ly + leftBtnH)
            val regionIdx = regions.size
            regions.add(ClickableRegion("menu_left_$idx", rect, col = 0, row = idx, payload = null, onClick = action))
            val isSel = regionIdx == selected
            val fill = if (isSel) theme.accentSoftBg else Color.argb(235, 236, 240, 248)
            drawStyledButton(canvas, rect, label, isSel, fill, false)
            ly += leftBtnH + 12f
        }

        val isFav1 = prefs.favoriteApp1Pkg == app.packageName
        val isFav2 = prefs.favoriteApp2Pkg == app.packageName
        val rightOptions = listOf(
            Triple("启动 ${app.label}", true) {
                appMenuTarget = null
                resetSelection(panel.id)
                onLaunchApp(app)
            },
            Triple(if (isFav1) "✓ 轮盘常用应用 1" else "设为 LT 轮盘常用 1", false) {
                onPinFavorite(1, app)
            },
            Triple(if (isFav2) "✓ 轮盘常用应用 2" else "设为 LT 轮盘常用 2", false) {
                onPinFavorite(2, app)
            },
            Triple("取消 / 返回列表", false) {
                appMenuTarget = null
                resetSelection(panel.id)
            }
        )

        var ry = box.top + 138f
        val rightBtnH = 78f
        rightOptions.forEachIndexed { idx, (label, isPrimary, action) ->
            val rect = RectF(rightX, ry, rightR, ry + rightBtnH)
            val regionIdx = regions.size
            regions.add(ClickableRegion("menu_right_$idx", rect, col = 1, row = idx, payload = null, onClick = action))
            val isSel = regionIdx == selected
            val fill = when {
                isPrimary -> theme.accentColor
                isSel -> theme.accentSoftBg
                else -> Color.argb(235, 236, 240, 248)
            }
            drawStyledButton(canvas, rect, label, isSel, fill, isPrimary)
            ry += rightBtnH + 16f
        }

        drawFooter(canvas, panel.widthPx, panel.heightPx, "方向键左右切换左栏参数 / 右栏操作 · 参数修改即时保存，下次启动生效")
    }

    // ==================== 2. APP SWITCHER ====================

    fun renderAppSwitcher(
        panel: VrPanel,
        runningApps: List<VrPanel>,
        onFocusOrRestore: (VrPanel) -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            drawHeader(
                canvas,
                panel.widthPx,
                "已打开的应用切换器 (${runningApps.size})",
                "十字键选卡片  |  确认键切换  |  长按 X 关闭应用"
            )

            val selected = (selectedIndexByPanel[panel.id] ?: 0).coerceIn(0, runningApps.lastIndex.coerceAtLeast(0))
            if (runningApps.isNotEmpty()) {
                selectedIndexByPanel[panel.id] = selected
            }
            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f

            if (runningApps.isEmpty()) {
                subtitlePaint.color = theme.textSecondary
                val msg = "暂无已打开的第三方应用，请在“应用桌面”中启动"
                val tw = subtitlePaint.measureText(msg)
                canvas.drawText(msg, (panel.widthPx - tw) / 2f, panel.heightPx / 2f, subtitlePaint)
            } else {
                canvas.save()
                canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 46f)
                val cols = 3
                val pad = 34f
                val gap = 24f
                val cardW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
                val cardH = 246f
                val startY = 132f - scrollY

                runningApps.forEachIndexed { idx, appPanel ->
                    val r = idx / cols
                    val c = idx % cols
                    val left = pad + c * (cardW + gap)
                    val top = startY + r * (cardH + gap)
                    val rect = RectF(left, top, left + cardW, top + cardH)
                    regions.add(ClickableRegion("sw_${appPanel.id}", rect, c, r, appPanel) {
                        onFocusOrRestore(appPanel)
                    })

                    if (rect.bottom < 100f || rect.top > panel.heightPx) return@forEachIndexed

                    val isSel = idx == selected
                    fillPaint.color = if (appPanel.isParked) theme.cardPausedBg else theme.cardBg
                    canvas.drawRoundRect(rect, 22f, 22f, fillPaint)
                    strokePaint.color = if (isSel) theme.accentColor else theme.dividerColor
                    strokePaint.strokeWidth = if (isSel) 5f else 2f
                    canvas.drawRoundRect(rect, 22f, 22f, strokePaint)

                    val thumbBox = RectF(rect.left + 16f, rect.top + 16f, rect.right - 16f, rect.bottom - 76f)
                    fillPaint.color = if (appPanel.isParked) Color.parseColor("#CBD5E1") else theme.accentSoftBg
                    canvas.drawRoundRect(thumbBox, 14f, 14f, fillPaint)

                    val aspect = appPanel.aspectRatio
                    val maxH = thumbBox.height() - 18f
                    val maxW = thumbBox.width() - 24f
                    val mockW: Float
                    val mockH: Float
                    if (aspect >= 1f) {
                        mockW = maxW.coerceAtMost(maxH * aspect)
                        mockH = mockW / aspect
                    } else {
                        mockH = maxH
                        mockW = (mockH * aspect).coerceAtMost(maxW)
                    }
                    val mockRect = RectF(
                        thumbBox.centerX() - mockW / 2f,
                        thumbBox.centerY() - mockH / 2f,
                        thumbBox.centerX() + mockW / 2f,
                        thumbBox.centerY() + mockH / 2f
                    )
                    fillPaint.color = if (appPanel.isParked) Color.parseColor("#94A3B8") else Color.WHITE
                    canvas.drawRoundRect(mockRect, 10f, 10f, fillPaint)
                    strokePaint.color = if (appPanel.isParked) Color.parseColor("#64748B") else theme.accentColor
                    strokePaint.strokeWidth = 2.5f
                    canvas.drawRoundRect(mockRect, 10f, 10f, strokePaint)

                    val icon = appPanel.appInfo?.icon
                    if (icon != null) {
                        val isz = (minOf(mockW, mockH) * 0.56f).coerceIn(36f, 66f)
                        val ir = RectF(
                            mockRect.centerX() - isz / 2f,
                            mockRect.centerY() - isz / 2f,
                            mockRect.centerX() + isz / 2f,
                            mockRect.centerY() + isz / 2f
                        )
                        canvas.drawBitmap(icon, null, ir, null)
                    }

                    val badgeText = when {
                        appPanel.isSelfExited -> "已退出 · 点击重开"
                        appPanel.isParked -> "已置灰暂停"
                        else -> "运行中 #${appPanel.displayId}"
                    }
                    val badgeW = if (appPanel.isSelfExited) 172f else 136f
                    val badgeRect = RectF(thumbBox.left + 8f, thumbBox.top + 8f, thumbBox.left + badgeW, thumbBox.top + 36f)
                    fillPaint.color = if (appPanel.isSelfExited || appPanel.isParked) Color.parseColor("#64748B") else theme.accentColor
                    canvas.drawRoundRect(badgeRect, 10f, 10f, fillPaint)
                    smallPaint.color = Color.WHITE
                    canvas.drawText(badgeText, badgeRect.left + 10f, badgeRect.top + 25f, smallPaint)

                    labelPaint.color = theme.textPrimary
                    val titleStr = TextUtils.ellipsize(appPanel.title, labelPaint, rect.width() - 32f, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(titleStr, rect.left + 18f, rect.bottom - 42f, labelPaint)

                    smallPaint.color = theme.textSecondary
                    val orientStr = if (appPanel.effectiveWidthPx <= appPanel.effectiveHeightPx) "竖屏" else "横屏"
                    canvas.drawText(
                        "$orientStr ${appPanel.effectiveWidthPx}x${appPanel.effectiveHeightPx} · ${if (isSel) "长按X关闭" else ""}",
                        rect.left + 18f,
                        rect.bottom - 16f,
                        smallPaint
                    )
                }
                canvas.restore()
            }

            drawFooter(canvas, panel.widthPx, panel.heightPx, "超限暂停的应用仍保留在 Tile 轨道中置灰，LB/RB 切回即自动恢复")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 3. VR DYNAMIC SETTINGS (Back of App Launcher Card) ====================

    fun renderSettings(
        panel: VrPanel,
        supportedRefreshRates: List<Int>,
        activeHostRefreshRateHz: Int,
        showCalibrationGrid: Boolean,
        onToggleCalibrationGrid: () -> Unit,
        onSaveOpticsPreset: () -> Unit,
        onLoadOpticsPreset: () -> Unit,
        onRefreshRateChanged: () -> Unit,
        onSettingsChanged: () -> Unit,
        onImePolicyChanged: (Int) -> Unit,
        onScanCardboardQr: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            val selected = selectedIndexByPanel[panel.id] ?: 0
            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f

            data class SettingRow(val title: String, val value: String, val onDec: () -> Unit, val onInc: () -> Unit)

            if (settingsOpticsSubmenuOpen) {
                // ===== OPTICS & VR HEADSET CALIBRATION SUBMENU =====
                drawHeader(canvas, panel.widthPx, "光学与 VR 盒子校准", "按返回键回到主设置 · 预设仅保存以下光学参数")

                val opticsRows = listOf(
                    SettingRow(
                        "光学参数来源",
                        if (prefs.useCustomOptics) "自定义手动校准" else "Cardboard 二维码",
                        { prefs.useCustomOptics = !prefs.useCustomOptics; onSettingsChanged() },
                        { prefs.useCustomOptics = !prefs.useCustomOptics; onSettingsChanged() }
                    ),
                    SettingRow(
                        "畸变校准网格图",
                        if (showCalibrationGrid) "已开启（调直网格）" else "已关闭",
                        { onToggleCalibrationGrid() },
                        { onToggleCalibrationGrid() }
                    ),
                    SettingRow(
                        "瞳距 IPD (55–75 mm)",
                        String.format("%.1f mm", prefs.opticsIpdMm),
                        { prefs.useCustomOptics = true; prefs.opticsIpdMm = prefs.opticsIpdMm - 0.5f; onSettingsChanged() },
                        { prefs.useCustomOptics = true; prefs.opticsIpdMm = prefs.opticsIpdMm + 0.5f; onSettingsChanged() }
                    ),
                    SettingRow(
                        "垂直中心偏移 (-10..+10 mm)",
                        String.format("%+.1f mm", prefs.opticsVerticalOffsetMm),
                        { prefs.opticsVerticalOffsetMm = prefs.opticsVerticalOffsetMm - 0.5f; onSettingsChanged() },
                        { prefs.opticsVerticalOffsetMm = prefs.opticsVerticalOffsetMm + 0.5f; onSettingsChanged() }
                    ),
                    SettingRow(
                        "桶形畸变 k1",
                        String.format("%.2f", prefs.opticsDistortionK1),
                        { prefs.useCustomOptics = true; prefs.opticsDistortionK1 = prefs.opticsDistortionK1 - 0.02f; onSettingsChanged() },
                        { prefs.useCustomOptics = true; prefs.opticsDistortionK1 = prefs.opticsDistortionK1 + 0.02f; onSettingsChanged() }
                    ),
                    SettingRow(
                        "桶形畸变 k2",
                        String.format("%.2f", prefs.opticsDistortionK2),
                        { prefs.useCustomOptics = true; prefs.opticsDistortionK2 = prefs.opticsDistortionK2 - 0.02f; onSettingsChanged() },
                        { prefs.useCustomOptics = true; prefs.opticsDistortionK2 = prefs.opticsDistortionK2 + 0.02f; onSettingsChanged() }
                    ),
                    SettingRow(
                        "屏镜距离 (30–65 mm)",
                        String.format("%.0f mm", prefs.opticsScreenToLensMm),
                        { prefs.useCustomOptics = true; prefs.opticsScreenToLensMm = prefs.opticsScreenToLensMm - 1.0f; onSettingsChanged() },
                        { prefs.useCustomOptics = true; prefs.opticsScreenToLensMm = prefs.opticsScreenToLensMm + 1.0f; onSettingsChanged() }
                    ),
                    SettingRow(
                        "视口缩放 (75%–100%)",
                        String.format("%.0f%%", prefs.opticsViewportScale * 100f),
                        { prefs.opticsViewportScale = prefs.opticsViewportScale - 0.02f; onSettingsChanged() },
                        { prefs.opticsViewportScale = prefs.opticsViewportScale + 0.02f; onSettingsChanged() }
                    )
                )

                canvas.save()
                canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 46f)
                var y = 124f - scrollY
                val rowH = 66f
                opticsRows.forEachIndexed { rowIdx, row ->
                    val rect = RectF(36f, y, panel.widthPx - 36f, y + rowH)
                    fillPaint.color = theme.cardBg
                    canvas.drawRoundRect(rect, 16f, 16f, fillPaint)
                    strokePaint.color = theme.dividerColor
                    strokePaint.strokeWidth = 1.5f
                    canvas.drawRoundRect(rect, 16f, 16f, strokePaint)

                    labelPaint.color = theme.textPrimary
                    canvas.drawText(row.title, rect.left + 22f, rect.centerY() + 8f, labelPaint)

                    subtitlePaint.color = theme.accentColor
                    val valW = subtitlePaint.measureText(row.value)
                    canvas.drawText(row.value, rect.right - 220f - valW, rect.centerY() + 8f, subtitlePaint)

                    val btnDec = RectF(rect.right - 196f, rect.top + 10f, rect.right - 114f, rect.bottom - 10f)
                    val decIdx = regions.size
                    regions.add(ClickableRegion("opt_dec_${row.title}", btnDec, 0, rowIdx, null, row.onDec))
                    drawStyledButton(canvas, btnDec, "-", decIdx == selected, Color.argb(235, 226, 232, 240), false)

                    val btnInc = RectF(rect.right - 102f, rect.top + 10f, rect.right - 20f, rect.bottom - 10f)
                    val incIdx = regions.size
                    regions.add(ClickableRegion("opt_inc_${row.title}", btnInc, 1, rowIdx, null, row.onInc))
                    drawStyledButton(canvas, btnInc, "+", incIdx == selected, theme.accentColor, true)

                    y += rowH + 10f
                }

                val halfW = (panel.widthPx - 84f) / 2f
                val savePresetRect = RectF(36f, y + 6f, 36f + halfW, y + 68f)
                val saveIdx = regions.size
                regions.add(ClickableRegion("save_optics_preset", savePresetRect, 0, opticsRows.size, null, onSaveOpticsPreset))
                drawStyledButton(canvas, savePresetRect, "保存为盒子预设", saveIdx == selected, theme.accentColor, true)

                val loadPresetRect = RectF(48f + halfW, y + 6f, panel.widthPx - 36f, y + 68f)
                val loadIdx = regions.size
                regions.add(ClickableRegion("load_optics_preset", loadPresetRect, 1, opticsRows.size, null, onLoadOpticsPreset))
                val loadLabel = if (prefs.hasSavedOpticsPreset) "加载盒子预设" else "加载预设（未保存）"
                drawStyledButton(canvas, loadPresetRect, loadLabel, loadIdx == selected, Color.argb(235, 226, 232, 240), false)
                y += 76f

                val qrRect = RectF(36f, y + 4f, 36f + halfW, y + 66f)
                val qrIdx = regions.size
                regions.add(ClickableRegion("scan_cardboard_qr", qrRect, 0, opticsRows.size + 1, null, onScanCardboardQr))
                drawStyledButton(canvas, qrRect, "扫描 Cardboard 二维码", qrIdx == selected, theme.accentSoftBg, false)

                val backMainRect = RectF(48f + halfW, y + 4f, panel.widthPx - 36f, y + 66f)
                val backMainIdx = regions.size
                regions.add(ClickableRegion("back_main_settings", backMainRect, 1, opticsRows.size + 1, null) {
                    settingsOpticsSubmenuOpen = false
                    resetSelection(panel.id)
                    onSettingsChanged()
                })
                drawStyledButton(canvas, backMainRect, "‹ 返回主设置", backMainIdx == selected, Color.argb(235, 226, 232, 240), false)

                canvas.restore()
                drawFooter(canvas, panel.widthPx, panel.heightPx, "盒子预设仅保存上述光学参数，不影响其他设置")
                regionsByPanel[panel.id] = regions
                return
            }

            // ===== MAIN SETTINGS PAGE =====
            drawHeader(canvas, panel.widthPx, "VRLauncher 设置（卡片背面）", "按 X 键或返回键翻转回应用桌面")

            val tiers = VrPreferences.RESOLUTION_TIERS
            val curTierIdx = tiers.indexOfFirst { it.id == prefs.resolutionTierId }.let { if (it < 0) 1 else it }
            val dpiList = VrPreferences.DPI_PRESETS
            val curDpiIdx = dpiList.indexOf(prefs.virtualDisplayDpi).let { if (it < 0) 2 else it }
            val backends = PrivilegeBackend.entries
            val curBackendIdx = backends.indexOf(prefs.privilegeBackend)

            // Available host refresh rate choices: 0 (auto highest) + each detected system mode Hz
            val hostRateChoices = listOf(0) + supportedRefreshRates.distinct().sorted()
            val curHostRateIdx = hostRateChoices.indexOf(prefs.appRefreshRateHz).let { if (it < 0) 0 else it }
            val hostRateLabel = if (prefs.appRefreshRateHz <= 0) {
                "自动最高 (${activeHostRefreshRateHz} Hz)"
            } else {
                "锁定 ${prefs.appRefreshRateHz} Hz"
            }

            val vdFpsChoices = VrPreferences.buildVirtualDisplayFpsOptions(supportedRefreshRates)
            val curVdFpsIdx = vdFpsChoices.indexOf(prefs.virtualDisplayRefreshRateHz).let { if (it < 0) 0 else it }
            val vdFpsLabel = if (prefs.virtualDisplayRefreshRateHz <= 0) {
                "跟随主屏 (${activeHostRefreshRateHz} Hz)"
            } else {
                "${prefs.virtualDisplayRefreshRateHz} Hz"
            }

            val rows = listOf(
                SettingRow(
                    "本应用刷新率锁定",
                    hostRateLabel,
                    {
                        prefs.appRefreshRateHz = hostRateChoices[(curHostRateIdx - 1 + hostRateChoices.size) % hostRateChoices.size]
                        onRefreshRateChanged()
                    },
                    {
                        prefs.appRefreshRateHz = hostRateChoices[(curHostRateIdx + 1) % hostRateChoices.size]
                        onRefreshRateChanged()
                    }
                ),
                SettingRow(
                    "顶栏显示实时帧率",
                    if (prefs.showFpsInTopBar) "已开启（本应用 + 聚焦应用）" else "已关闭",
                    { prefs.showFpsInTopBar = !prefs.showFpsInTopBar; onSettingsChanged() },
                    { prefs.showFpsInTopBar = !prefs.showFpsInTopBar; onSettingsChanged() }
                ),
                SettingRow(
                    "屏幕跟随模式",
                    prefs.headFollowMode.shortLabel,
                    { prefs.headFollowMode = prefs.headFollowMode.next(); onSettingsChanged() },
                    { prefs.headFollowMode = prefs.headFollowMode.next(); onSettingsChanged() }
                ),
                SettingRow(
                    "应用默认分辨率",
                    prefs.currentResolutionTier.label,
                    { prefs.resolutionTierId = tiers[(curTierIdx - 1 + tiers.size) % tiers.size].id; onSettingsChanged() },
                    { prefs.resolutionTierId = tiers[(curTierIdx + 1) % tiers.size].id; onSettingsChanged() }
                ),
                SettingRow(
                    "应用默认 DPI",
                    "${prefs.virtualDisplayDpi} dpi",
                    { prefs.virtualDisplayDpi = dpiList[(curDpiIdx - 1 + dpiList.size) % dpiList.size]; onSettingsChanged() },
                    { prefs.virtualDisplayDpi = dpiList[(curDpiIdx + 1) % dpiList.size]; onSettingsChanged() }
                ),
                SettingRow(
                    "应用默认帧率",
                    vdFpsLabel,
                    {
                        prefs.virtualDisplayRefreshRateHz = vdFpsChoices[(curVdFpsIdx - 1 + vdFpsChoices.size) % vdFpsChoices.size]
                        onSettingsChanged()
                    },
                    {
                        prefs.virtualDisplayRefreshRateHz = vdFpsChoices[(curVdFpsIdx + 1) % vdFpsChoices.size]
                        onSettingsChanged()
                    }
                ),
                SettingRow(
                    "系统输入法策略",
                    if (prefs.imeDisplayPolicy == 0) "应用内显示" else "隐藏系统输入法",
                    {
                        prefs.imeDisplayPolicy = if (prefs.imeDisplayPolicy == 0) 2 else 0
                        onImePolicyChanged(prefs.imeDisplayPolicy)
                        onSettingsChanged()
                    },
                    {
                        prefs.imeDisplayPolicy = if (prefs.imeDisplayPolicy == 0) 2 else 0
                        onImePolicyChanged(prefs.imeDisplayPolicy)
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
                    "主题强调色",
                    theme.accentLabel,
                    {
                        if (prefs.useDynamicColor) {
                            prefs.useDynamicColor = false
                            prefs.customAccentIndex = VrPreferences.CUSTOM_ACCENTS.lastIndex
                        } else if (prefs.customAccentIndex == 0) {
                            prefs.useDynamicColor = true
                        } else {
                            prefs.customAccentIndex = prefs.customAccentIndex - 1
                        }
                        onSettingsChanged()
                    },
                    {
                        if (prefs.useDynamicColor) {
                            prefs.useDynamicColor = false
                            prefs.customAccentIndex = 0
                        } else if (prefs.customAccentIndex >= VrPreferences.CUSTOM_ACCENTS.lastIndex) {
                            prefs.useDynamicColor = true
                        } else {
                            prefs.customAccentIndex = prefs.customAccentIndex + 1
                        }
                        onSettingsChanged()
                    }
                ),
                SettingRow(
                    "同时渲染应用数量上限",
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
                    "提权后端偏好",
                    prefs.privilegeBackend.label,
                    { prefs.privilegeBackend = backends[(curBackendIdx - 1 + backends.size) % backends.size]; onSettingsChanged() },
                    { prefs.privilegeBackend = backends[(curBackendIdx + 1) % backends.size]; onSettingsChanged() }
                )
            )

            canvas.save()
            canvas.clipRect(0f, 112f, panel.widthPx.toFloat(), panel.heightPx - 46f)
            var y = 124f - scrollY
            val rowH = 68f

            // Row 0: Prominent Optics Calibration Submenu entry
            val optRect = RectF(36f, y, panel.widthPx - 36f, y + rowH)
            val optEntryIdx = regions.size
            val optSummary = if (prefs.useCustomOptics) {
                String.format("自定义 · IPD %.1fmm · 缩放 %.0f%%", prefs.opticsIpdMm, prefs.opticsViewportScale * 100f)
            } else {
                "Cardboard 二维码 / 手动微调与预设"
            }
            regions.add(ClickableRegion("open_optics_submenu", optRect, 0, 0, null) {
                settingsOpticsSubmenuOpen = true
                resetSelection(panel.id)
                onSettingsChanged()
            })
            val isOptSel = optEntryIdx == selected
            fillPaint.color = if (isOptSel) theme.accentColor else theme.accentSoftBg
            canvas.drawRoundRect(optRect, 18f, 18f, fillPaint)
            strokePaint.color = if (isOptSel) Color.WHITE else theme.accentColor
            strokePaint.strokeWidth = if (isOptSel) 4f else 2f
            canvas.drawRoundRect(optRect, 18f, 18f, strokePaint)

            labelPaint.color = if (isOptSel) Color.WHITE else theme.accentColor
            canvas.drawText("光学与 VR 盒子校准（IPD / 畸变 / 预设）", optRect.left + 24f, optRect.centerY() + 8f, labelPaint)
            subtitlePaint.color = if (isOptSel) Color.argb(235, 255, 255, 255) else theme.textSecondary
            val sumText = "$optSummary  ▸"
            val sumW = subtitlePaint.measureText(sumText)
            canvas.drawText(sumText, optRect.right - 24f - sumW, optRect.centerY() + 8f, subtitlePaint)
            y += rowH + 12f

            // Remaining frequent settings rows (row index shifted by +1)
            rows.forEachIndexed { idx, row ->
                val rowIdx = idx + 1
                val rect = RectF(36f, y, panel.widthPx - 36f, y + rowH)
                fillPaint.color = theme.cardBg
                canvas.drawRoundRect(rect, 16f, 16f, fillPaint)
                strokePaint.color = theme.dividerColor
                strokePaint.strokeWidth = 1.5f
                canvas.drawRoundRect(rect, 16f, 16f, strokePaint)

                labelPaint.color = theme.textPrimary
                canvas.drawText(row.title, rect.left + 22f, rect.centerY() + 8f, labelPaint)

                subtitlePaint.color = theme.accentColor
                val valW = subtitlePaint.measureText(row.value)
                canvas.drawText(row.value, rect.right - 220f - valW, rect.centerY() + 8f, subtitlePaint)

                val btnDec = RectF(rect.right - 196f, rect.top + 10f, rect.right - 114f, rect.bottom - 10f)
                val decIdx = regions.size
                regions.add(ClickableRegion("dec_${row.title}", btnDec, 0, rowIdx, null, row.onDec))
                drawStyledButton(canvas, btnDec, "-", decIdx == selected, Color.argb(235, 226, 232, 240), false)

                val btnInc = RectF(rect.right - 102f, rect.top + 10f, rect.right - 20f, rect.bottom - 10f)
                val incIdx = regions.size
                regions.add(ClickableRegion("inc_${row.title}", btnInc, 1, rowIdx, null, row.onInc))
                drawStyledButton(canvas, btnInc, "+", incIdx == selected, theme.accentColor, true)

                y += rowH + 10f
            }
            canvas.restore()

            drawFooter(canvas, panel.widthPx, panel.heightPx, "右摇杆上下滚动 · 长按桌面图标可进入 2D 设置")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 4. NOTIFICATION & CONTROL CENTER (Left: Notifications, Right: Volume Slider + Quick Toggles) ====================

    fun renderControlCenter(
        panel: VrPanel,
        notifications: List<VrNotificationItem>,
        wifiOn: Boolean,
        btOn: Boolean,
        vpnOn: Boolean,
        volumePct: Int,
        onToggleWifi: () -> Unit,
        onToggleBluetooth: () -> Unit,
        onVolumeStep: (Int) -> Unit,
        onToggleKeyboard: () -> Unit,
        onExitVr: () -> Unit,
        onOpenNotification: (VrNotificationItem) -> Unit,
        onDismissNotification: (String) -> Unit,
        onClearAllNotifications: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            val confirmKey = if (prefs.xboxABackBConfirm) "B" else "A"
            drawHeader(
                canvas,
                panel.widthPx,
                "通知与控制中心",
                if (vpnOn) "VPN 已连接  |  $confirmKey 打开通知 · X 删除通知" else "左侧通知（$confirmKey 打开 · X 删除） · 右侧音量与开关"
            )

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val pad = 28f
            val splitX = 688f

            // Subtle vertical divider between Left (Notifications) and Right (Quick Controls)
            fillPaint.color = theme.dividerColor
            canvas.drawRect(splitX, 122f, splitX + 2f, panel.heightPx - 58f, fillPaint)

            // ---------- LEFT COLUMN: NOTIFICATIONS (col = 0) ----------
            val leftRight = splitX - 22f
            titlePaint.color = theme.textPrimary
            titlePaint.textSize = 26f
            canvas.drawText("通知 (${notifications.size})", pad, 158f, titlePaint)
            titlePaint.textSize = 38f

            val clearRect = RectF(leftRight - 150f, 126f, leftRight, 168f)
            val clearIdx = regions.size
            regions.add(ClickableRegion("clear_all_notif", clearRect, 0, 0, null, onClearAllNotifications))
            drawStyledButton(canvas, clearRect, "全部清除", clearIdx == selected, theme.cardBg, false)

            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f
            canvas.save()
            canvas.clipRect(0f, 180f, splitX - 6f, panel.heightPx - 50f)
            var ny = 188f - scrollY
            if (notifications.isEmpty()) {
                smallPaint.color = theme.textSecondary
                canvas.drawText("暂无系统通知", pad + 6f, ny + 44f, smallPaint)
                canvas.drawText("请确认已在引导页授予通知读取权限", pad + 6f, ny + 76f, smallPaint)
            } else {
                notifications.forEachIndexed { nIdx, n ->
                    val rect = RectF(pad, ny, leftRight, ny + 88f)
                    val regIdx = regions.size
                    regions.add(ClickableRegion("notif_${n.key}", rect, 0, 1 + nIdx, n) {
                        onOpenNotification(n)
                    })

                    fillPaint.color = if (regIdx == selected) theme.accentSoftBg else theme.cardBg
                    canvas.drawRoundRect(rect, 18f, 18f, fillPaint)
                    strokePaint.color = if (regIdx == selected) theme.accentColor else theme.dividerColor
                    strokePaint.strokeWidth = if (regIdx == selected) 4f else 1.5f
                    canvas.drawRoundRect(rect, 18f, 18f, strokePaint)

                    fillPaint.color = theme.accentColor
                    canvas.drawCircle(rect.left + 24f, rect.centerY(), 7.5f, fillPaint)

                    labelPaint.color = theme.textPrimary
                    smallPaint.color = theme.textSecondary
                    val titleText = TextUtils.ellipsize("${n.appName} · ${n.title}", labelPaint, rect.width() - 56f, TextUtils.TruncateAt.END).toString()
                    val bodyText = TextUtils.ellipsize(n.text, smallPaint, rect.width() - 56f, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(titleText, rect.left + 44f, rect.top + 35f, labelPaint)
                    canvas.drawText(bodyText, rect.left + 44f, rect.top + 68f, smallPaint)
                    ny += 100f
                }
            }
            canvas.restore()

            // ---------- RIGHT COLUMN: VOLUME SLIDER + 2x2 QUICK SETTINGS TILES (col = 1..2) ----------
            val rightLeft = splitX + 24f
            val rightRight = panel.widthPx - pad

            // 1. Sleek Interactive Volume Slider Card (row = 0, col = 1)
            val sliderCard = RectF(rightLeft, 126f, rightRight, 248f)
            val sliderIdx = regions.size
            regions.add(ClickableRegion("volume_slider", sliderCard, 1, 0, null) {
                onVolumeStep(10)
            })
            val sliderSel = sliderIdx == selected
            fillPaint.color = if (sliderSel) theme.accentSoftBg else theme.cardBg
            canvas.drawRoundRect(sliderCard, 22f, 22f, fillPaint)
            strokePaint.color = if (sliderSel) theme.accentColor else theme.dividerColor
            strokePaint.strokeWidth = if (sliderSel) 4.5f else 1.8f
            canvas.drawRoundRect(sliderCard, 22f, 22f, strokePaint)

            drawVolumeIcon(canvas, sliderCard.left + 32f, sliderCard.top + 36f, 14f, theme.accentColor, volumePct > 50)
            labelPaint.color = theme.textPrimary
            canvas.drawText("媒体音量", sliderCard.left + 58f, sliderCard.top + 44f, labelPaint)

            val pctLabel = "$volumePct%"
            labelPaint.color = theme.accentColor
            canvas.drawText(pctLabel, sliderCard.right - labelPaint.measureText(pctLabel) - 24f, sliderCard.top + 44f, labelPaint)

            // Slider track & thumb
            val trackLeft = sliderCard.left + 26f
            val trackRight = sliderCard.right - 26f
            val trackY = sliderCard.bottom - 38f
            val trackH = 14f
            val frac = (volumePct.coerceIn(0, 100) / 100f)
            val fillRight = trackLeft + (trackRight - trackLeft) * frac

            fillPaint.color = Color.argb(180, 203, 213, 225)
            canvas.drawRoundRect(RectF(trackLeft, trackY - trackH / 2f, trackRight, trackY + trackH / 2f), 7f, 7f, fillPaint)
            fillPaint.color = theme.accentColor
            canvas.drawRoundRect(RectF(trackLeft, trackY - trackH / 2f, fillRight.coerceAtLeast(trackLeft + 14f), trackY + trackH / 2f), 7f, 7f, fillPaint)

            // Thumb circle
            fillPaint.color = Color.WHITE
            canvas.drawCircle(fillRight, trackY, 15f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 4f
            canvas.drawCircle(fillRight, trackY, 15f, strokePaint)

            if (sliderSel) {
                smallPaint.color = theme.accentColor
                val hint = "◀ ▶ 滑动调节"
                canvas.drawText(hint, sliderCard.centerX() - smallPaint.measureText(hint) / 2f, sliderCard.top + 42f, smallPaint)
            }

            // 2. 2x2 Android Quick Settings Vector Tiles (rows 1..2, cols 1..2)
            data class QsTile(val iconKind: String, val label: String, val sub: String, val active: Boolean, val danger: Boolean, val action: () -> Unit)
            val tiles = listOf(
                QsTile("wifi", "Wi-Fi", if (wifiOn) "已开启" else "已关闭", wifiOn, false, onToggleWifi),
                QsTile("bt", "蓝牙", if (btOn) "已开启" else "已关闭", btOn, false, onToggleBluetooth),
                QsTile("keyboard", "软键盘", "呼出/收起", false, false, onToggleKeyboard),
                QsTile("exit", "退出 VR", "保留后台应用", false, true, onExitVr)
            )

            val tileGap = 16f
            val tileW = (rightRight - rightLeft - tileGap) / 2f
            val tileH = 152f
            val tileStartY = 268f

            tiles.forEachIndexed { idx, tile ->
                val tr = idx / 2
                val tc = idx % 2
                val rect = RectF(
                    rightLeft + tc * (tileW + tileGap),
                    tileStartY + tr * (tileH + tileGap),
                    rightLeft + tc * (tileW + tileGap) + tileW,
                    tileStartY + tr * (tileH + tileGap) + tileH
                )
                val regIdx = regions.size
                regions.add(ClickableRegion("toggle_$idx", rect, 1 + tc, 1 + tr, null, tile.action))

                val isSel = regIdx == selected
                val light = tile.active || tile.danger
                fillPaint.color = when {
                    tile.danger -> theme.dangerColor
                    tile.active -> theme.accentColor
                    else -> theme.cardBg
                }
                canvas.drawRoundRect(rect, 24f, 24f, fillPaint)
                strokePaint.color = if (isSel) (if (light) Color.WHITE else theme.accentColor) else theme.dividerColor
                strokePaint.strokeWidth = if (isSel) 5f else 1.8f
                canvas.drawRoundRect(rect, 24f, 24f, strokePaint)

                val iconCx = rect.left + 44f
                val iconCy = rect.top + 48f
                fillPaint.color = if (light) Color.argb(55, 255, 255, 255) else theme.accentSoftBg
                canvas.drawCircle(iconCx, iconCy, 26f, fillPaint)
                val iconCol = if (light) Color.WHITE else theme.accentColor
                when (tile.iconKind) {
                    "wifi" -> drawWifiIcon(canvas, iconCx, iconCy + 6f, 15f, iconCol, true)
                    "bt" -> drawBluetoothIcon(canvas, iconCx, iconCy, 14f, iconCol)
                    "keyboard" -> drawKeyboardIcon(canvas, iconCx, iconCy, 15f, iconCol)
                    "exit" -> drawExitIcon(canvas, iconCx, iconCy, 14f, iconCol)
                }

                labelPaint.color = if (light) Color.WHITE else theme.textPrimary
                canvas.drawText(tile.label, rect.left + 22f, rect.bottom - 44f, labelPaint)
                smallPaint.color = if (light) Color.argb(215, 255, 255, 255) else theme.textSecondary
                canvas.drawText(tile.sub, rect.left + 22f, rect.bottom - 18f, smallPaint)
            }

            drawFooter(canvas, panel.widthPx, panel.heightPx, "聚焦音量滑条时用十字键左右调节音量；按住 LT 也可随时调音量与亮度")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 5. PERSISTENT TOP STATUS BAR ====================

    fun renderTopStatusBar(
        panel: VrPanel,
        timeStr: String,
        batteryPct: Int,
        wifiOn: Boolean,
        btOn: Boolean,
        vpnOn: Boolean,
        gamepadGrabbed: Boolean,
        gamepadHandover: Boolean = false,
        activeApps: Int,
        maxApps: Int,
        showFps: Boolean = false,
        vrFps: Int = 0,
        focusedAppFps: Int = -1
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val rect = RectF(8f, 8f, panel.widthPx - 8f, panel.heightPx - 8f)
            fillPaint.color = theme.hudBarBg
            canvas.drawRoundRect(rect, 46f, 46f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 3f
            canvas.drawRoundRect(rect, 46f, 46f, strokePaint)

            val cy = rect.centerY()

            titlePaint.color = theme.textPrimary
            titlePaint.textSize = 36f
            canvas.drawText(timeStr, 42f, cy + 13f, titlePaint)
            titlePaint.textSize = 38f

            val appPill = RectF(172f, cy - 22f, 304f, cy + 22f)
            fillPaint.color = theme.accentSoftBg
            canvas.drawRoundRect(appPill, 22f, 22f, fillPaint)
            drawWindowStackIcon(canvas, appPill.left + 26f, cy, 12f, theme.accentColor)
            labelPaint.color = theme.accentColor
            canvas.drawText("$activeApps/$maxApps", appPill.left + 50f, cy + 8f, labelPaint)

            val padPill = if (showFps) {
                RectF(320f, cy - 22f, 514f, cy + 22f)
            } else {
                RectF(rect.centerX() - 108f, cy - 22f, rect.centerX() + 108f, cy + 22f)
            }
            fillPaint.color = when {
                gamepadHandover -> Color.argb(225, 224, 231, 255)
                gamepadGrabbed -> theme.accentSoftBg
                else -> Color.argb(200, 226, 232, 240)
            }
            canvas.drawRoundRect(padPill, 22f, 22f, fillPaint)
            val padColor = if (gamepadHandover || gamepadGrabbed) theme.accentColor else theme.textSecondary
            drawGamepadIcon(canvas, padPill.left + 30f, cy, 15f, padColor)
            fillPaint.color = when {
                gamepadHandover -> Color.parseColor("#6366F1")
                gamepadGrabbed -> Color.parseColor("#22C55E")
                else -> Color.parseColor("#F59E0B")
            }
            canvas.drawCircle(padPill.left + 60f, cy, 6f, fillPaint)
            smallPaint.color = theme.textPrimary
            val padText = when {
                gamepadHandover -> "手柄已移交"
                gamepadGrabbed -> "手柄独占"
                else -> "手柄常规"
            }
            canvas.drawText(padText, padPill.left + 76f, cy + 7f, smallPaint)

            if (showFps) {
                val fpsLabel = if (focusedAppFps >= 0) {
                    "VR ${vrFps}fps · 应用 ${focusedAppFps}fps"
                } else {
                    "VR ${vrFps}fps · 桌面"
                }
                val textW = badgeTextPaint.measureText(fpsLabel)
                val pillW = (textW + 46f).coerceIn(190f, 330f)
                val fpsPill = RectF(528f, cy - 22f, 528f + pillW, cy + 22f)
                fillPaint.color = Color.argb(220, 15, 23, 42)
                canvas.drawRoundRect(fpsPill, 22f, 22f, fillPaint)
                strokePaint.color = theme.accentColor
                strokePaint.strokeWidth = 2f
                canvas.drawRoundRect(fpsPill, 22f, 22f, strokePaint)

                fillPaint.color = when {
                    vrFps >= 85 -> Color.parseColor("#22C55E")
                    vrFps >= 55 -> Color.parseColor("#38BDF8")
                    else -> Color.parseColor("#F59E0B")
                }
                canvas.drawCircle(fpsPill.left + 18f, cy, 5.5f, fillPaint)
                badgeTextPaint.color = Color.WHITE
                canvas.drawText(fpsLabel, fpsPill.left + 32f, cy + 6.5f, badgeTextPaint)
            }

            var cursorRight = rect.right - 38f

            val pctText = "$batteryPct%"
            labelPaint.color = theme.textPrimary
            val pctW = labelPaint.measureText(pctText)
            canvas.drawText(pctText, cursorRight - pctW, cy + 8f, labelPaint)
            cursorRight -= pctW + 14f

            drawBatteryIcon(canvas, cursorRight - 36f, cy, batteryPct, theme.textPrimary, theme.accentColor)
            cursorRight -= 66f

            drawBluetoothIcon(
                canvas,
                cursorRight,
                cy,
                15f,
                if (btOn) theme.accentColor else Color.argb(95, 100, 116, 139)
            )
            cursorRight -= 48f

            drawWifiIcon(
                canvas,
                cursorRight,
                cy + 8f,
                18f,
                if (wifiOn) theme.accentColor else Color.argb(95, 100, 116, 139),
                wifiOn
            )
            cursorRight -= 54f

            if (vpnOn) {
                val vpnPill = RectF(cursorRight - 72f, cy - 18f, cursorRight + 10f, cy + 18f)
                fillPaint.color = theme.accentColor
                canvas.drawRoundRect(vpnPill, 18f, 18f, fillPaint)
                drawVpnKeyIcon(canvas, vpnPill.left + 20f, cy, 9f, Color.WHITE)
                badgeTextPaint.color = Color.WHITE
                canvas.drawText("VPN", vpnPill.left + 35f, cy + 6f, badgeTextPaint)
            } else {
                drawVpnKeyIcon(canvas, cursorRight - 8f, cy, 10f, Color.argb(75, 100, 116, 139))
            }
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 6. PERSISTENT BOTTOM GAMEPAD HINT BAR ====================

    fun renderBottomHintBar(panel: VrPanel, chips: List<HintChip>) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val rect = RectF(8f, 8f, panel.widthPx - 8f, panel.heightPx - 8f)
            fillPaint.color = theme.hudBarBg
            canvas.drawRoundRect(rect, 40f, 40f, fillPaint)
            strokePaint.color = theme.dividerColor
            strokePaint.strokeWidth = 2.5f
            canvas.drawRoundRect(rect, 40f, 40f, strokePaint)

            if (chips.isEmpty()) return

            val chipGap = 22f
            val badgeHeight = 38f
            val widths = chips.map { chip ->
                val isCircle = chip.badge.length == 1 && chip.badge[0] in setOf('A', 'B', 'X', 'Y')
                val bw = if (isCircle) badgeHeight else (badgeTextPaint.measureText(chip.badge) + 22f).coerceAtLeast(48f)
                val lw = smallPaint.measureText(chip.label)
                Triple(bw, lw, bw + 8f + lw)
            }
            val totalW = widths.sumOf { it.third.toDouble() }.toFloat() + chipGap * (chips.size - 1)
            var x = (panel.widthPx - totalW) / 2f
            val cy = rect.centerY()

            chips.forEachIndexed { idx, chip ->
                val (bw, _, fullW) = widths[idx]
                drawXboxButtonBadge(canvas, x, cy, bw, badgeHeight, chip.badge)
                smallPaint.color = theme.textPrimary
                canvas.drawText(chip.label, x + bw + 8f, cy + 7f, smallPaint)
                x += fullW + chipGap
            }
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 6B. FLOATING 3D VR TOAST BANNER ====================

    fun renderToastBanner(
        panel: VrPanel,
        appLabel: String?,
        text: String,
        isCustomFallback: Boolean,
        alpha: Float
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val clampedAlpha = alpha.coerceIn(0f, 1f)
            if (clampedAlpha <= 0.01f || text.isBlank()) return

            val aInt = (clampedAlpha * 255f).toInt().coerceIn(0, 255)
            val padX = 24f
            val padY = 14f

            // Measure content to size the floating pill dynamically (centered)
            val tagText = appLabel?.take(14)?.takeIf { it.isNotBlank() }
            val tagPadH = 18f
            val tagW = if (tagText != null) (smallPaint.measureText(tagText) + tagPadH * 2f) else 0f
            val tagGap = if (tagText != null) 18f else 0f

            val maxBodyWidth = (panel.widthPx - 96f - tagW - tagGap).coerceAtLeast(320f)
            val lines = wrapTextLines(text, labelPaint, maxBodyWidth, maxLines = 2)
            val textW = lines.maxOfOrNull { labelPaint.measureText(it) } ?: 0f

            val contentW = tagW + tagGap + textW
            val pillW = (padX * 2f + contentW).coerceIn(180f, panel.widthPx - 24f)
            val pillH = if (lines.size > 1) 118f else 88f
            val left = (panel.widthPx - pillW) / 2f
            val top = (panel.heightPx - pillH) / 2f
            val rect = RectF(left, top, left + pillW, top + pillH)

            // Background capsule with alpha fade
            fillPaint.color = Color.argb(
                ((Color.alpha(theme.hudBarBg) * clampedAlpha).toInt()).coerceIn(0, 245),
                Color.red(theme.hudBarBg),
                Color.green(theme.hudBarBg),
                Color.blue(theme.hudBarBg)
            )
            canvas.drawRoundRect(rect, pillH * 0.48f, pillH * 0.48f, fillPaint)

            // Accent / amber border
            val borderBase = if (isCustomFallback) 0xFFFFB74D.toInt() else theme.accentColor
            strokePaint.color = Color.argb(
                (aInt * 0.85f).toInt().coerceIn(0, 255),
                Color.red(borderBase),
                Color.green(borderBase),
                Color.blue(borderBase)
            )
            strokePaint.strokeWidth = 3f
            canvas.drawRoundRect(rect, pillH * 0.48f, pillH * 0.48f, strokePaint)

            val cy = rect.centerY()
            var curX = rect.centerX() - contentW / 2f

            // Optional source App pill badge
            if (tagText != null) {
                val badgeH = 44f
                val badgeRect = RectF(curX, cy - badgeH / 2f, curX + tagW, cy + badgeH / 2f)
                fillPaint.color = Color.argb(
                    (aInt * 0.90f).toInt().coerceIn(0, 255),
                    Color.red(borderBase),
                    Color.green(borderBase),
                    Color.blue(borderBase)
                )
                canvas.drawRoundRect(badgeRect, 22f, 22f, fillPaint)

                smallPaint.color = Color.argb(aInt, 16, 20, 28)
                val tw = smallPaint.measureText(tagText)
                canvas.drawText(tagText, badgeRect.centerX() - tw / 2f, cy + 8f, smallPaint)
                curX += tagW + tagGap
            }

            // Toast body text (1 or 2 centered lines)
            labelPaint.color = Color.argb(
                aInt,
                Color.red(theme.textPrimary),
                Color.green(theme.textPrimary),
                Color.blue(theme.textPrimary)
            )
            if (lines.size == 1) {
                val tx = if (tagText == null) rect.centerX() - labelPaint.measureText(lines[0]) / 2f else curX
                canvas.drawText(lines[0], tx, cy + 9f, labelPaint)
            } else {
                val tx0 = if (tagText == null) rect.centerX() - labelPaint.measureText(lines[0]) / 2f else curX
                val tx1 = if (tagText == null) rect.centerX() - labelPaint.measureText(lines[1]) / 2f else curX
                canvas.drawText(lines[0], tx0, cy - 8f, labelPaint)
                canvas.drawText(lines[1], tx1, cy + 28f, labelPaint)
            }
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    private fun wrapTextLines(
        text: String,
        paint: Paint,
        maxWidth: Float,
        maxLines: Int
    ): List<String> {
        val cleaned = text.replace('\n', ' ').replace('\r', ' ').trim()
        if (cleaned.isEmpty()) return emptyList()
        if (paint.measureText(cleaned) <= maxWidth) return listOf(cleaned)

        val result = mutableListOf<String>()
        var start = 0
        while (start < cleaned.length && result.size < maxLines) {
            val isLast = result.size == maxLines - 1
            val count = paint.breakText(cleaned, start, cleaned.length, true, maxWidth, null)
            if (count <= 0) break
            val end = (start + count).coerceAtMost(cleaned.length)
            if (isLast && end < cleaned.length) {
                val slice = cleaned.substring(start, (end - 1).coerceAtLeast(start)) + "…"
                result.add(slice)
            } else {
                result.add(cleaned.substring(start, end))
            }
            start = end
        }
        return result
    }

    // ==================== 6C. REAL-TIME HUD PROGRESS METER (VOLUME / BRIGHTNESS) ====================

    fun renderHudMeter(
        panel: VrPanel,
        kind: String,
        pct: Int,
        alpha: Float
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val clampedAlpha = alpha.coerceIn(0f, 1f)
            if (clampedAlpha <= 0.01f) return

            val aInt = (clampedAlpha * 255f).toInt().coerceIn(0, 255)
            val isBright = kind == "brightness"
            val accent = if (isBright) 0xFFFFB74D.toInt() else theme.accentColor

            val rect = RectF(16f, 12f, panel.widthPx - 16f, panel.heightPx - 12f)
            fillPaint.color = Color.argb(
                ((Color.alpha(theme.hudBarBg) * clampedAlpha).toInt()).coerceIn(0, 245),
                Color.red(theme.hudBarBg),
                Color.green(theme.hudBarBg),
                Color.blue(theme.hudBarBg)
            )
            canvas.drawRoundRect(rect, 44f, 44f, fillPaint)

            strokePaint.color = Color.argb(
                (aInt * 0.85f).toInt().coerceIn(0, 255),
                Color.red(accent),
                Color.green(accent),
                Color.blue(accent)
            )
            strokePaint.strokeWidth = 3f
            canvas.drawRoundRect(rect, 44f, 44f, strokePaint)

            val cy = rect.centerY()
            val iconCol = Color.argb(aInt, Color.red(accent), Color.green(accent), Color.blue(accent))

            // Left icon (Sun for brightness, Speaker for volume)
            if (isBright) {
                val ix = rect.left + 50f
                fillPaint.color = iconCol
                canvas.drawCircle(ix, cy, 10f, fillPaint)
                strokePaint.color = iconCol
                strokePaint.strokeWidth = 3f
                for (k in 0 until 8) {
                    val ang = k * (PI / 4.0)
                    val x1 = ix + (14.5 * cos(ang)).toFloat()
                    val y1 = cy + (14.5 * sin(ang)).toFloat()
                    val x2 = ix + (20.0 * cos(ang)).toFloat()
                    val y2 = cy + (20.0 * sin(ang)).toFloat()
                    canvas.drawLine(x1, y1, x2, y2, strokePaint)
                }
            } else {
                drawVolumeIcon(canvas, rect.left + 44f, cy, 15f, iconCol, pct > 50)
            }

            // Label
            labelPaint.color = Color.argb(
                aInt,
                Color.red(theme.textPrimary),
                Color.green(theme.textPrimary),
                Color.blue(theme.textPrimary)
            )
            val title = if (isBright) "亮度" else "音量"
            canvas.drawText(title, rect.left + 84f, cy + 9f, labelPaint)

            // Progress track & filled bar
            val trackLeft = rect.left + 158f
            val trackRight = rect.right - 108f
            val trackH = 18f
            val trackRect = RectF(trackLeft, cy - trackH / 2f, trackRight, cy + trackH / 2f)
            fillPaint.color = Color.argb((aInt * 0.35f).toInt(), 148, 163, 184)
            canvas.drawRoundRect(trackRect, 9f, 9f, fillPaint)

            val frac = (pct.coerceIn(0, 100) / 100f)
            val fillRight = (trackLeft + (trackRight - trackLeft) * frac).coerceAtLeast(trackLeft + if (pct > 0) 14f else 0f)
            if (pct > 0) {
                fillPaint.color = iconCol
                canvas.drawRoundRect(RectF(trackLeft, cy - trackH / 2f, fillRight, cy + trackH / 2f), 9f, 9f, fillPaint)
                fillPaint.color = Color.argb(aInt, 255, 255, 255)
                canvas.drawCircle(fillRight, cy, 12f, fillPaint)
            }

            // Right percentage text
            val pctStr = "$pct%"
            labelPaint.color = iconCol
            val pw = labelPaint.measureText(pctStr)
            canvas.drawText(pctStr, rect.right - 28f - pw, cy + 9f, labelPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 7. WIDE LT RADIAL WHEEL + LEFT D-PAD WING + RIGHT ABXY WING ====================

    fun renderRadialWheel(
        panel: VrPanel,
        selectedIndex: Int,
        fav1Label: String,
        fav2Label: String,
        followModeShortLabel: String
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val cx = panel.widthPx / 2f // 840
            val cy = panel.heightPx / 2f // 420
            val outerR = 392f
            val innerR = 136f

            // ----- LEFT WING: LT + D-Pad Cross Layout (视距 / 缩放) -----
            val leftCard = RectF(24f, cy - 210f, 384f, cy + 210f)
            fillPaint.color = Color.argb(232, 245, 248, 255)
            canvas.drawRoundRect(leftCard, 32f, 32f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 3.5f
            canvas.drawRoundRect(leftCard, 32f, 32f, strokePaint)

            labelPaint.color = theme.accentColor
            val leftTitle = "LT + 十字键"
            canvas.drawText(leftTitle, leftCard.centerX() - labelPaint.measureText(leftTitle) / 2f, leftCard.top + 48f, labelPaint)

            // Crosshair visual in center of left wing
            val lcx = leftCard.centerX()
            val lcy = leftCard.centerY() + 20f
            fillPaint.color = Color.parseColor("#334155")
            canvas.drawRoundRect(RectF(lcx - 18f, lcy - 54f, lcx + 18f, lcy + 54f), 8f, 8f, fillPaint)
            canvas.drawRoundRect(RectF(lcx - 54f, lcy - 18f, lcx + 54f, lcy + 18f), 8f, 8f, fillPaint)
            // Arrows on D-Pad
            labelPaint.color = theme.textPrimary
            drawCenteredText(canvas, "▲ 视距拉近", lcx, lcy - 82f, labelPaint)
            drawCenteredText(canvas, "▼ 视距拉远", lcx, lcy + 98f, labelPaint)
            smallPaint.color = theme.textPrimary
            drawCenteredText(canvas, "◀ 缩小", lcx - 108f, lcy + 7f, smallPaint)
            drawCenteredText(canvas, "放大 ▶", lcx + 108f, lcy + 7f, smallPaint)

            // ----- RIGHT WING: LT + ABXY Diamond Layout (亮度 / 音量) -----
            val rightCard = RectF(panel.widthPx - 384f, cy - 210f, panel.widthPx - 24f, cy + 210f)
            fillPaint.color = Color.argb(232, 245, 248, 255)
            canvas.drawRoundRect(rightCard, 32f, 32f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 3.5f
            canvas.drawRoundRect(rightCard, 32f, 32f, strokePaint)

            labelPaint.color = theme.accentColor
            val rightTitle = "LT + ABXY"
            canvas.drawText(rightTitle, rightCard.centerX() - labelPaint.measureText(rightTitle) / 2f, rightCard.top + 48f, labelPaint)

            val rcx = rightCard.centerX()
            val rcy = rightCard.centerY() + 20f
            // Top = Y (Brightness +)
            drawXboxButtonBadge(canvas, rcx - 22f, rcy - 78f, 44f, 44f, "Y")
            labelPaint.color = theme.textPrimary
            drawCenteredText(canvas, "亮度 +", rcx, rcy - 114f, labelPaint)
            // Bottom = A (Brightness -)
            drawXboxButtonBadge(canvas, rcx - 22f, rcy + 78f, 44f, 44f, "A")
            drawCenteredText(canvas, "亮度 -", rcx, rcy + 132f, labelPaint)
            // Left = X (Volume -)
            drawXboxButtonBadge(canvas, rcx - 98f, rcy, 44f, 44f, "X")
            smallPaint.color = theme.textPrimary
            drawCenteredText(canvas, "音量 -", rcx - 76f, rcy + 44f, smallPaint)
            // Right = B (Volume +)
            drawXboxButtonBadge(canvas, rcx + 54f, rcy, 44f, 44f, "B")
            drawCenteredText(canvas, "音量 +", rcx + 76f, rcy + 44f, smallPaint)

            // ----- CENTER: 8-SECTOR RADIAL WHEEL -----
            fillPaint.color = Color.argb(228, 245, 248, 255)
            canvas.drawCircle(cx, cy, outerR + 10f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 4f
            canvas.drawCircle(cx, cy, outerR + 10f, strokePaint)

            val sectors = listOf(
                Pair("home", "回到主页"),
                Pair("fav1", fav1Label),
                Pair("switcher", "应用切换器"),
                Pair("keyboard", "软键盘"),
                Pair("control", "控制中心"),
                Pair("overview", followModeShortLabel),
                Pair("recenter", "视角回正"),
                Pair("fav2", fav2Label)
            )

            val outerOval = RectF(cx - outerR, cy - outerR, cx + outerR, cy + outerR)
            val innerOval = RectF(cx - innerR, cy - innerR, cx + innerR, cy + innerR)

            sectors.forEachIndexed { idx, (iconKind, label) ->
                val startAngle = -112.5f + idx * 45f
                val isSel = idx == selectedIndex

                val wedgePath = Path().apply {
                    arcTo(outerOval, startAngle + 1.5f, 42f, true)
                    arcTo(innerOval, startAngle + 43.5f, -42f, false)
                    close()
                }
                fillPaint.color = if (isSel) theme.accentColor else theme.cardBg
                canvas.drawPath(wedgePath, fillPaint)
                strokePaint.color = if (isSel) Color.WHITE else theme.dividerColor
                strokePaint.strokeWidth = if (isSel) 4f else 2f
                canvas.drawPath(wedgePath, strokePaint)

                val midRad = (-90.0 + idx * 45.0) * (PI / 180.0)
                val midR = (outerR + innerR) * 0.52f
                val sx = cx + (midR * cos(midRad)).toFloat()
                val sy = cy + (midR * sin(midRad)).toFloat()
                val fg = if (isSel) Color.WHITE else theme.textPrimary
                val iconCol = if (isSel) Color.WHITE else theme.accentColor

                drawRadialIcon(canvas, sx, sy - 16f, iconKind, iconCol)
                labelPaint.color = fg
                labelPaint.textSize = 21f
                val trimmed = TextUtils.ellipsize(label, labelPaint, 134f, TextUtils.TruncateAt.END).toString()
                val tw = labelPaint.measureText(trimmed)
                canvas.drawText(trimmed, sx - tw / 2f, sy + 28f, labelPaint)
                labelPaint.textSize = 23f
            }

            // Clean Center Hub (only highlighted sector name + right-stick cue)
            fillPaint.color = Color.argb(248, 255, 255, 255)
            canvas.drawCircle(cx, cy, innerR - 8f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 3.5f
            canvas.drawCircle(cx, cy, innerR - 8f, strokePaint)

            titlePaint.color = theme.accentColor
            titlePaint.textSize = 28f
            val hubTitle = if (selectedIndex in sectors.indices) sectors[selectedIndex].second else "快捷轮盘"
            val tTrim = TextUtils.ellipsize(hubTitle, titlePaint, (innerR - 20f) * 2f, TextUtils.TruncateAt.END).toString()
            canvas.drawText(tTrim, cx - titlePaint.measureText(tTrim) / 2f, cy + 4f, titlePaint)
            titlePaint.textSize = 38f

            smallPaint.color = theme.textSecondary
            val sub = "右摇杆选 · 松LT执行"
            canvas.drawText(sub, cx - smallPaint.measureText(sub) / 2f, cy + 40f, smallPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 8. VR SOFT KEYBOARD ====================

    fun renderSoftKeyboard(
        panel: VrPanel,
        onKeyPress: (keyCode: Int, shift: Boolean) -> Unit,
        onDismissKeyboard: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            val selected = selectedIndexByPanel[panel.id] ?: 0

            fillPaint.color = theme.headerBg
            canvas.drawRect(0f, 0f, panel.widthPx.toFloat(), 58f, fillPaint)
            labelPaint.color = theme.accentColor
            canvas.drawText("VR 软键盘 (模拟物理键盘直连系统输入法 · 数字1-5可选候选词)", 28f, 38f, labelPaint)

            data class VKey(val label: String, val keyCode: Int, val weight: Float = 1f, val special: String? = null)

            val rows = listOf(
                listOf(
                    VKey("1", KeyEvent.KEYCODE_1), VKey("2", KeyEvent.KEYCODE_2), VKey("3", KeyEvent.KEYCODE_3),
                    VKey("4", KeyEvent.KEYCODE_4), VKey("5", KeyEvent.KEYCODE_5), VKey("6", KeyEvent.KEYCODE_6),
                    VKey("7", KeyEvent.KEYCODE_7), VKey("8", KeyEvent.KEYCODE_8), VKey("9", KeyEvent.KEYCODE_9),
                    VKey("0", KeyEvent.KEYCODE_0), VKey("退格", KeyEvent.KEYCODE_DEL, 1.6f)
                ),
                listOf(
                    VKey("Q", KeyEvent.KEYCODE_Q), VKey("W", KeyEvent.KEYCODE_W), VKey("E", KeyEvent.KEYCODE_E),
                    VKey("R", KeyEvent.KEYCODE_R), VKey("T", KeyEvent.KEYCODE_T), VKey("Y", KeyEvent.KEYCODE_Y),
                    VKey("U", KeyEvent.KEYCODE_U), VKey("I", KeyEvent.KEYCODE_I), VKey("O", KeyEvent.KEYCODE_O),
                    VKey("P", KeyEvent.KEYCODE_P)
                ),
                listOf(
                    VKey("A", KeyEvent.KEYCODE_A), VKey("S", KeyEvent.KEYCODE_S), VKey("D", KeyEvent.KEYCODE_D),
                    VKey("F", KeyEvent.KEYCODE_F), VKey("G", KeyEvent.KEYCODE_G), VKey("H", KeyEvent.KEYCODE_H),
                    VKey("J", KeyEvent.KEYCODE_J), VKey("K", KeyEvent.KEYCODE_K), VKey("L", KeyEvent.KEYCODE_L),
                    VKey("回车", KeyEvent.KEYCODE_ENTER, 1.6f)
                ),
                listOf(
                    VKey(if (keyboardShiftOn) "SHIFT*" else "Shift", 0, 1.5f, "SHIFT"),
                    VKey("Z", KeyEvent.KEYCODE_Z), VKey("X", KeyEvent.KEYCODE_X), VKey("C", KeyEvent.KEYCODE_C),
                    VKey("V", KeyEvent.KEYCODE_V), VKey("B", KeyEvent.KEYCODE_B), VKey("N", KeyEvent.KEYCODE_N),
                    VKey("M", KeyEvent.KEYCODE_M), VKey(",", KeyEvent.KEYCODE_COMMA), VKey(".", KeyEvent.KEYCODE_PERIOD)
                ),
                listOf(
                    VKey("中/英", KeyEvent.KEYCODE_SPACE, 1.5f, "IME_SWITCH"),
                    VKey("空格 / 选首词", KeyEvent.KEYCODE_SPACE, 4.5f),
                    VKey("←", KeyEvent.KEYCODE_DPAD_LEFT, 1.0f),
                    VKey("→", KeyEvent.KEYCODE_DPAD_RIGHT, 1.0f),
                    VKey("收起键盘", 0, 2.0f, "DISMISS")
                )
            )

            val padX = 24f
            val startY = 72f
            val gap = 10f
            val rowH = 74f

            rows.forEachIndexed { rIdx, rowKeys ->
                val totalWeight = rowKeys.sumOf { it.weight.toDouble() }.toFloat()
                val availW = panel.widthPx - padX * 2 - gap * (rowKeys.size - 1)
                var curX = padX
                val y = startY + rIdx * (rowH + gap)

                rowKeys.forEachIndexed { cIdx, key ->
                    val w = availW * (key.weight / totalWeight)
                    val rect = RectF(curX, y, curX + w, y + rowH)
                    val regIdx = regions.size
                    regions.add(ClickableRegion("vk_${rIdx}_${cIdx}", rect, cIdx, rIdx, null) {
                        when (key.special) {
                            "SHIFT" -> keyboardShiftOn = !keyboardShiftOn
                            "DISMISS" -> onDismissKeyboard()
                            "IME_SWITCH" -> onKeyPress(KeyEvent.KEYCODE_SHIFT_LEFT, false)
                            else -> {
                                onKeyPress(key.keyCode, keyboardShiftOn)
                                if (keyboardShiftOn) keyboardShiftOn = false
                            }
                        }
                    })

                    val isSel = regIdx == selected
                    val isDismiss = key.special == "DISMISS"
                    val isShiftActive = key.special == "SHIFT" && keyboardShiftOn
                    val fill = when {
                        isDismiss -> theme.dangerColor
                        isSel || isShiftActive -> theme.accentColor
                        else -> theme.cardBg
                    }
                    val displayLabel = if (key.label.length == 1 && key.label[0] in 'A'..'Z' && !keyboardShiftOn) {
                        key.label.lowercase()
                    } else {
                        key.label
                    }
                    drawStyledButton(canvas, rect, displayLabel, isSel, fill, isSel || isDismiss || isShiftActive)
                    curX += w + gap
                }
            }

            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== VECTOR ICON & BADGE DRAWING HELPERS ====================

    private fun drawCenteredText(canvas: Canvas, text: String, cx: Float, y: Float, paint: Paint) {
        canvas.drawText(text, cx - paint.measureText(text) / 2f, y, paint)
    }

    private fun drawXboxButtonBadge(canvas: Canvas, x: Float, cy: Float, w: Float, h: Float, badge: String) {
        val isFaceCircle = badge.length == 1 && badge[0] in setOf('A', 'B', 'X', 'Y')
        val bgColor = when (badge) {
            "A" -> Color.parseColor("#22C55E")
            "B" -> Color.parseColor("#EF4444")
            "X" -> Color.parseColor("#3B82F6")
            "Y" -> Color.parseColor("#EAB308")
            "LT", "RT" -> theme.accentColor
            else -> Color.parseColor("#334155")
        }
        val rect = RectF(x, cy - h / 2f, x + w, cy + h / 2f)
        fillPaint.color = bgColor
        if (isFaceCircle) {
            canvas.drawCircle(rect.centerX(), rect.centerY(), h / 2f, fillPaint)
        } else {
            canvas.drawRoundRect(rect, 11f, 11f, fillPaint)
        }
        badgeTextPaint.color = Color.WHITE
        val bounds = Rect()
        badgeTextPaint.getTextBounds(badge, 0, badge.length, bounds)
        canvas.drawText(
            badge,
            rect.centerX() - bounds.width() / 2f,
            rect.centerY() + bounds.height() / 2f,
            badgeTextPaint
        )
    }

    private fun drawWifiIcon(canvas: Canvas, cx: Float, bottomY: Float, radius: Float, color: Int, enabled: Boolean) {
        strokePaint.color = color
        strokePaint.strokeWidth = 3.2f
        for (i in 1..3) {
            val r = radius * (i / 3f)
            val oval = RectF(cx - r, bottomY - r, cx + r, bottomY + r)
            canvas.drawArc(oval, -135f, 90f, false, strokePaint)
        }
        fillPaint.color = color
        canvas.drawCircle(cx, bottomY, 2.8f, fillPaint)
        if (!enabled) {
            strokePaint.color = Color.parseColor("#EF4444")
            canvas.drawLine(cx - radius, bottomY - radius, cx + radius, bottomY + 2f, strokePaint)
        }
    }

    private fun drawBluetoothIcon(canvas: Canvas, cx: Float, cy: Float, size: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 3f
        val p = Path().apply {
            moveTo(cx - size * 0.45f, cy - size * 0.45f)
            lineTo(cx + size * 0.45f, cy + size * 0.45f)
            lineTo(cx, cy + size)
            lineTo(cx, cy - size)
            lineTo(cx + size * 0.45f, cy - size * 0.45f)
            lineTo(cx - size * 0.45f, cy + size * 0.45f)
        }
        canvas.drawPath(p, strokePaint)
    }

    private fun drawVpnKeyIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2.8f
        canvas.drawCircle(cx - r * 0.55f, cy, r * 0.55f, strokePaint)
        canvas.drawLine(cx, cy, cx + r * 1.1f, cy, strokePaint)
        canvas.drawLine(cx + r * 0.65f, cy, cx + r * 0.65f, cy + r * 0.45f, strokePaint)
        canvas.drawLine(cx + r * 1.05f, cy, cx + r * 1.05f, cy + r * 0.45f, strokePaint)
    }

    private fun drawBatteryIcon(canvas: Canvas, left: Float, cy: Float, pct: Int, strokeCol: Int, accentCol: Int) {
        val w = 36f
        val h = 20f
        val body = RectF(left, cy - h / 2f, left + w, cy + h / 2f)
        strokePaint.color = strokeCol
        strokePaint.strokeWidth = 2.6f
        canvas.drawRoundRect(body, 4f, 4f, strokePaint)
        fillPaint.color = strokeCol
        canvas.drawRoundRect(RectF(body.right + 1f, cy - 5f, body.right + 5f, cy + 5f), 2f, 2f, fillPaint)
        val fillFrac = (pct.coerceIn(0, 100) / 100f)
        val fillW = (w - 6f) * fillFrac
        fillPaint.color = when {
            pct <= 20 -> Color.parseColor("#EF4444")
            pct <= 40 -> Color.parseColor("#F59E0B")
            else -> accentCol
        }
        canvas.drawRoundRect(RectF(body.left + 3f, body.top + 3f, body.left + 3f + fillW, body.bottom - 3f), 2f, 2f, fillPaint)
    }

    private fun drawGamepadIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2.8f
        val body = RectF(cx - r * 1.15f, cy - r * 0.65f, cx + r * 1.15f, cy + r * 0.65f)
        canvas.drawRoundRect(body, r * 0.55f, r * 0.55f, strokePaint)
        canvas.drawLine(cx - r * 0.6f, cy - r * 0.25f, cx - r * 0.6f, cy + r * 0.25f, strokePaint)
        canvas.drawLine(cx - r * 0.85f, cy, cx - r * 0.35f, cy, strokePaint)
        fillPaint.color = color
        canvas.drawCircle(cx + r * 0.45f, cy - r * 0.16f, 2.4f, fillPaint)
        canvas.drawCircle(cx + r * 0.72f, cy + r * 0.12f, 2.4f, fillPaint)
    }

    private fun drawWindowStackIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2.5f
        canvas.drawRoundRect(RectF(cx - r, cy - r * 0.75f, cx + r * 0.5f, cy + r * 0.75f), 3f, 3f, strokePaint)
        canvas.drawRoundRect(RectF(cx - r * 0.4f, cy - r * 0.35f, cx + r, cy + r * 0.95f), 3f, 3f, strokePaint)
    }

    private fun drawVolumeIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int, loud: Boolean) {
        fillPaint.color = color
        val p = Path().apply {
            moveTo(cx - r * 0.8f, cy - r * 0.35f)
            lineTo(cx - r * 0.35f, cy - r * 0.35f)
            lineTo(cx + r * 0.15f, cy - r * 0.8f)
            lineTo(cx + r * 0.15f, cy + r * 0.8f)
            lineTo(cx - r * 0.35f, cy + r * 0.35f)
            lineTo(cx - r * 0.8f, cy + r * 0.35f)
            close()
        }
        canvas.drawPath(p, fillPaint)
        strokePaint.color = color
        strokePaint.strokeWidth = 2.5f
        canvas.drawArc(RectF(cx, cy - r * 0.45f, cx + r * 0.65f, cy + r * 0.45f), -50f, 100f, false, strokePaint)
        if (loud) {
            canvas.drawArc(RectF(cx + r * 0.15f, cy - r * 0.8f, cx + r * 1.05f, cy + r * 0.8f), -55f, 110f, false, strokePaint)
        }
    }

    private fun drawKeyboardIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2.6f
        canvas.drawRoundRect(RectF(cx - r, cy - r * 0.65f, cx + r, cy + r * 0.65f), 4f, 4f, strokePaint)
        fillPaint.color = color
        for (ix in -1..1) {
            canvas.drawCircle(cx + ix * r * 0.45f, cy - r * 0.2f, 2.2f, fillPaint)
        }
        canvas.drawLine(cx - r * 0.45f, cy + r * 0.25f, cx + r * 0.45f, cy + r * 0.25f, strokePaint)
    }

    private fun drawExitIcon(canvas: Canvas, cx: Float, cy: Float, r: Float, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 2.8f
        canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -55f, 290f, false, strokePaint)
        canvas.drawLine(cx, cy - r * 1.1f, cx, cy - r * 0.15f, strokePaint)
    }

    private fun drawRadialIcon(canvas: Canvas, cx: Float, cy: Float, kind: String, color: Int) {
        strokePaint.color = color
        strokePaint.strokeWidth = 3.2f
        val r = 18f
        when (kind) {
            "home" -> {
                val p = Path().apply {
                    moveTo(cx - r, cy + 2f)
                    lineTo(cx, cy - r)
                    lineTo(cx + r, cy + 2f)
                }
                canvas.drawPath(p, strokePaint)
                canvas.drawRect(cx - r * 0.6f, cy + 2f, cx + r * 0.6f, cy + r * 0.85f, strokePaint)
            }
            "switcher" -> drawWindowStackIcon(canvas, cx, cy, r * 0.85f, color)
            "overview" -> {
                canvas.drawRect(cx - r * 0.8f, cy - r * 0.8f, cx - 2f, cy - 2f, strokePaint)
                canvas.drawRect(cx + 2f, cy - r * 0.8f, cx + r * 0.8f, cy - 2f, strokePaint)
                canvas.drawRect(cx - r * 0.8f, cy + 2f, cx - 2f, cy + r * 0.8f, strokePaint)
                canvas.drawRect(cx + 2f, cy + 2f, cx + r * 0.8f, cy + r * 0.8f, strokePaint)
            }
            "control" -> {
                canvas.drawLine(cx - r, cy - 7f, cx + r, cy - 7f, strokePaint)
                canvas.drawLine(cx - r, cy + 7f, cx + r, cy + 7f, strokePaint)
                fillPaint.color = color
                canvas.drawCircle(cx - 5f, cy - 7f, 5f, fillPaint)
                canvas.drawCircle(cx + 6f, cy + 7f, 5f, fillPaint)
            }
            "recenter" -> {
                canvas.drawCircle(cx, cy, r * 0.72f, strokePaint)
                canvas.drawLine(cx - r, cy, cx - r * 0.45f, cy, strokePaint)
                canvas.drawLine(cx + r * 0.45f, cy, cx + r, cy, strokePaint)
                canvas.drawLine(cx, cy - r, cx, cy - r * 0.45f, strokePaint)
                canvas.drawLine(cx, cy + r * 0.45f, cx, cy + r, strokePaint)
            }
            "keyboard" -> drawKeyboardIcon(canvas, cx, cy, r, color)
            else -> {
                val p = Path()
                for (i in 0 until 10) {
                    val rad = (i * 36.0 - 90.0) * (PI / 180.0)
                    val rr = if (i % 2 == 0) r else r * 0.45f
                    val px = cx + (rr * cos(rad)).toFloat()
                    val py = cy + (rr * sin(rad)).toFloat()
                    if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
                }
                p.close()
                canvas.drawPath(p, strokePaint)
            }
        }
    }

    // ==================== SHARED DRAWING HELPERS ====================

    private fun clearTranslucent(canvas: Canvas, w: Int, h: Int, bgColor: Int) {
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        fillPaint.color = bgColor
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), 24f, 24f, fillPaint)
    }

    private fun drawHeader(canvas: Canvas, w: Int, title: String, subtitle: String) {
        fillPaint.color = theme.headerBg
        canvas.drawRect(0f, 0f, w.toFloat(), 108f, fillPaint)
        fillPaint.color = theme.dividerColor
        canvas.drawRect(0f, 106f, w.toFloat(), 108f, fillPaint)

        titlePaint.color = theme.textPrimary
        canvas.drawText(title, 34f, 52f, titlePaint)
        subtitlePaint.color = theme.accentColor
        canvas.drawText(subtitle, 34f, 88f, subtitlePaint)
    }

    private fun drawFooter(canvas: Canvas, w: Int, h: Int, text: String) {
        fillPaint.color = theme.footerBg
        canvas.drawRect(0f, h - 44f, w.toFloat(), h.toFloat(), fillPaint)
        smallPaint.color = theme.textSecondary
        val trimmed = TextUtils.ellipsize(text, smallPaint, w - 48f, TextUtils.TruncateAt.END).toString()
        canvas.drawText(trimmed, 24f, h - 14f, smallPaint)
    }

    private fun drawStyledButton(
        canvas: Canvas,
        rect: RectF,
        text: String,
        focused: Boolean,
        fillColor: Int,
        lightText: Boolean
    ) {
        fillPaint.color = fillColor
        canvas.drawRoundRect(rect, 14f, 14f, fillPaint)
        strokePaint.color = if (focused) theme.accentColor else theme.dividerColor
        strokePaint.strokeWidth = if (focused) 4.5f else 1.5f
        canvas.drawRoundRect(rect, 14f, 14f, strokePaint)

        labelPaint.color = if (lightText) Color.WHITE else theme.textPrimary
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
