package com.limelight.preferences

import android.app.AlertDialog
import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.TextView
import android.widget.Toast
import androidx.preference.Preference
import androidx.preference.PreferenceViewHolder
import com.limelight.R
import com.limelight.binding.input.Ds5TouchpadMapping

/**
 * 手柄设置里的「DS5 触摸板按下映射」一行：左侧标题，右侧两个映射槽。
 *
 * 点击槽位后按下一个手柄按键即完成映射；映射已存在时长按槽位可清除。
 */
class Ds5TouchpadPreference(context: Context, attrs: AttributeSet?) : Preference(context, attrs) {

    private var slot1View: TextView? = null
    private var slot2View: TextView? = null

    init {
        // 不自定义整行布局：沿用应用统一的紧凑 preference 布局，
        // 这样标题/描述/右控件的对齐与其他设置项完全一致，只替换右侧控件。
        widgetLayoutResource = R.layout.preference_widget_ds5_touchpad_map
        isPersistent = false
        isSelectable = false
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)

        val itemView = holder.itemView
        slot1View = itemView.findViewById(R.id.ds5_touchpad_slot1)
        slot2View = itemView.findViewById(R.id.ds5_touchpad_slot2)

        slot1View?.setOnClickListener { beginCapture(1) }
        slot2View?.setOnClickListener { beginCapture(2) }
        slot1View?.setOnLongClickListener { clearSlot(1); true }
        slot2View?.setOnLongClickListener { clearSlot(2); true }

        updateSlotLabel(slot1View, 1)
        updateSlotLabel(slot2View, 2)
    }

    private fun updateSlotLabel(view: TextView?, slot: Int) {
        if (view == null) return
        val label = Ds5TouchpadMapping.describe(context, slot)
        view.text = label ?: context.getString(R.string.ds5_touchpad_map_unmapped)
    }

    private fun beginCapture(slot: Int) {
        val builder = AlertDialog.Builder(context, R.style.AppDialogStyle)
        builder.setTitle(R.string.ds5_touchpad_map_capture_title)
        builder.setMessage(R.string.ds5_touchpad_map_capture_message)
        builder.setNegativeButton(android.R.string.cancel, null)
        if (Ds5TouchpadMapping.getSpec(context, slot) != null) {
            builder.setNeutralButton(R.string.ds5_touchpad_map_clear) { _, _ -> clearSlot(slot) }
        }

        val dialog = builder.create()
        dialog.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                    event.repeatCount == 0 &&
                    keyCode != KeyEvent.KEYCODE_BACK) {
                Ds5TouchpadMapping.save(context, slot, event)
                dialog.dismiss()
                updateSlotLabel(if (slot == 1) slot1View else slot2View, slot)
                Toast.makeText(
                        context,
                        context.getString(R.string.ds5_touchpad_map_saved,
                                Ds5TouchpadMapping.describe(context, slot) ?: ""),
                        Toast.LENGTH_SHORT
                ).show()
                true
            } else {
                false
            }
        }
        dialog.show()
    }

    private fun clearSlot(slot: Int) {
        Ds5TouchpadMapping.clear(context, slot)
        updateSlotLabel(if (slot == 1) slot1View else slot2View, slot)
        Toast.makeText(context, R.string.ds5_touchpad_map_cleared, Toast.LENGTH_SHORT).show()
    }
}
