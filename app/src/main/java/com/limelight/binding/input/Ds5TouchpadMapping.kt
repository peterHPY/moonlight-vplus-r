package com.limelight.binding.input

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.preference.PreferenceManager

/**
 * 「DS5 触摸板按下」的用户按键映射，最多两个槽位。
 *
 * 存储格式为 `k:<keyCode>`（普通按键）或 `s:<scanCode>`（KEYCODE_UNKNOWN 的背键），
 * 两个槽位相互独立，只映射其中一个也可以正常工作。
 */
object Ds5TouchpadMapping {

    private const val PREF_SLOT_1 = "ds5_touchpad_map_slot1"
    private const val PREF_SLOT_2 = "ds5_touchpad_map_slot2"

    private fun prefs(context: Context): SharedPreferences =
            PreferenceManager.getDefaultSharedPreferences(context)

    private fun keyForSlot(slot: Int): String =
            if (slot == 1) PREF_SLOT_1 else PREF_SLOT_2

    fun getSpec(context: Context, slot: Int): String? =
            prefs(context).getString(keyForSlot(slot), null)?.takeIf { it.isNotEmpty() }

    fun hasAny(context: Context): Boolean =
            getSpec(context, 1) != null || getSpec(context, 2) != null

    fun save(context: Context, slot: Int, event: KeyEvent) {
        val spec = if (event.keyCode == KeyEvent.KEYCODE_UNKNOWN) {
            "s:" + event.scanCode
        } else {
            "k:" + event.keyCode
        }
        prefs(context).edit().putString(keyForSlot(slot), spec).apply()
    }

    fun clear(context: Context, slot: Int) {
        prefs(context).edit().remove(keyForSlot(slot)).apply()
    }

    /** 该按键事件是否命中任一映射槽位。 */
    fun matches(context: Context, event: KeyEvent): Boolean =
            matchSpec(getSpec(context, 1), event) || matchSpec(getSpec(context, 2), event)

    private fun matchSpec(spec: String?, event: KeyEvent): Boolean {
        spec ?: return false
        val sep = spec.indexOf(':')
        if (sep <= 0) return false
        val kind = spec.substring(0, sep)
        val value = spec.substring(sep + 1).toIntOrNull() ?: return false
        return when (kind) {
            "k" -> event.keyCode == value
            "s" -> event.keyCode == KeyEvent.KEYCODE_UNKNOWN && event.scanCode == value
            else -> false
        }
    }

    /** 把已保存的映射转换成显示用的按键名字。 */
    fun describe(context: Context, slot: Int): String? = describeSpec(getSpec(context, slot))

    private fun describeSpec(spec: String?): String? {
        spec ?: return null
        val sep = spec.indexOf(':')
        if (sep <= 0) return null
        val kind = spec.substring(0, sep)
        val value = spec.substring(sep + 1).toIntOrNull() ?: return null
        return when (kind) {
            "s" -> when (value) {
                0x2c4 -> "P1"
                0x2c5 -> "P2"
                0x2c6 -> "P3"
                0x2c7 -> "P4"
                else -> "Scan " + value
            }
            "k" -> labelForKeyCode(value)
            else -> null
        }
    }

    private fun labelForKeyCode(keyCode: Int): String = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> "A"
        KeyEvent.KEYCODE_BUTTON_B -> "B"
        KeyEvent.KEYCODE_BUTTON_X -> "X"
        KeyEvent.KEYCODE_BUTTON_Y -> "Y"
        KeyEvent.KEYCODE_BUTTON_L1 -> "L1"
        KeyEvent.KEYCODE_BUTTON_R1 -> "R1"
        KeyEvent.KEYCODE_BUTTON_L2 -> "L2"
        KeyEvent.KEYCODE_BUTTON_R2 -> "R2"
        KeyEvent.KEYCODE_BUTTON_THUMBL -> "L3"
        KeyEvent.KEYCODE_BUTTON_THUMBR -> "R3"
        KeyEvent.KEYCODE_BUTTON_START -> "Start"
        KeyEvent.KEYCODE_BUTTON_SELECT -> "Select"
        KeyEvent.KEYCODE_BUTTON_MODE -> "Mode"
        KeyEvent.KEYCODE_BUTTON_1 -> "Touchpad"
        KeyEvent.KEYCODE_BUTTON_2 -> "Touchpad2"
        KeyEvent.KEYCODE_BUTTON_3 -> "Share"
        KeyEvent.KEYCODE_BUTTON_Z -> "L4"
        KeyEvent.KEYCODE_BUTTON_C -> "R4"
        else -> KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
    }
}
