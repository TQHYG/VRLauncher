package com.tqhyg.vrlauncher.input

import android.content.Context
import android.content.SharedPreferences

/**
 * All logical Xbox/VRLauncher actions that can be bound to raw Linux evdev keys or axes.
 *
 * @param promptHint Explicit step-by-step instruction shown during key/axis binding.
 * @param isAxis True for analog stick / hat axes.
 * @param isTrigger True for LT / RT (accepts either ABS analog trigger axis OR digital KEY).
 * @param expectedSign Expected centered sign (+1 or -1) when the user follows promptHint on a stick/hat axis,
 *                     0 if not applicable. Used to auto-detect axis inversion.
 */
enum class GamepadAction(
    val key: String,
    val label: String,
    val desc: String,
    val promptHint: String,
    val isAxis: Boolean = false,
    val isTrigger: Boolean = false,
    val expectedSign: Int = 0
) {
    BTN_A("btn_a", "A 键", "返回 / 确认", "请按下【A 键】"),
    BTN_B("btn_b", "B 键", "确认 / 返回", "请按下【B 键】"),
    BTN_X("btn_x", "X 键", "设置 / 长按关闭", "请按下【X 键】"),
    BTN_Y("btn_y", "Y 键", "应用菜单 / 手柄移交", "请按下【Y 键】"),
    BTN_LB("btn_lb", "LB 左肩键", "向左切面板", "请按下【LB 左肩键】"),
    BTN_RB("btn_rb", "RB 右肩键", "向右切面板", "请按下【RB 右肩键】"),
    BTN_LT("btn_lt", "LT 左扳机", "快捷轮盘", "请将【LT 左扳机】按到底", isTrigger = true),
    BTN_RT("btn_rt", "RT 右扳机", "鼠标点击 / 拖拽", "请将【RT 右扳机】按到底", isTrigger = true),
    BTN_LS("btn_ls", "LS 左摇杆按下", "呼出/收起软键盘", "请垂直按下【左摇杆 LS】"),
    BTN_RS("btn_rs", "RS 右摇杆按下", "视角回正", "请垂直按下【右摇杆 RS】"),
    BTN_SELECT("btn_select", "Select / View", "全景概览", "请按下【Select / View 键】"),
    BTN_START("btn_start", "Start / Menu", "主页 / 长按控制中心或恢复手柄", "请按下【Start / Menu 键】"),
    BTN_HOME("btn_home", "Home / 西瓜键", "移交时恢复手柄控制（屏蔽系统主页）", "请按下【Xbox Home / 西瓜键】"),
    AXIS_LX("axis_lx", "左摇杆 X 轴", "鼠标左右", "请将【左摇杆】向右推到底", isAxis = true, expectedSign = 1),
    AXIS_LY("axis_ly", "左摇杆 Y 轴", "鼠标上下", "请将【左摇杆】向上推到底", isAxis = true, expectedSign = -1),
    AXIS_RX("axis_rx", "右摇杆 X 轴", "水平滚动", "请将【右摇杆】向右推到底", isAxis = true, expectedSign = 1),
    AXIS_RY("axis_ry", "右摇杆 Y 轴", "垂直滚动", "请将【右摇杆】向上推到底", isAxis = true, expectedSign = -1),
    AXIS_HAT_X("axis_hat_x", "十字键水平", "左右导航", "请按下【十字键 → 右】", isAxis = true, expectedSign = 1),
    AXIS_HAT_Y("axis_hat_y", "十字键垂直", "上下导航", "请按下【十字键 ↑ 上】", isAxis = true, expectedSign = -1)
}

enum class EvdevSourceType {
    KEY,
    ABS_AXIS
}

data class EvdevBinding(
    val sourceType: EvdevSourceType,
    val linuxCode: Int,
    val inverted: Boolean = false
) {
    fun formatLabel(): String {
        val name = if (sourceType == EvdevSourceType.KEY) {
            linuxKeyName(linuxCode)
        } else {
            linuxAbsName(linuxCode)
        }
        val inv = if (inverted) " [反向]" else ""
        return "${if (sourceType == EvdevSourceType.KEY) "KEY" else "ABS"} $linuxCode ($name)$inv"
    }

    companion object {
        fun linuxKeyName(code: Int): String = when (code) {
            102 -> "KEY_HOME"
            158 -> "KEY_BACK"
            172 -> "KEY_HOMEPAGE"
            304 -> "BTN_SOUTH/A"
            305 -> "BTN_EAST/B"
            306 -> "BTN_C"
            307 -> "BTN_NORTH/X"
            308 -> "BTN_WEST/Y"
            309 -> "BTN_Z"
            310 -> "BTN_TL/LB"
            311 -> "BTN_TR/RB"
            312 -> "BTN_TL2/LT"
            313 -> "BTN_TR2/RT"
            314 -> "BTN_SELECT"
            315 -> "BTN_START"
            316 -> "BTN_MODE"
            317 -> "BTN_THUMBL/LS"
            318 -> "BTN_THUMBR/RS"
            544 -> "BTN_DPAD_UP"
            545 -> "BTN_DPAD_DOWN"
            546 -> "BTN_DPAD_LEFT"
            547 -> "BTN_DPAD_RIGHT"
            else -> "CODE_$code"
        }

        fun linuxAbsName(code: Int): String = when (code) {
            0 -> "ABS_X"
            1 -> "ABS_Y"
            2 -> "ABS_Z"
            3 -> "ABS_RX"
            4 -> "ABS_RY"
            5 -> "ABS_RZ"
            9 -> "ABS_GAS"
            10 -> "ABS_BRAKE"
            16 -> "ABS_HAT0X"
            17 -> "ABS_HAT0Y"
            else -> "ABS_$code"
        }
    }
}

/**
 * Persistent user-customizable mapping from raw Linux evdev key/axis codes to VRLauncher GamepadActions.
 */
class GamepadMapping(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getBinding(action: GamepadAction): EvdevBinding {
        val typeStr = prefs.getString("${action.key}_type", null)
        val code = prefs.getInt("${action.key}_code", -1)
        val inv = prefs.getBoolean("${action.key}_inv", false)
        if (typeStr != null && code >= 0) {
            val type = if (typeStr == "ABS") EvdevSourceType.ABS_AXIS else EvdevSourceType.KEY
            return EvdevBinding(type, code, inv)
        }
        return defaultBinding(action)
    }

    fun getHomeLinuxCode(): Int {
        val b = getBinding(GamepadAction.BTN_HOME)
        return if (b.sourceType == EvdevSourceType.KEY && b.linuxCode > 0) b.linuxCode else 316
    }

    fun getStartLinuxCode(): Int {
        val b = getBinding(GamepadAction.BTN_START)
        return if (b.sourceType == EvdevSourceType.KEY && b.linuxCode > 0) b.linuxCode else 315
    }

    fun setBinding(action: GamepadAction, binding: EvdevBinding) {
        prefs.edit()
            .putString("${action.key}_type", if (binding.sourceType == EvdevSourceType.ABS_AXIS) "ABS" else "KEY")
            .putInt("${action.key}_code", binding.linuxCode)
            .putBoolean("${action.key}_inv", binding.inverted)
            .apply()
    }

    fun resetAllToDefaults() {
        prefs.edit().clear().apply()
    }

    fun findActionForKey(linuxCode: Int): GamepadAction? {
        for (action in GamepadAction.entries) {
            if (action.isAxis) continue
            val b = getBinding(action)
            if (b.sourceType == EvdevSourceType.KEY && b.linuxCode == linuxCode) {
                return action
            }
        }
        return null
    }

    fun findActionsForAxis(linuxCode: Int): List<Pair<GamepadAction, EvdevBinding>> {
        val result = mutableListOf<Pair<GamepadAction, EvdevBinding>>()
        for (action in GamepadAction.entries) {
            val b = getBinding(action)
            if (b.sourceType == EvdevSourceType.ABS_AXIS && b.linuxCode == linuxCode) {
                result.add(Pair(action, b))
            }
        }
        return result
    }

    companion object {
        private const val PREFS_NAME = "vrlauncher_gamepad_map"

        fun defaultBinding(action: GamepadAction): EvdevBinding = when (action) {
            GamepadAction.BTN_A -> EvdevBinding(EvdevSourceType.KEY, 304)
            GamepadAction.BTN_B -> EvdevBinding(EvdevSourceType.KEY, 305)
            GamepadAction.BTN_X -> EvdevBinding(EvdevSourceType.KEY, 307)
            GamepadAction.BTN_Y -> EvdevBinding(EvdevSourceType.KEY, 308)
            GamepadAction.BTN_LB -> EvdevBinding(EvdevSourceType.KEY, 310)
            GamepadAction.BTN_RB -> EvdevBinding(EvdevSourceType.KEY, 311)
            GamepadAction.BTN_LT -> EvdevBinding(EvdevSourceType.ABS_AXIS, 10) // ABS_BRAKE
            GamepadAction.BTN_RT -> EvdevBinding(EvdevSourceType.ABS_AXIS, 9)  // ABS_GAS
            GamepadAction.BTN_LS -> EvdevBinding(EvdevSourceType.KEY, 317)
            GamepadAction.BTN_RS -> EvdevBinding(EvdevSourceType.KEY, 318)
            GamepadAction.BTN_SELECT -> EvdevBinding(EvdevSourceType.KEY, 158) // KEY_BACK (Xbox BLE View)
            GamepadAction.BTN_START -> EvdevBinding(EvdevSourceType.KEY, 315)
            GamepadAction.BTN_HOME -> EvdevBinding(EvdevSourceType.KEY, 316)  // BTN_MODE (Xbox Home / Guide)
            GamepadAction.AXIS_LX -> EvdevBinding(EvdevSourceType.ABS_AXIS, 0)
            GamepadAction.AXIS_LY -> EvdevBinding(EvdevSourceType.ABS_AXIS, 1)
            GamepadAction.AXIS_RX -> EvdevBinding(EvdevSourceType.ABS_AXIS, 2)
            GamepadAction.AXIS_RY -> EvdevBinding(EvdevSourceType.ABS_AXIS, 5)
            GamepadAction.AXIS_HAT_X -> EvdevBinding(EvdevSourceType.ABS_AXIS, 16)
            GamepadAction.AXIS_HAT_Y -> EvdevBinding(EvdevSourceType.ABS_AXIS, 17)
        }
    }
}
