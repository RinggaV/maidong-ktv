package com.local.ktv

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

/** Four-column singer grid matching the original OTT singer page. */
class SingerGridAdapter(
    private val context: Context,
    private val singers: List<Array<String?>>,
    private val onSingerClick: (Array<String?>) -> Unit,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density

    private class TileHolder(
        val root: LinearLayout,
        val avatar: ImageView,
        val name: TextView,
    ) {
        var boundSinger: Array<String?>? = null
    }

    private class RowHolder(
        val root: LinearLayout,
        val tiles: Array<TileHolder>,
    )

    override fun getCount(): Int = ceil(singers.size / COLUMN_COUNT.toDouble()).toInt()
    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val holder = (convertView?.tag as? RowHolder) ?: createRowHolder()
        for (column in 0 until COLUMN_COUNT) {
            val tile = holder.tiles[column]
            val singer = singers.getOrNull(position * COLUMN_COUNT + column)
            if (singer == null) {
                tile.boundSinger = null
                tile.root.visibility = View.INVISIBLE
                tile.root.isFocusable = false
                tile.root.isClickable = false
            } else {
                tile.boundSinger = singer
                tile.root.visibility = View.VISIBLE
                tile.root.isFocusable = true
                tile.root.isClickable = true
                val name = singer.getOrNull(1).orEmpty()
                tile.name.text = name
                tile.root.setAccessibleFocus("focus:singer:${singer.getOrNull(0) ?: name}", "歌星，$name")
                SingerAvatarLoader.load(tile.avatar, singer.getOrNull(5), R.drawable.ic_singer_placeholder)
            }
        }
        return holder.root
    }

    private fun createRowHolder(): RowHolder {
        val rowHeight = dp(145)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = AbsListView.LayoutParams(AbsListView.LayoutParams.MATCH_PARENT, rowHeight)
        }
        val tiles = Array(COLUMN_COUNT) {
            val avatar = ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.CENTER_CROP
                // Android 4.4 不支持 outline 圆形裁剪, UiCompat 内部按版本跳过(退化为方形头像)。
                UiCompat.applyCircleOutline(this)
            }
            val name = TextView(context).apply {
                textSize = 16f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                isFocusable = true
                isClickable = true
                addView(avatar, LinearLayout.LayoutParams(dp(88), dp(88)).apply { topMargin = dp(21) })
                addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(30)).apply { topMargin = dp(4) })
                setOnTouchListener { view, event ->
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> view.animate().scaleX(0.94f).scaleY(0.94f).setDuration(90L).start()
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                            view.animate().scaleX(1f).scaleY(1f).setDuration(120L).start()
                    }
                    false
                }
                TvFocusStyler.install(this)
            }
            val tile = TileHolder(root, avatar, name)
            root.setOnClickListener { tile.boundSinger?.let(onSingerClick) }
            row.addView(root, LinearLayout.LayoutParams(0, rowHeight, 1f))
            tile
        }
        return RowHolder(row, tiles).also { row.tag = it }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        private const val COLUMN_COUNT = 4
    }
}
