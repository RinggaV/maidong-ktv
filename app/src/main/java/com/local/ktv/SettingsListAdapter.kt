package com.local.ktv

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.Switch
import android.widget.TextView

data class SettingsEntry(
    val icon: Int,
    val title: String,
    var subtitle: String = "",
    val actionText: String = "设置",
    val checked: Boolean? = null,
    val action: () -> Unit,
)

class SettingsListAdapter(
    private val context: Context,
    private val entries: List<SettingsEntry>,
    private val topFocusId: Int = View.NO_ID,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density
    private val actionIds = IntArray(entries.size) { View.generateViewId() }
    val firstActionId: Int
        get() = actionIds.firstOrNull() ?: View.NO_ID

    private class RowHolder(
        val root: LinearLayout,
        val icon: ImageView,
        val title: TextView,
        val subtitle: TextView,
        val switchView: Switch?,
        val buttonView: TextView?,
    ) {
        var boundEntry: SettingsEntry? = null
    }

    override fun getViewTypeCount(): Int = 2
    override fun getItemViewType(position: Int): Int = if (entries[position].checked != null) 0 else 1

    override fun getCount(): Int = entries.size
    override fun getItem(position: Int): Any = entries[position]
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val entry = entries[position]
        val isSwitch = entry.checked != null
        val holder = (convertView?.tag as? RowHolder) ?: createRowHolder(isSwitch)
        holder.boundEntry = entry
        holder.icon.setImageResource(entry.icon)
        holder.title.text = entry.title
        if (entry.subtitle.isNotEmpty()) {
            holder.subtitle.visibility = View.VISIBLE
            holder.subtitle.text = entry.subtitle
        } else {
            holder.subtitle.visibility = View.GONE
        }
        val upId = when {
            position == 0 -> topFocusId
            else -> actionIds[position - 1]
        }
        val downId = if (position < entries.lastIndex) actionIds[position + 1] else View.NO_ID
        val subtitleDesc = entry.subtitle.takeIf(String::isNotEmpty)?.let { "，$it" }.orEmpty()
        if (isSwitch) {
            val sw = holder.switchView!!
            val checked = entry.checked == true
            sw.id = actionIds[position]
            sw.nextFocusUpId = upId
            sw.nextFocusDownId = downId
            if (sw.isChecked != checked) sw.isChecked = checked
            sw.setAccessibleFocus(
                "focus:settings:${entry.title}",
                "${entry.title}$subtitleDesc，${if (checked) "已开启" else "已关闭"}",
            )
        } else {
            val btn = holder.buttonView!!
            btn.id = actionIds[position]
            btn.nextFocusUpId = upId
            btn.nextFocusDownId = downId
            btn.text = entry.actionText
            btn.setAccessibleFocus(
                "focus:settings:${entry.title}",
                "${entry.title}$subtitleDesc，${entry.actionText}",
            )
        }
        return holder.root
    }

    private fun createRowHolder(isSwitch: Boolean): RowHolder {
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_INSIDE
        }
        val title = label(16, Color.WHITE)
        val subtitle = label(14, Color.rgb(193, 193, 193))
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        var switchView: Switch? = null
        var buttonView: TextView? = null
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            setBackgroundResource(R.drawable.ott_bg_item)
            isFocusable = false
            isClickable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(textCol, LinearLayout.LayoutParams(0, dp(72), 1f).apply { marginStart = dp(10) })
            if (isSwitch) {
                val sw = Switch(context).apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) showText = false
                    isFocusable = true
                    isFocusableInTouchMode = false
                    TvFocusStyler.installAction(this)
                }
                switchView = sw
                addView(sw, LinearLayout.LayoutParams(dp(70), dp(42)))
            } else {
                val btn = label(16, Color.WHITE).apply {
                    gravity = Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_btn_glass)
                    isFocusable = true
                    isFocusableInTouchMode = false
                    isClickable = true
                    TvFocusStyler.install(this)
                }
                buttonView = btn
                addView(btn, LinearLayout.LayoutParams(dp(130), dp(33)))
            }
        }
        val holder = RowHolder(root, icon, title, subtitle, switchView, buttonView)
        switchView?.setOnClickListener { view ->
            holder.boundEntry?.action?.invoke()
            view.post { view.requestFocus() }
        }
        buttonView?.setOnClickListener { holder.boundEntry?.action?.invoke() }
        root.tag = holder
        return holder
    }

    fun requestInitialFocus(list: ListView, onTargetReady: (View) -> Unit = {}) {
        requestFocusAt(list, 0, onTargetReady)
    }

    /** 原位更新某条目的副标题(如异步统计完成后回填), 复用 ViewHolder 不丢焦点。 */
    fun updateSubtitle(title: String, newSubtitle: String) {
        val index = entries.indexOfFirst { it.title == title }
        if (index < 0) return
        val entry = entries[index]
        if (entry.subtitle == newSubtitle) return
        entry.subtitle = newSubtitle
        notifyDataSetChanged()
    }

    fun positionForMarker(marker: String): Int? {
        val prefix = "focus:settings:"
        if (!marker.startsWith(prefix)) return null
        val title = marker.removePrefix(prefix)
        return entries.indexOfFirst { it.title == title }.takeIf { it >= 0 }
    }

    fun requestFocusAt(list: ListView, position: Int, onTargetReady: (View) -> Unit = {}) {
        if (position !in entries.indices) return
        list.itemsCanFocus = true
        list.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        list.setSelection(position)
        list.post {
            val rowIndex = position - list.firstVisiblePosition
            val row = list.getChildAt(rowIndex) as? ViewGroup
            row?.getChildAt(row.childCount - 1)?.let {
                onTargetReady(it)
                if (it.requestFocus() || it.requestFocusFromTouch()) {
                    it.refreshDrawableState()
                    it.jumpDrawablesToCurrentState()
                    it.invalidate()
                }
            }
        }
    }

    private fun label(size: Int, color: Int) = TextView(context).apply {
        textSize = size.toFloat()
        setTextColor(color)
        gravity = Gravity.CENTER_VERTICAL
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
