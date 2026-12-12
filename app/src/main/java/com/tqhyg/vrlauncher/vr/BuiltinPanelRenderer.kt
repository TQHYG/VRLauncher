package com.tqhyg.vrlauncher.vr

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils
import android.view.KeyEvent
import com.tqhyg.vrlauncher.data.AppInfo
import com.tqhyg.vrlauncher.data.AppLaunchConfig
import com.tqhyg.vrlauncher.data.OrientationOverride
import com.tqhyg.vrlauncher.data.PrivilegeBackend
import com.tqhyg.vrlauncher.data.ScrollMode
import com.tqhyg.vrlauncher.data.VrPreferences
import com.tqhyg.vrlauncher.data.VrTheme
import com.tqhyg.vrlauncher.notification.VrNotificationItem
import com.tqhyg.vrlauncher.privileged.PrivilegeStatus

/**
 * Renders frosted white translucent glass UI with Material You dynamic (or custom) accent colors
 * onto all built-in VR panels, status/hint HUD bars, and the virtual hardware-emulating Soft Keyboard.
 */
class BuiltinPanelRenderer(
    private val prefs: VrPreferences,
    private val theme: VrTheme
) {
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

    // App List interactive overlays
    @Volatile
    var alphabetPickerOpen: Boolean = false
    @Volatile
    var activeLetterFilter: Char? = null // null = ALL, 'A'..'Z' or '#'
    @Volatile
    var appMenuTarget: AppInfo? = null // Non-null when X menu is open on an app

    // Soft Keyboard state
    @Volatile
    var keyboardShiftOn: Boolean = false

    // Paints
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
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

    fun getSelectedPayload(panelId: String): Any? {
        val regions = regionsByPanel[panelId].orEmpty()
        val idx = selectedIndexByPanel[panelId] ?: return null
        return regions.getOrNull(idx)?.payload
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

        // Grid-aware 4-way navigation using region (col, row) coordinates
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
            bestIdx = nextInRow?.index ?: (curIdx + dCol).coerceIn(0, regions.lastIndex)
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

    // ==================== 1. APP LIST (with Y 26-letter Pinyin filter & X per-app launch menu) ====================

    fun renderAppList(
        panel: VrPanel,
        allApps: List<AppInfo>,
        activeAppCount: Int,
        pausedAppCount: Int,
        privilegeStatus: PrivilegeStatus,
        hudToast: String?,
        onLaunchApp: (AppInfo) -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            val accent = theme.accentColor
            val filterTag = activeLetterFilter?.let { "筛选: $it" } ?: "全部应用 (${allApps.size})"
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
                "$privTag  |  活跃 $activeAppCount/${prefs.maxActiveApps}  暂停 $pausedAppCount  |  默认${if (prefs.virtualDisplayPortrait) "竖屏" else "横屏"} ${prefs.virtualDisplayWidth}x${prefs.virtualDisplayHeight}"
            )

            val selected = selectedIndexByPanel[panel.id] ?: 0

            // Overlay A: Per-App X Menu
            val menuApp = appMenuTarget
            if (menuApp != null) {
                renderAppMenuOverlay(canvas, panel, menuApp, selected, regions, onLaunchApp)
                regionsByPanel[panel.id] = regions
                return
            }

            // Overlay B: 26-Letter + Pinyin Alphabet Filter Picker (toggled via Y)
            if (alphabetPickerOpen) {
                renderAlphabetOverlay(canvas, panel, selected, regions)
                regionsByPanel[panel.id] = regions
                return
            }

            // Main 4-column App Grid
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

            if (filtered.isEmpty()) {
                subtitlePaint.color = theme.textSecondary
                val msg = "没有匹配“${activeLetterFilter}”的应用（按 Y 重新筛选）"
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

                    // Small badge if app has custom orientation/resolution override
                    val cfg = prefs.getAppLaunchConfig(app.packageName)
                    if (cfg.orientation != OrientationOverride.DEFAULT || cfg.resolutionTierId != "default") {
                        fillPaint.color = accent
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
                hudToast ?: "Y 键：26字母/拼音筛选  |  X 键：当前应用分辨率与横竖屏设置  |  确认键：启动"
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
        regions: MutableList<ClickableRegion>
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
            })
            val isSel = idx == selected
            val fill = when {
                isSel -> theme.accentColor
                isCurrentFilter -> theme.accentSoftBg
                else -> theme.cardBg
            }
            drawStyledButton(canvas, rect, letter, isSel, fill, isSel)
        }
        drawFooter(canvas, panel.widthPx, panel.heightPx, "按英文首字母或中文拼音首字母筛选应用（再按 Y 或返回键关闭）")
    }

    private fun renderAppMenuOverlay(
        canvas: Canvas,
        panel: VrPanel,
        app: AppInfo,
        selected: Int,
        regions: MutableList<ClickableRegion>,
        onLaunchApp: (AppInfo) -> Unit
    ) {
        val cfg = prefs.getAppLaunchConfig(app.packageName)
        val box = RectF(160f, 146f, panel.widthPx - 160f, panel.heightPx - 86f)
        fillPaint.color = theme.cardBg
        canvas.drawRoundRect(box, 26f, 26f, fillPaint)
        strokePaint.color = theme.accentColor
        strokePaint.strokeWidth = 4f
        canvas.drawRoundRect(box, 26f, 26f, strokePaint)

        titlePaint.color = theme.textPrimary
        titlePaint.textSize = 32f
        canvas.drawText("${app.label} · 启动选项", box.left + 36f, box.top + 56f, titlePaint)
        titlePaint.textSize = 38f

        subtitlePaint.color = theme.textSecondary
        val resolved = prefs.resolveAppDisplaySize(app.packageName)
        canvas.drawText(
            "当前生效尺寸：${resolved.first} x ${resolved.second} (${if (resolved.first <= resolved.second) "竖屏" else "横屏"})",
            box.left + 36f,
            box.top + 96f,
            subtitlePaint
        )

        val options = listOf(
            Pair("方向：${cfg.orientation.label}（点击切换）") {
                val all = OrientationOverride.entries
                val next = all[(all.indexOf(cfg.orientation) + 1) % all.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(orientation = next))
            },
            Pair("分辨率：${if (cfg.resolutionTierId == "default") "跟随全局默认" else cfg.resolutionTierId}（点击切换）") {
                val ids = listOf("default") + VrPreferences.RESOLUTION_TIERS.map { it.id }
                val next = ids[(ids.indexOf(cfg.resolutionTierId) + 1) % ids.size]
                prefs.setAppLaunchConfig(app.packageName, cfg.copy(resolutionTierId = next))
            },
            Pair("立即启动 ${app.label}") {
                appMenuTarget = null
                resetSelection(panel.id)
                onLaunchApp(app)
            },
            Pair("返回应用列表") {
                appMenuTarget = null
                resetSelection(panel.id)
            }
        )

        var y = box.top + 132f
        options.forEachIndexed { idx, (label, action) ->
            val rect = RectF(box.left + 36f, y, box.right - 36f, y + 72f)
            regions.add(ClickableRegion("menu_$idx", rect, 0, idx, null, action))
            val isSel = idx == selected
            val isPrimary = idx == 2
            val fill = when {
                isPrimary -> theme.accentColor
                isSel -> theme.accentSoftBg
                else -> Color.argb(235, 236, 240, 248)
            }
            drawStyledButton(canvas, rect, label, isSel, fill, isPrimary)
            y += 86f
        }
        drawFooter(canvas, panel.widthPx, panel.heightPx, "单独记住此应用的横竖屏与分辨率设置（按返回键关闭菜单）")
    }

    // ==================== 2. APP SWITCHER (3-Column Thumbnail Card Grid + Long-Press X Close) ====================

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
                "十字键上下左右选择卡片  |  确认键切换/恢复  |  长按 X 关闭并回收虚拟屏与进程"
            )

            val selected = selectedIndexByPanel[panel.id] ?: 0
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

                    // Thumbnail preview area (scaled portrait/landscape miniature frame)
                    val thumbBox = RectF(rect.left + 16f, rect.top + 16f, rect.right - 16f, rect.bottom - 76f)
                    fillPaint.color = if (appPanel.isParked) Color.parseColor("#CBD5E1") else theme.accentSoftBg
                    canvas.drawRoundRect(thumbBox, 14f, 14f, fillPaint)

                    // Miniature aspect-accurate screen mockup inside thumbnail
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

                    // App icon centered in thumbnail preview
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

                    // Status pill badge
                    val badgeText = if (appPanel.isParked) "已置灰暂停" else "运行中 #${appPanel.displayId}"
                    val badgeRect = RectF(thumbBox.left + 8f, thumbBox.top + 8f, thumbBox.left + 136f, thumbBox.top + 36f)
                    fillPaint.color = if (appPanel.isParked) Color.parseColor("#64748B") else theme.accentColor
                    canvas.drawRoundRect(badgeRect, 10f, 10f, fillPaint)
                    smallPaint.color = Color.WHITE
                    canvas.drawText(badgeText, badgeRect.left + 10f, badgeRect.top + 25f, smallPaint)

                    // Card title + resolution/orientation info
                    labelPaint.color = theme.textPrimary
                    val titleStr = TextUtils.ellipsize(appPanel.title, labelPaint, rect.width() - 32f, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(titleStr, rect.left + 18f, rect.bottom - 42f, labelPaint)

                    smallPaint.color = theme.textSecondary
                    val orientStr = if (appPanel.widthPx <= appPanel.heightPx) "竖屏" else "横屏"
                    canvas.drawText(
                        "$orientStr ${appPanel.widthPx}x${appPanel.heightPx} · ${if (isSel) "长按X关闭" else ""}",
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

    // ==================== 3. VR DYNAMIC SETTINGS ====================

    fun renderSettings(
        panel: VrPanel,
        onSettingsChanged: () -> Unit,
        onScanCardboardQr: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            drawHeader(canvas, panel.widthPx, "VRLauncher 动态设置", "所有视觉与按键设置即时生效（分辨率/横竖屏对新开应用生效）")

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f

            data class SettingRow(val title: String, val value: String, val onDec: () -> Unit, val onInc: () -> Unit)

            val tiers = VrPreferences.RESOLUTION_TIERS
            val curTierIdx = tiers.indexOfFirst { it.id == prefs.resolutionTierId }.let { if (it < 0) 1 else it }
            val dpiList = VrPreferences.DPI_PRESETS
            val curDpiIdx = dpiList.indexOf(prefs.virtualDisplayDpi).let { if (it < 0) 2 else it }
            val backends = PrivilegeBackend.entries
            val curBackendIdx = backends.indexOf(prefs.privilegeBackend)

            val rows = listOf(
                SettingRow(
                    "虚拟屏默认方向",
                    if (prefs.virtualDisplayPortrait) "竖屏（手机推荐）" else "横屏",
                    { prefs.virtualDisplayPortrait = !prefs.virtualDisplayPortrait; onSettingsChanged() },
                    { prefs.virtualDisplayPortrait = !prefs.virtualDisplayPortrait; onSettingsChanged() }
                ),
                SettingRow(
                    "虚拟屏分辨率档位",
                    "${prefs.virtualDisplayWidth} x ${prefs.virtualDisplayHeight}",
                    { prefs.resolutionTierId = tiers[(curTierIdx - 1 + tiers.size) % tiers.size].id; onSettingsChanged() },
                    { prefs.resolutionTierId = tiers[(curTierIdx + 1) % tiers.size].id; onSettingsChanged() }
                ),
                SettingRow(
                    "虚拟屏 DPI",
                    "${prefs.virtualDisplayDpi} dpi",
                    { prefs.virtualDisplayDpi = dpiList[(curDpiIdx - 1 + dpiList.size) % dpiList.size]; onSettingsChanged() },
                    { prefs.virtualDisplayDpi = dpiList[(curDpiIdx + 1) % dpiList.size]; onSettingsChanged() }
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
            val rowH = 70f
            rows.forEachIndexed { rowIdx, row ->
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

                y += rowH + 12f
            }

            val qrRect = RectF(36f, y + 6f, panel.widthPx - 36f, y + 74f)
            val qrIdx = regions.size
            regions.add(ClickableRegion("scan_cardboard_qr", qrRect, 0, rows.size, null, onScanCardboardQr))
            drawStyledButton(canvas, qrRect, "扫描 Google Cardboard 眼镜参数二维码", qrIdx == selected, theme.accentColor, true)
            canvas.restore()

            drawFooter(canvas, panel.widthPx, panel.heightPx, "长按桌面应用图标也可在普通 2D 屏幕进入此设置页")
            regionsByPanel[panel.id] = regions
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 4. NOTIFICATION & CONTROL CENTER ====================

    fun renderControlCenter(
        panel: VrPanel,
        notifications: List<VrNotificationItem>,
        wifiOn: Boolean,
        btOn: Boolean,
        onToggleWifi: () -> Unit,
        onToggleBluetooth: () -> Unit,
        onVolumeDown: () -> Unit,
        onVolumeUp: () -> Unit,
        onToggleKeyboard: () -> Unit,
        onExitVr: () -> Unit,
        onDismissNotification: (String) -> Unit,
        onClearAllNotifications: () -> Unit
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        val regions = mutableListOf<ClickableRegion>()
        try {
            clearTranslucent(canvas, panel.widthPx, panel.heightPx, theme.panelBg)
            drawHeader(canvas, panel.widthPx, "通知与控制中心", "长按 Start 键随时唤出或隐藏")

            val selected = selectedIndexByPanel[panel.id] ?: 0
            val pad = 32f
            val gap = 16f
            val cols = 3
            val btnW = (panel.widthPx - pad * 2 - gap * (cols - 1)) / cols
            val btnH = 70f

            val toggles = listOf(
                Triple(if (wifiOn) "Wi-Fi: 开" else "Wi-Fi: 关", wifiOn, onToggleWifi),
                Triple(if (btOn) "蓝牙: 开" else "蓝牙: 关", btOn, onToggleBluetooth),
                Triple("音量 -", false, onVolumeDown),
                Triple("音量 +", false, onVolumeUp),
                Triple("呼出/收起软键盘", false, onToggleKeyboard),
                Triple("退出 VR (保留应用)", false, onExitVr)
            )

            toggles.forEachIndexed { idx, (label, isActive, action) ->
                val r = idx / cols
                val c = idx % cols
                val rect = RectF(
                    pad + c * (btnW + gap),
                    124f + r * (btnH + 14f),
                    pad + c * (btnW + gap) + btnW,
                    124f + r * (btnH + 14f) + btnH
                )
                val regIdx = regions.size
                regions.add(ClickableRegion("toggle_$idx", rect, c, r, null, action))
                val isDanger = idx == 5
                val fill = when {
                    isDanger -> theme.dangerColor
                    isActive -> theme.accentColor
                    else -> theme.cardBg
                }
                drawStyledButton(canvas, rect, label, regIdx == selected, fill, isActive || isDanger)
            }

            val notifHeaderY = 304f
            titlePaint.color = theme.textPrimary
            titlePaint.textSize = 26f
            canvas.drawText("通知 (${notifications.size})", pad, notifHeaderY, titlePaint)
            titlePaint.textSize = 38f

            val clearRect = RectF(panel.widthPx - 200f, notifHeaderY - 32f, panel.widthPx - pad, notifHeaderY + 12f)
            val clearIdx = regions.size
            regions.add(ClickableRegion("clear_all_notif", clearRect, 2, 2, null, onClearAllNotifications))
            drawStyledButton(canvas, clearRect, "全部清除", clearIdx == selected, theme.cardBg, false)

            val scrollY = scrollOffsetByPanel[panel.id] ?: 0f
            canvas.save()
            canvas.clipRect(0f, notifHeaderY + 20f, panel.widthPx.toFloat(), panel.heightPx - 46f)
            var y = notifHeaderY + 28f - scrollY
            if (notifications.isEmpty()) {
                smallPaint.color = theme.textSecondary
                canvas.drawText("暂无系统通知（请确认已在引导页授予通知读取权限）", pad, y + 36f, smallPaint)
            } else {
                notifications.forEachIndexed { nIdx, n ->
                    val rect = RectF(pad, y, panel.widthPx - pad, y + 84f)
                    val regIdx = regions.size
                    regions.add(ClickableRegion("notif_${n.key}", rect, 0, 3 + nIdx, null) {
                        onDismissNotification(n.key)
                    })

                    fillPaint.color = if (regIdx == selected) theme.accentSoftBg else theme.cardBg
                    canvas.drawRoundRect(rect, 16f, 16f, fillPaint)
                    strokePaint.color = if (regIdx == selected) theme.accentColor else theme.dividerColor
                    strokePaint.strokeWidth = if (regIdx == selected) 4f else 1.5f
                    canvas.drawRoundRect(rect, 16f, 16f, strokePaint)

                    labelPaint.color = theme.textPrimary
                    smallPaint.color = theme.textSecondary
                    val titleText = TextUtils.ellipsize("${n.appName} · ${n.title}", labelPaint, rect.width() - 36f, TextUtils.TruncateAt.END).toString()
                    val bodyText = TextUtils.ellipsize(n.text, smallPaint, rect.width() - 36f, TextUtils.TruncateAt.END).toString()
                    canvas.drawText(titleText, rect.left + 18f, rect.top + 34f, labelPaint)
                    canvas.drawText(bodyText, rect.left + 18f, rect.top + 66f, smallPaint)
                    y += 96f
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

    // ==================== 5. PERSISTENT TOP STATUS BAR ====================

    fun renderTopStatusBar(
        panel: VrPanel,
        timeStr: String,
        batteryPct: Int,
        wifiOn: Boolean,
        btOn: Boolean,
        gamepadGrabbed: Boolean,
        activeApps: Int,
        maxApps: Int
    ) {
        val surface = panel.surface ?: return
        val canvas = runCatching { surface.lockHardwareCanvas() }.getOrNull() ?: return
        try {
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val rect = RectF(8f, 8f, panel.widthPx - 8f, panel.heightPx - 8f)
            fillPaint.color = theme.hudBarBg
            canvas.drawRoundRect(rect, 44f, 44f, fillPaint)
            strokePaint.color = theme.accentColor
            strokePaint.strokeWidth = 3f
            canvas.drawRoundRect(rect, 44f, 44f, strokePaint)

            // Left: Time
            titlePaint.color = theme.textPrimary
            titlePaint.textSize = 36f
            canvas.drawText(timeStr, 42f, rect.centerY() + 13f, titlePaint)
            titlePaint.textSize = 38f

            // Center: Gamepad grab & App concurrency status
            val grabText = if (gamepadGrabbed) "手柄独占已接管" else "手柄焦点模式"
            val centerText = "$grabText  ·  渲染中 $activeApps/$maxApps"
            labelPaint.color = theme.accentColor
            val cw = labelPaint.measureText(centerText)
            canvas.drawText(centerText, rect.centerX() - cw / 2f, rect.centerY() + 9f, labelPaint)

            // Right: Wi-Fi, BT, Battery
            val rightText = "Wi-Fi:${if (wifiOn) "开" else "关"}   BT:${if (btOn) "开" else "关"}   电量 $batteryPct%"
            labelPaint.color = theme.textPrimary
            val rw = labelPaint.measureText(rightText)
            canvas.drawText(rightText, rect.right - rw - 42f, rect.centerY() + 9f, labelPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 6. PERSISTENT BOTTOM GAMEPAD HINT BAR ====================

    fun renderBottomHintBar(panel: VrPanel, hintText: String) {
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

            labelPaint.color = theme.textPrimary
            val trimmed = TextUtils.ellipsize(hintText, labelPaint, rect.width() - 56f, TextUtils.TruncateAt.END).toString()
            val tw = labelPaint.measureText(trimmed)
            canvas.drawText(trimmed, rect.centerX() - tw / 2f, rect.centerY() + 9f, labelPaint)
        } finally {
            surface.unlockCanvasAndPost(canvas)
            panel.hasNewFrame = true
            panel.needsCanvasRedraw = false
        }
    }

    // ==================== 7. VR SOFT KEYBOARD (Hardware KeyEvent Emulation -> System Chinese IME) ====================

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

            // Compact header explaining hardware keyboard -> Chinese IME integration
            fillPaint.color = theme.headerBg
            canvas.drawRect(0f, 0f, panel.widthPx.toFloat(), 58f, fillPaint)
            labelPaint.color = theme.accentColor
            canvas.drawText("VR 软键盘 (模拟物理键盘直连系统中文输入法 · 数字1-5可选候选词)", 28f, 38f, labelPaint)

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
