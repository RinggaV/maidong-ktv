package com.local.ktv

import android.content.Context
import android.graphics.Color
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

class QuickSearchAdapter(
    private val context: Context,
    private val singers: List<Array<String?>>,
    private val songs: List<Song>,
    private val onSingerClick: (Array<String?>) -> Unit,
    private val onSongClick: (Song) -> Unit,
    private val onSongMore: (Song) -> Unit,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density
    private val songRows = ceil(songs.size / 2.0).toInt()

    private class SingerTileHolder(
        val root: LinearLayout,
        val avatar: ImageView,
        val name: TextView,
    ) {
        var boundSinger: Array<String?>? = null
    }

    private class SingerRowHolder(
        val root: LinearLayout,
        val tiles: Array<SingerTileHolder>,
    )

    private class SongCellHolder(
        val root: LinearLayout,
        val title: TextView,
        val singer: TextView,
    ) {
        var boundSong: Song? = null
    }

    private class SongRowHolder(
        val root: LinearLayout,
        val cells: Array<SongCellHolder>,
    )

    override fun getViewTypeCount(): Int = 2
    override fun getItemViewType(position: Int): Int = if (singers.isNotEmpty() && position == 0) 0 else 1

    override fun getCount(): Int = (if (singers.isEmpty()) 0 else 1) + songRows
    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        if (getItemViewType(position) == 0) return bindSingerRow(convertView)
        val songRow = position - if (singers.isEmpty()) 0 else 1
        return bindSongRow(songRow, convertView)
    }

    private fun bindSingerRow(convertView: View?): View {
        val holder = (convertView?.tag as? SingerRowHolder) ?: createSingerRowHolder()
        for (i in 0 until 4) {
            val tile = holder.tiles[i]
            val singer = singers.getOrNull(i)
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

    private fun createSingerRowHolder(): SingerRowHolder {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val tiles = Array(4) {
            val avatar = ImageView(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                scaleType = ImageView.ScaleType.CENTER_CROP
                // Android 4.4 不支持 outline 圆形裁剪, UiCompat 内部按版本跳过(退化为方形头像)。
                UiCompat.applyCircleOutline(this)
            }
            val name = TextView(context).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                isClickable = true
                isFocusable = true
                addView(avatar, LinearLayout.LayoutParams(dp(88), dp(88)).apply { topMargin = dp(5) })
                addView(name, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(32)))
                installPress(this)
                TvFocusStyler.install(this)
            }
            val tile = SingerTileHolder(root, avatar, name)
            root.setOnClickListener { tile.boundSinger?.let(onSingerClick) }
            row.addView(root, LinearLayout.LayoutParams(0, dp(132), 1f))
            tile
        }
        return SingerRowHolder(row, tiles).also { row.tag = it }
    }

    private fun bindSongRow(songRow: Int, convertView: View?): View {
        val holder = (convertView?.tag as? SongRowHolder) ?: createSongRowHolder()
        for (column in 0 until 2) {
            val cell = holder.cells[column]
            val song = songs.getOrNull(songRow * 2 + column)
            if (song == null) {
                cell.boundSong = null
                cell.root.visibility = View.INVISIBLE
                cell.root.isFocusable = false
                cell.root.isClickable = false
            } else {
                cell.boundSong = song
                cell.root.visibility = View.VISIBLE
                cell.root.isFocusable = true
                cell.root.isClickable = true
                cell.title.text = song.title.orEmpty()
                cell.singer.text = song.singer.orEmpty()
                val marker = "focus:song:${song.id ?: song.dbId ?: song.filename ?: "${song.title}|${song.singer}"}"
                cell.root.setAccessibleFocus(
                    marker,
                    "歌曲，${song.title.orEmpty()}，歌手，${song.singer.orEmpty()}，双击点歌，长按查看更多",
                )
            }
        }
        return holder.root
    }

    private fun createSongRowHolder(): SongRowHolder {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val cells = Array(2) {
            val title = TextView(context).apply {
                textSize = 16f
                setTextColor(Color.WHITE)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val singer = TextView(context).apply {
                textSize = 12f
                setTextColor(Color.rgb(193, 193, 193))
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            val textBox = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
                addView(singer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            }
            val more = ImageView(context).apply {
                setImageResource(R.drawable.ott_ic_more)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isClickable = false
                isFocusable = false
            }
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(3), dp(2), dp(3))
                setBackgroundResource(R.drawable.ott_bg_item)
                isClickable = true
                isFocusable = true
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                addView(textBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
                addView(more, LinearLayout.LayoutParams(dp(40), dp(40)))
                installPress(this)
                TvFocusStyler.install(this)
            }
            val cell = SongCellHolder(root, title, singer)
            root.setOnClickListener { cell.boundSong?.let(onSongClick) }
            root.setOnLongClickListener { cell.boundSong?.let(onSongMore); true }
            row.addView(
                root,
                LinearLayout.LayoutParams(0, dp(60), 1f).apply {
                    setMargins(dp(3), dp(2), dp(3), dp(2))
                },
            )
            cell
        }
        return SongRowHolder(row, cells).also { row.tag = it }
    }

    private fun installPress(view: View) {
        view.setOnTouchListener { target, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> target.animate().scaleX(0.97f).scaleY(0.97f).alpha(0.86f).setDuration(70L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120L).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}
