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
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlin.math.ceil

data class SongRowState(
    val current: Boolean = false,
    val queued: Boolean = false,
    val local: Boolean = false,
    val downloading: Boolean = false,
    val failed: Boolean = false,
    val paused: Boolean = false,
    val progress: Int = 0,
)

class SongListCallbacks(
    val onPrimary: (Song) -> Unit,
    val onDownload: (Song) -> Unit,
    val onMore: (Song) -> Unit,
    val onTop: (Song) -> Unit,
    val onDelete: (Song) -> Unit,
    val onPauseResume: (Song) -> Unit,
)

/** Stateful row renderer based on the original OTT song/rank/order/download layouts. */
class SongListAdapter(
    private val context: Context,
    private val songs: List<Song>,
    private val mode: String,
    private val pageOffset: Int,
    private val previousPageFocusId: Int,
    private val nextPageFocusId: Int,
    private val stateFor: (Song) -> SongRowState,
    private val callbacks: SongListCallbacks,
    private val initialRowHeightPx: Int = 0,
    private val rowsPerPage: Int = 0,
) : BaseAdapter() {
    private val density = context.resources.displayMetrics.density
    private val columns = if (mode in SINGLE_COLUMN_MODES) 1 else 2
    private val cardIds = HashMap<String, Int>(songs.size * 2)

    /** 当前行高(px)。0 = 保持内容自然高度(滚动列表用)。 */
    var rowHeightPx: Int = initialRowHeightPx
        private set

    /**
     * 让行高铺满可用高度: 把列表可视高度按每页行数均分(分页列表专用)。
     * 超出 min/max 范围时收敛, 避免过小/过大。滚动列表(rowsPerPage<=0)忽略。
     */
    fun fitRowHeight(availableHeightPx: Int) {
        if (rowsPerPage <= 0 || availableHeightPx <= 0) return
        val minPx = dp(52)
        val maxPx = dp(160)
        val fitted = (availableHeightPx / rowsPerPage).coerceIn(minPx, maxPx)
        if (fitted != rowHeightPx) {
            rowHeightPx = fitted
            notifyDataSetChanged()
        }
    }

    private fun cardId(index: Int): Int = cardIds.getOrPut(songKey(songs[index])) { View.generateViewId() }

    override fun getCount(): Int = ceil(songs.size / columns.toDouble()).toInt()
    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int): Long = songKey(songs[position * columns]).hashCode().toLong()
    override fun hasStableIds(): Boolean = true

    fun matches(renderMode: String, renderPageOffset: Int): Boolean =
        mode == renderMode && pageOffset == renderPageOffset

    fun adapterPositionFor(focusMarker: String): Int? {
        val key = focusMarker.removePrefix(FOCUS_PREFIX)
        val index = songs.indexOfFirst { songKey(it) == key }
        return index.takeIf { it >= 0 }?.div(columns)
    }

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = if (columns == 1) {
            bindSingleRow(position, convertView)
        } else {
            bindTwoColumnRow(position, convertView)
        }
        // 分页列表: 让整行背景铺满均分行高; 滚动列表保持自然高度。
        if (rowHeightPx > 0) {
            val lp = view.layoutParams as? AbsListView.LayoutParams
            if (lp == null || lp.height != rowHeightPx) {
                view.layoutParams = AbsListView.LayoutParams(
                    AbsListView.LayoutParams.MATCH_PARENT,
                    rowHeightPx,
                )
            }
        }
        return view
    }

    // ─── ViewHolder 复用实现 ─────────────────────────────────────────────

    private class CatalogCellHolder(
        val root: LinearLayout,
        val title: TextView,
        val singer: TextView,
        val statusIcon: ImageView,
        val moreIcon: ImageView,
    ) {
        var boundSong: Song? = null
    }

    private class TwoColRowHolder(
        val root: LinearLayout,
        val cells: Array<CatalogCellHolder>,
    )

    private class RankRowHolder(
        val root: LinearLayout,
        val badgeIcon: ImageView,
        val badgeText: TextView,
        val title: TextView,
        val singer: TextView,
        val statusIcon: ImageView,
    ) {
        var boundSong: Song? = null
    }

    private class OrderedRowHolder(
        val root: LinearLayout,
        val playingIcon: ImageView,
        val indexText: TextView,
        val title: TextView,
        val singer: TextView,
        val topBtn: ImageView,
        val deleteBtn: ImageView,
    ) {
        var boundSong: Song? = null
    }

    private class DownloadRowHolder(
        val root: LinearLayout,
        val indexText: TextView,
        val title: TextView,
        val singer: TextView,
        val progressBar: ProgressBar,
        val actionBtn: ImageView,
        val deleteBtn: ImageView,
    ) {
        var boundSong: Song? = null
        var actionMode: Int = 0 // 0=none, 1=pauseResume, 2=play
    }

    private class SangRowHolder(
        val root: LinearLayout,
        val indexText: TextView,
        val title: TextView,
        val singer: TextView,
        val orderBtn: ImageView,
    ) {
        var boundSong: Song? = null
    }

    private fun bindTwoColumnRow(position: Int, convertView: View?): View {
        val holder = (convertView?.tag as? TwoColRowHolder) ?: createTwoColumnRowHolder()
        val lastRow = position == count - 1
        for (column in 0 until 2) {
            val cellHolder = holder.cells[column]
            val index = position * 2 + column
            val song = songs.getOrNull(index)
            if (song == null) {
                cellHolder.boundSong = null
                cellHolder.root.visibility = View.INVISIBLE
                cellHolder.root.isFocusable = false
                cellHolder.root.isClickable = false
            } else {
                cellHolder.root.visibility = View.VISIBLE
                cellHolder.root.isFocusable = true
                cellHolder.root.isClickable = true
                bindCatalogCell(cellHolder, song, index, column, lastRow)
            }
        }
        return holder.root
    }

    private fun createTwoColumnRowHolder(): TwoColRowHolder {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val cells = Array(2) {
            val cell = createCatalogCellHolder()
            row.addView(cell.root, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            cell
        }
        return TwoColRowHolder(row, cells).also { row.tag = it }
    }

    private fun createCatalogCellHolder(): CatalogCellHolder {
        val title = makeText(16, Color.WHITE, Gravity.START or Gravity.CENTER_VERTICAL)
        val singer = makeText(14, Color.rgb(193, 193, 193), Gravity.START or Gravity.CENTER_VERTICAL)
        val statusIcon = makeIcon(R.drawable.ott_ic_download, null)
        val moreIcon = makeIcon(R.drawable.ott_ic_more, null)
        val info = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(singer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(4), 0, dp(4))
            setBackgroundResource(R.drawable.ott_bg_item)
            addView(info, LinearLayout.LayoutParams(0, dp(52), 1f))
            addView(statusIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
            addView(moreIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
            descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            installPressAnimation(this)
        }
        val holder = CatalogCellHolder(root, title, singer, statusIcon, moreIcon)
        root.setOnClickListener { holder.boundSong?.let(callbacks.onPrimary) }
        root.setOnLongClickListener { holder.boundSong?.let(callbacks.onMore); true }
        return holder
    }

    private fun bindCatalogCell(
        holder: CatalogCellHolder,
        song: Song,
        songIndex: Int,
        column: Int,
        lastRow: Boolean,
    ) {
        val state = stateFor(song)
        holder.boundSong = song
        holder.title.text = song.title.orEmpty()
        holder.singer.text = song.singer.orEmpty()
        if (!state.local || state.queued) {
            holder.statusIcon.visibility = View.VISIBLE
            holder.statusIcon.setImageResource(
                if (state.queued) R.drawable.ic_order_song else R.drawable.ott_ic_download,
            )
        } else {
            holder.statusIcon.visibility = View.GONE
        }
        bindSongCardMeta(holder.root, song, songIndex, state)
        holder.root.nextFocusUpId = if (songIndex >= columns) cardId(songIndex - columns) else View.NO_ID
        holder.root.nextFocusLeftId = if (column == 1) cardId(songIndex - 1) else View.NO_ID
        holder.root.nextFocusRightId = if (column == 0 && songIndex + 1 < songs.size) cardId(songIndex + 1) else View.NO_ID
        holder.root.nextFocusDownId = when {
            lastRow -> if (column == 0) previousPageFocusId else nextPageFocusId
            songIndex + columns < songs.size -> cardId(songIndex + columns)
            else -> View.NO_ID
        }
    }

    private fun bindSingleRow(position: Int, convertView: View?): View {
        val song = songs[position]
        val view = when (mode) {
            "rank" -> bindRankRow(song, position, convertView)
            "ordered" -> bindOrderedRow(song, position, convertView)
            "downloads" -> bindDownloadRow(song, position, convertView)
            "sang" -> bindSangRow(song, position, convertView)
            else -> {
                val holder = (convertView?.tag as? CatalogCellHolder) ?: createCatalogCellHolder().also {
                    it.root.tag = it
                }
                bindCatalogCell(holder, song, position, 0, position == count - 1)
                holder.root
            }
        }
        if (position == count - 1) {
            view.nextFocusDownId = previousPageFocusId
        } else if (mode in SINGLE_COLUMN_MODES) {
            view.nextFocusDownId = View.NO_ID
        }
        return view
    }

    private fun bindRankRow(song: Song, index: Int, convertView: View?): View {
        val holder = (convertView?.tag as? RankRowHolder) ?: run {
            val badgeIcon = makeIcon(R.drawable.ic_rank_order_1, null)
            val badgeText = makeText(16, Color.WHITE, Gravity.CENTER)
            val title = makeText(16, Color.WHITE, Gravity.START or Gravity.CENTER_VERTICAL)
            val singer = makeText(16, Color.rgb(193, 193, 193), Gravity.START or Gravity.CENTER_VERTICAL)
            val statusIcon = makeIcon(R.drawable.ott_ic_download, null)
            val moreIcon = makeIcon(R.drawable.ott_ic_more, null)
            val info = createHorizontalSongInfo(title, singer)
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.ott_bg_item)
                addView(badgeIcon, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(badgeText, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(info, LinearLayout.LayoutParams(0, dp(48), 1f))
                addView(statusIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
                addView(moreIcon, LinearLayout.LayoutParams(dp(40), dp(40)))
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                installPressAnimation(this)
            }
            RankRowHolder(root, badgeIcon, badgeText, title, singer, statusIcon).also { h ->
                root.tag = h
                root.setOnClickListener { h.boundSong?.let(callbacks.onPrimary) }
                root.setOnLongClickListener { h.boundSong?.let(callbacks.onMore); true }
            }
        }
        val state = stateFor(song)
        val order = pageOffset + index + 1
        holder.boundSong = song
        if (order <= 3) {
            holder.badgeIcon.visibility = View.VISIBLE
            holder.badgeText.visibility = View.GONE
            holder.badgeIcon.setImageResource(RANK_BADGES[order - 1])
        } else {
            holder.badgeIcon.visibility = View.GONE
            holder.badgeText.visibility = View.VISIBLE
            holder.badgeText.text = order.toString()
        }
        holder.title.text = song.title.orEmpty()
        holder.singer.text = song.singer.orEmpty()
        if (!state.local || state.queued) {
            holder.statusIcon.visibility = View.VISIBLE
            holder.statusIcon.setImageResource(
                if (state.queued) R.drawable.ic_order_song else R.drawable.ott_ic_download,
            )
        } else {
            holder.statusIcon.visibility = View.GONE
        }
        bindSongCardMeta(holder.root, song, index, state)
        return holder.root
    }

    private fun bindOrderedRow(song: Song, index: Int, convertView: View?): View {
        val holder = (convertView?.tag as? OrderedRowHolder) ?: run {
            val playingIcon = makeIcon(R.drawable.ott_ic_playing, null)
            val indexText = makeText(16, Color.WHITE, Gravity.CENTER)
            val title = makeText(16, Color.WHITE, Gravity.START or Gravity.CENTER_VERTICAL)
            val singer = makeText(16, Color.rgb(193, 193, 193), Gravity.START or Gravity.CENTER_VERTICAL)
            val topBtn = makeIcon(R.drawable.ic_add_to_top, {})
            val deleteBtn = makeIcon(R.drawable.ic_delete, {})
            val info = createHorizontalSongInfo(title, singer)
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.ott_bg_download)
                addView(playingIcon, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(indexText, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(info, LinearLayout.LayoutParams(0, dp(48), 1f))
                addView(topBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(deleteBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                installPressAnimation(this)
            }
            OrderedRowHolder(root, playingIcon, indexText, title, singer, topBtn, deleteBtn).also { h ->
                root.tag = h
                root.setOnClickListener { h.boundSong?.let(callbacks.onPrimary) }
                root.setOnLongClickListener { h.boundSong?.let(callbacks.onMore); true }
                topBtn.setOnClickListener { h.boundSong?.let(callbacks.onTop) }
                deleteBtn.setOnClickListener { h.boundSong?.let(callbacks.onDelete) }
            }
        }
        val state = stateFor(song)
        holder.boundSong = song
        holder.playingIcon.visibility = if (state.current) View.VISIBLE else View.GONE
        holder.indexText.visibility = if (state.current) View.GONE else View.VISIBLE
        if (!state.current) holder.indexText.text = (index + 1).toString()
        holder.title.text = song.title.orEmpty()
        holder.singer.text = song.singer.orEmpty()
        val actionVis = if (state.current) View.GONE else View.VISIBLE
        holder.topBtn.visibility = actionVis
        holder.deleteBtn.visibility = actionVis
        bindSongCardMeta(holder.root, song, index, state)
        return holder.root
    }

    private fun bindDownloadRow(song: Song, index: Int, convertView: View?): View {
        val holder = (convertView?.tag as? DownloadRowHolder) ?: run {
            val indexText = makeText(16, Color.WHITE, Gravity.CENTER)
            val title = makeText(16, Color.WHITE, Gravity.START or Gravity.CENTER_VERTICAL)
            val singer = makeText(16, Color.rgb(193, 193, 193), Gravity.START or Gravity.CENTER_VERTICAL)
            val progressBar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progressDrawable = ContextCompat.getDrawable(context, R.drawable.bg_download_progress)
            }
            val actionBtn = makeIcon(R.drawable.ic_pause, {})
            val deleteBtn = makeIcon(R.drawable.ic_delete, {})
            val info = createHorizontalSongInfo(title, singer)
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.ott_bg_download)
                addView(indexText, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(info, LinearLayout.LayoutParams(0, dp(48), 1f))
                addView(progressBar, LinearLayout.LayoutParams(dp(90), dp(8)).apply { marginEnd = dp(6) })
                addView(actionBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                addView(deleteBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                installPressAnimation(this)
            }
            DownloadRowHolder(root, indexText, title, singer, progressBar, actionBtn, deleteBtn).also { h ->
                root.tag = h
                root.setOnClickListener { h.boundSong?.let(callbacks.onPrimary) }
                root.setOnLongClickListener { h.boundSong?.let(callbacks.onMore); true }
                actionBtn.setOnClickListener {
                    val s = h.boundSong ?: return@setOnClickListener
                    if (h.actionMode == 1) callbacks.onPauseResume(s)
                    else if (h.actionMode == 2) callbacks.onPrimary(s)
                }
                deleteBtn.setOnClickListener { h.boundSong?.let(callbacks.onDelete) }
            }
        }
        val state = stateFor(song)
        holder.boundSong = song
        holder.indexText.text = (index + 1).toString()
        holder.title.text = song.title.orEmpty()
        holder.singer.text = song.singer.orEmpty()
        if (state.downloading) {
            holder.progressBar.visibility = View.VISIBLE
            if (holder.progressBar.progress != state.progress) holder.progressBar.progress = state.progress
        } else {
            holder.progressBar.visibility = View.GONE
        }
        when {
            state.failed || state.paused -> {
                holder.actionMode = 1
                holder.actionBtn.visibility = View.VISIBLE
                holder.actionBtn.setImageResource(R.drawable.ic_download_retry)
            }
            state.downloading -> {
                holder.actionMode = 1
                holder.actionBtn.visibility = View.VISIBLE
                holder.actionBtn.setImageResource(R.drawable.ic_pause)
            }
            state.local -> {
                holder.actionMode = 2
                holder.actionBtn.visibility = View.VISIBLE
                holder.actionBtn.setImageResource(R.drawable.ott_ic_play)
            }
            else -> {
                holder.actionMode = 0
                holder.actionBtn.visibility = View.GONE
            }
        }
        bindSongCardMeta(holder.root, song, index, state)
        return holder.root
    }

    private fun bindSangRow(song: Song, index: Int, convertView: View?): View {
        val holder = (convertView?.tag as? SangRowHolder) ?: run {
            val indexText = makeText(16, Color.WHITE, Gravity.CENTER)
            val title = makeText(16, Color.WHITE, Gravity.START or Gravity.CENTER_VERTICAL)
            val singer = makeText(16, Color.rgb(193, 193, 193), Gravity.START or Gravity.CENTER_VERTICAL)
            val orderBtn = makeIcon(R.drawable.ic_order_song, {})
            val info = createHorizontalSongInfo(title, singer)
            val root = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.ott_bg_item)
                addView(indexText, LinearLayout.LayoutParams(dp(47), dp(48)))
                addView(info, LinearLayout.LayoutParams(0, dp(48), 1f))
                addView(orderBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
                descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                installPressAnimation(this)
            }
            SangRowHolder(root, indexText, title, singer, orderBtn).also { h ->
                root.tag = h
                root.setOnClickListener { h.boundSong?.let(callbacks.onPrimary) }
                root.setOnLongClickListener { h.boundSong?.let(callbacks.onMore); true }
                orderBtn.setOnClickListener { h.boundSong?.let(callbacks.onPrimary) }
            }
        }
        val state = stateFor(song)
        holder.boundSong = song
        holder.indexText.text = (index + 1).toString()
        holder.title.text = song.title.orEmpty()
        holder.singer.text = song.singer.orEmpty()
        bindSongCardMeta(holder.root, song, index, state)
        return holder.root
    }

    private fun createHorizontalSongInfo(title: TextView, singer: TextView): LinearLayout =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                title,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = dp(12) },
            )
            addView(singer, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }

    private fun makeText(size: Int, color: Int, gravityValue: Int) = TextView(context).apply {
        textSize = size.toFloat()
        setTextColor(color)
        gravity = gravityValue
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
    }

    private fun makeIcon(resource: Int, action: (() -> Unit)?): ImageView = ImageView(context).apply {
        setImageResource(resource)
        scaleType = ImageView.ScaleType.CENTER_INSIDE
        setPadding(dp(7), dp(7), dp(7), dp(7))
        isFocusable = action != null
        isClickable = action != null
        if (action != null) {
            id = View.generateViewId()
            installPressAnimation(this)
        }
    }

    private fun bindSongCardMeta(card: View, song: Song, songIndex: Int, state: SongRowState) {
        card.id = cardId(songIndex)
        val stateText = when {
            state.current -> "正在播放"
            state.queued -> "已点"
            state.downloading -> "正在下载百分之${state.progress}"
            state.local -> "已下载"
            else -> "未下载"
        }
        card.setAccessibleFocus(
            FOCUS_PREFIX + songKey(song),
            "歌曲，${song.title.orEmpty()}，歌手，${song.singer.orEmpty()}，$stateText，双击点歌，长按查看更多",
        )
    }

    private fun installPressAnimation(view: View) {
        view.isFocusable = true
        view.isFocusableInTouchMode = false
        view.isClickable = true
        TvFocusStyler.install(view)
        view.setOnTouchListener { target, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> target.animate().scaleX(0.96f).scaleY(0.96f).alpha(0.82f).setDuration(80L).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    target.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120L).start()
            }
            false
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    companion object {
        const val FOCUS_PREFIX = "focus:song:"
        private val SINGLE_COLUMN_MODES = setOf("rank", "ordered", "downloads", "sang")
        private val RANK_BADGES = intArrayOf(
            R.drawable.ic_rank_order_1,
            R.drawable.ic_rank_order_2,
            R.drawable.ic_rank_order_3,
        )

        private fun songKey(song: Song): String =
            (song.id ?: song.dbId ?: song.filename ?: "${song.title}|${song.singer}").toString()
    }
}
