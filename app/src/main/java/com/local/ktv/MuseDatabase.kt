package com.local.ktv

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.util.Log
import java.io.File
import java.util.Locale
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

class MuseDatabase @JvmOverloads constructor(initialSourceFile: File? = null) {
    private val dbLock = ReentrantReadWriteLock()
    private var sourceFile: File? = initialSourceFile
    private var database: SQLiteDatabase? = null
    @Volatile private var available = false
    @Volatile private var cdnPath = DEFAULT_CDN_PATH

    // 只读曲库打开期间不变的基础统计与维度列表，避免重复扫描 67 万行索引。
    @Volatile private var cachedSongCount: Int? = null
    @Volatile private var cachedTotalSingerCount: Int? = null
    @Volatile private var cachedLanguages: List<String>? = null
    @Volatile private var cachedRankPlaylists: List<Array<String?>>? = null

    fun open(): Boolean = dbLock.write {
        if (database != null) return@write isAvailable()
        val file = (sourceFile?.takeIf { it.exists() } ?: findDatabaseFile()) ?: return@write false
        sourceFile = file
        clearMetadataCaches()
        available = runCatching {
            val opened = SQLiteDatabase.openDatabase(
                file.absolutePath,
                null,
                SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS,
            )
            configureReadOnlyPragmas(opened)
            database = opened
            opened.isOpen
        }.onFailure { Log.e(TAG, "打开曲库数据库失败: ${file.absolutePath}", it) }.getOrDefault(false)
        if (available) cdnPath = readCdnPathLocked()
        available
    }

    private fun configureReadOnlyPragmas(db: SQLiteDatabase) {
        // 1) 临时排序表全部放内存，避免拼音/歌手查询在老设备慢速 eMMC 上落盘建 B-tree。
        execPragma(db, "PRAGMA temp_store = MEMORY")
        // 2) 按堆上限自适应调整页缓存（低内存老盒子 8MB，常规设备 16MB）。
        val cacheKb = if (Runtime.getRuntime().maxMemory() >= 192L * 1024L * 1024L) 16_384 else 8_192
        execPragma(db, "PRAGMA cache_size = -$cacheKb")
        execPragma(db, "PRAGMA query_only = ON")
        // 3) 仅在 64 位设备启用温和 mmap，避免占用 32 位老盒子的虚拟地址空间。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && Build.SUPPORTED_64_BIT_ABIS.isNotEmpty()) {
            execPragma(db, "PRAGMA mmap_size = 16777216")
        }
    }

    private fun execPragma(db: SQLiteDatabase, sql: String) {
        runCatching { db.rawQuery(sql, null).use { it.moveToFirst() } }
    }

    fun close() = dbLock.write {
        runCatching { database?.close() }
        database = null
        available = false
        cdnPath = DEFAULT_CDN_PATH
        clearMetadataCaches()
    }

    private fun clearMetadataCaches() {
        cachedSongCount = null
        cachedTotalSingerCount = null
        cachedLanguages = null
        cachedRankPlaylists = null
    }

    fun isAvailable(): Boolean = available && database?.isOpen == true

    fun dbFile(): File? = sourceFile

    /** 后台预热热歌与歌星头部索引页，缩短首次搜索的冷态 I/O 延迟。 */
    fun warmUp() {
        if (!isAvailable()) return
        runCatching {
            rows(
                "SELECT id FROM songs WHERE deleted_at IS NULL $RECOMMEND_ORDER LIMIT 20",
                null,
            ) { it.getString(0) }
            rows(
                "SELECT id FROM singers WHERE deleted_at IS NULL AND name != '' ORDER BY local_hot_score DESC, hot_score DESC LIMIT 20",
                null,
            ) { it.getString(0) }
        }
    }

    fun songCount(): Int {
        cachedSongCount?.let { return it }
        val total = count("SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL")
        if (total > 0) cachedSongCount = total
        return total
    }

    fun singerCount(): Int {
        cachedTotalSingerCount?.let { return it }
        val total = count("SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF'")
        if (total > 0) cachedTotalSingerCount = total
        return total
    }

    fun getCloudUrl(musicno: String): String? {
        // 官方曲库无 cloud_url 冗余列；歌曲下载地址由 JS 桥实时解析。
        return null
    }

    @JvmOverloads
    fun searchSongs(
        keyword: String?,
        offset: Int,
        limit: Int,
        language: String? = null,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return mutableListOf()
        // 拉丁关键词（拼音/英文）走「拆查询 + 内存归并」：
        // 中低端盒子的 SQLite 规划器不会做 OR 多索引合并，`(name_cap GLOB ? OR name_full GLOB ?)`
        // 会退化成 71 万行全表扫描（Android 9 实测无匹配也要 53 秒）。
        if (query.all { it.code < 128 }) {
            return searchSongsByPrefix(query, offset, limit, language, signal)
        }
        val args = mutableListOf<String>()
        val condition = songKeywordCondition(query, args)
        val languageCondition = if (!language.isNullOrEmpty() && language != "全部") {
            args += language
            " AND s.lang=?"
        } else {
            ""
        }
        args += limit.toString()
        args += offset.toString()
        // 严格对齐 idx_rec_score 复合索引序（去掉末尾 s.name ASC），使中文 LIKE 可按索引早停、避免全量临时排序；
        // 同时将 singer_names 关联子查询推迟到 LIMIT 之后执行，只对最终返回的 10–20 条记录查歌手名。
        return deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL " +
                "AND $condition$languageCondition " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            args.toTypedArray(),
            signal,
        )
    }

    /**
     * 拉丁前缀检索：name_cap / name_full 各查一条（都能走索引且延迟取歌手名），再按同一排序规则归并。
     *
     * 支持可选语种过滤与 CancellationSignal 中止，主机耗时 <10ms、老盒子由 53s 降至瞬时。
     */
    private fun searchSongsByPrefix(
        query: String,
        offset: Int,
        limit: Int,
        language: String? = null,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        val pattern = escapeGlobLiteral(query.uppercase(Locale.ROOT)) + "*"
        val need = (offset + limit).coerceAtLeast(limit)
        val hasLang = !language.isNullOrEmpty() && language != "全部"
        val langSql = if (hasLang) " AND s.lang=?" else ""
        val capArgs = if (hasLang) arrayOf(pattern, language!!, need.toString()) else arrayOf(pattern, need.toString())
        val byCap = deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND s.name_cap GLOB ?$langSql " +
                "$RECOMMEND_ORDER, s.name ASC LIMIT ?",
            capArgs,
            signal,
        )
        if (signal?.isCanceled == true) return mutableListOf()
        val byFull = deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND s.name_full GLOB ?$langSql " +
                "$RECOMMEND_ORDER, s.name ASC LIMIT ?",
            capArgs,
            signal,
        )
        if (byCap.isEmpty() && byFull.isEmpty()) return mutableListOf()
        val seen = HashSet<String>(byCap.size + byFull.size)
        val merged = ArrayList<Song>(byCap.size + byFull.size)
        for (song in byCap) if (seen.add(song.dbId.orEmpty())) merged.add(song)
        for (song in byFull) if (seen.add(song.dbId.orEmpty())) merged.add(song)
        merged.sortWith(
            compareByDescending<Song> { it.recScore }
                .thenByDescending { it.localHotScore }
                .thenByDescending { it.hotScore }
                .thenBy { it.title.orEmpty() },
        )
        return if (offset >= merged.size) {
            mutableListOf()
        } else {
            merged.subList(offset, minOf(offset + limit, merged.size)).toMutableList()
        }
    }

    @JvmOverloads
    fun searchSongCount(
        keyword: String?,
        language: String? = null,
        signal: CancellationSignal? = null,
    ): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return 0
        // 拉丁关键词同 [searchSongsByPrefix]：拆开各自走索引，再用 UNION 去重计数（带 LIMIT 早停）。
        // 否则这个 COUNT 本身就是一次全表扫描，翻页时会再卡一次。
        if (query.all { it.code < 128 }) {
            val pattern = escapeGlobLiteral(query.uppercase(Locale.ROOT)) + "*"
            val hasLang = !language.isNullOrEmpty() && language != "全部"
            val langSql = if (hasLang) " AND lang=?" else ""
            val args = if (hasLang) {
                arrayOf(pattern, language!!, pattern, language, SEARCH_COUNT_CAP.toString())
            } else {
                arrayOf(pattern, pattern, SEARCH_COUNT_CAP.toString())
            }
            return count(
                "SELECT COUNT(*) FROM (" +
                    "SELECT id FROM songs WHERE deleted_at IS NULL AND name_cap GLOB ?$langSql " +
                    "UNION SELECT id FROM songs WHERE deleted_at IS NULL AND name_full GLOB ?$langSql " +
                    "LIMIT ?)",
                args,
                signal,
            )
        }
        val args = mutableListOf<String>()
        val condition = songKeywordCondition(query, args, tableAlias = "")
        val languageCondition = if (!language.isNullOrEmpty() && language != "全部") {
            args += language
            " AND lang=?"
        } else {
            ""
        }
        // 命中数达上限即提前终止扫描,避免为分页显示对整个歌曲表做完整 COUNT。
        args += SEARCH_COUNT_CAP.toString()
        return count(
            "SELECT COUNT(*) FROM (SELECT 1 FROM songs WHERE deleted_at IS NULL " +
                "AND $condition$languageCondition LIMIT ?)",
            args.toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun searchSongsBySingerKeyword(
        keyword: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return mutableListOf()
        val singerArgs = mutableListOf<String>()
        val singerCondition = textKeywordCondition(
            query,
            "sg.",
            listOf("name", "name_cap", "name_full", "name_trim"),
            singerArgs,
        )
        // 先解出歌手 id，再按窄/宽匹配自适应走最优索引路径，并延迟到 LIMIT 后才取 singer_names。
        val ids = rows(
            "SELECT sg.id FROM singers sg WHERE sg.deleted_at IS NULL AND $singerCondition LIMIT 501",
            singerArgs.toTypedArray(),
            signal,
        ) { cursor -> cursor.getString(0) }.filterNotNull().filter(String::isNotEmpty)
        if (ids.isEmpty() || signal?.isCanceled == true) return mutableListOf()
        if (ids.size <= 500) {
            // 窄匹配（≤500 名歌手）：IN + ssr(singer_id) 索引反查，实测 0.02s。
            val placeholders = List(ids.size) { "?" }.joinToString(",")
            return deferredSongs(
                "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND s.id IN (" +
                    "SELECT ssr.song_id FROM song_singer_relations ssr " +
                    "WHERE ssr.singer_id IN ($placeholders)) " +
                    "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
                (ids + limit.toString() + offset.toString()).toTypedArray(),
                signal,
            )
        }
        // 宽匹配（>500 名歌手）：命中歌曲极多，按推荐序索引顺序扫描 + EXISTS 靠 LIMIT 早停。
        return deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND EXISTS (" +
                "SELECT 1 FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON sg.id=ssr.singer_id " +
                "WHERE ssr.song_id=s.id AND sg.deleted_at IS NULL AND $singerCondition) " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            (singerArgs + limit.toString() + offset.toString()).toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun searchSongsBySingerKeywordCount(
        keyword: String?,
        signal: CancellationSignal? = null,
    ): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return 0
        val singerArgs = mutableListOf<String>()
        val singerCondition = textKeywordCondition(
            query,
            "sg.",
            listOf("name", "name_cap", "name_full", "name_trim"),
            singerArgs,
        )
        // 计数用「关联表 DISTINCT + LIMIT」而不是对 songs 跑 EXISTS：后者无论宽窄都要扫全表，
        // 前者全场景 ≤0.2s。
        return count(
            "SELECT COUNT(*) FROM (SELECT DISTINCT ssr.song_id FROM song_singer_relations ssr " +
                "WHERE ssr.singer_id IN (" +
                "SELECT sg.id FROM singers sg WHERE sg.deleted_at IS NULL AND $singerCondition) " +
                "LIMIT ${SEARCH_COUNT_CAP + 1})",
            singerArgs.toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun searchSingers(
        keyword: String?,
        area: String?,
        type: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Array<String?>> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return singers(area, type, offset, limit, signal)
        val args = mutableListOf<String>()
        val condition = textKeywordCondition(query, "", listOf("name", "name_cap", "name_full", "name_trim"), args)
        val filters = StringBuilder()
        if (!area.isNullOrEmpty() && area != "全部") {
            filters.append(" AND area=?")
            args += area
        }
        if (!type.isNullOrEmpty() && type != "全部") {
            filters.append(" AND type=?")
            args += type
        }
        args += limit.toString()
        args += offset.toString()
        return rows(
            "SELECT id, name, type, area, hot_score, image FROM singers " +
                "WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' AND $condition$filters " +
                "ORDER BY local_hot_score DESC, hot_score DESC, name ASC LIMIT ? OFFSET ?",
            args.toTypedArray(),
            signal,
        ) { cursor ->
            arrayOf(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getInt(4).toString(), resolveSingerImageUrl(cursor.getString(5)),
            )
        }
    }

    @JvmOverloads
    fun searchSingerCount(
        keyword: String?,
        area: String?,
        type: String?,
        signal: CancellationSignal? = null,
    ): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return singerCount(area, type, signal)
        val args = mutableListOf<String>()
        val condition = textKeywordCondition(query, "", listOf("name", "name_cap", "name_full", "name_trim"), args)
        val filters = StringBuilder()
        if (!area.isNullOrEmpty() && area != "全部") {
            filters.append(" AND area=?")
            args += area
        }
        if (!type.isNullOrEmpty() && type != "全部") {
            filters.append(" AND type=?")
            args += type
        }
        return count(
            "SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' " +
                "AND $condition$filters",
            args.toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun hotSongs(offset: Int, limit: Int, signal: CancellationSignal? = null): MutableList<Song> = deferredSongs(
        "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL $RECOMMEND_ORDER LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
        signal,
    )

    fun hdSongs(offset: Int, limit: Int): MutableList<Song> = deferredSongs(
        "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND s.name LIKE '%(HD)%' " +
            "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
    )

    fun quickSongs(limit: Int): MutableList<Song> = deferredSongs(
        "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL LIMIT ?",
        arrayOf(limit.toString()),
    )

    @JvmOverloads
    fun songsByLanguage(
        language: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        if (language.isNullOrEmpty() || language == "全部") return hotSongs(offset, limit, signal)
        return deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND s.lang=? $RECOMMEND_ORDER LIMIT ? OFFSET ?",
            arrayOf(language, limit.toString(), offset.toString()),
            signal,
        )
    }

    @JvmOverloads
    fun countByLanguage(language: String?, signal: CancellationSignal? = null): Int =
        if (language.isNullOrEmpty() || language == "全部") {
            songCount()
        } else {
            count(
                "SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL AND lang=?",
                arrayOf(language),
                signal,
            )
        }

    @JvmOverloads
    fun songsByWordCount(
        wordCount: Int,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        if (wordCount <= 0) return hotSongs(offset, limit, signal)
        val condition = if (wordCount >= 6) "s.name_len >= 6" else "s.name_len = $wordCount"
        return deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL AND $condition $RECOMMEND_ORDER LIMIT ? OFFSET ?",
            pageArgs(limit, offset),
            signal,
        )
    }

    @JvmOverloads
    fun countByWordCount(wordCount: Int, signal: CancellationSignal? = null): Int {
        if (wordCount <= 0) return songCount()
        val condition = if (wordCount >= 6) "name_len >= 6" else "name_len = $wordCount"
        return count("SELECT COUNT(*) FROM songs WHERE deleted_at IS NULL AND $condition", null, signal)
    }

    fun languages(): MutableList<String> {
        cachedLanguages?.let { return it.toMutableList() }
        val result = stringRows("SELECT name FROM song_langs WHERE deleted_at IS NULL ORDER BY sort_no ASC")
        if (result.isNotEmpty()) cachedLanguages = result.toList()
        return result
    }

    @JvmOverloads
    fun singers(
        area: String?,
        type: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Array<String?>> {
        val args = mutableListOf<String>()
        val sql = StringBuilder(
            "SELECT id, name, type, area, hot_score, image FROM singers " +
                "WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' ",
        )
        appendSingerFilters(sql, args, area, type)
        sql.append("ORDER BY local_hot_score DESC, hot_score DESC, name ASC LIMIT ? OFFSET ?")
        args += limit.toString()
        args += offset.toString()
        return rows(sql.toString(), args.toTypedArray(), signal) { cursor ->
            arrayOf(
                cursor.getString(0), cursor.getString(1), cursor.getString(2), cursor.getString(3),
                cursor.getInt(4).toString(), resolveSingerImageUrl(cursor.getString(5)),
            )
        }
    }

    @JvmOverloads
    fun singerCount(area: String?, type: String?, signal: CancellationSignal? = null): Int {
        if ((area.isNullOrEmpty() || area == "全部") && (type.isNullOrEmpty() || type == "全部")) {
            return singerCount()
        }
        val args = mutableListOf<String>()
        val sql = StringBuilder(
            "SELECT COUNT(*) FROM singers WHERE deleted_at IS NULL AND name != '' AND name != '#0000FF' ",
        )
        appendSingerFilters(sql, args, area, type)
        return count(sql.toString(), args.toTypedArray(), signal)
    }

    @JvmOverloads
    fun songsBySinger(
        singerId: String,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> = deferredSongs(
        "$SONG_INNER_SELECT INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
            "WHERE ssr.singer_id=? AND s.deleted_at IS NULL " +
            "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
        arrayOf(singerId, limit.toString(), offset.toString()),
        signal,
    )

    @JvmOverloads
    fun countSongsBySinger(singerId: String, signal: CancellationSignal? = null): Int = count(
        "SELECT COUNT(*) FROM song_singer_relations ssr INNER JOIN songs s ON s.id=ssr.song_id " +
            "WHERE ssr.singer_id=? AND s.deleted_at IS NULL",
        arrayOf(singerId),
        signal,
    )

    @JvmOverloads
    fun searchSongsBySinger(
        singerId: String,
        keyword: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return songsBySinger(singerId, offset, limit, signal)
        val args = mutableListOf(singerId)
        val condition = songKeywordCondition(query, args)
        args += limit.toString()
        args += offset.toString()
        return deferredSongs(
            "$SONG_INNER_SELECT INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
                "WHERE ssr.singer_id=? AND s.deleted_at IS NULL AND $condition " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            args.toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun countSearchSongsBySinger(
        singerId: String,
        keyword: String?,
        signal: CancellationSignal? = null,
    ): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return countSongsBySinger(singerId, signal)
        val args = mutableListOf(singerId)
        val condition = songKeywordCondition(query, args)
        return count(
            "SELECT COUNT(*) FROM songs s INNER JOIN song_singer_relations ssr ON s.id=ssr.song_id " +
                "WHERE ssr.singer_id=? AND s.deleted_at IS NULL AND $condition",
            args.toTypedArray(),
            signal,
        )
    }

    fun songsBySingerName(singerName: String, offset: Int, limit: Int): MutableList<Song> {
        val pattern = "%$singerName%"
        return deferredSongs(
            "$SONG_INNER_SELECT WHERE s.deleted_at IS NULL " +
                "AND s.id IN (SELECT ssr.song_id FROM singers sg " +
                "INNER JOIN song_singer_relations ssr ON ssr.singer_id=sg.id " +
                "WHERE sg.deleted_at IS NULL AND sg.name LIKE ?) " +
                "$RECOMMEND_ORDER LIMIT ? OFFSET ?",
            arrayOf(pattern, limit.toString(), offset.toString()),
        )
    }

    fun countSongsBySingerName(singerName: String): Int {
        val pattern = "%$singerName%"
        return count(
            "SELECT COUNT(*) FROM (SELECT DISTINCT ssr.song_id FROM singers sg " +
                "INNER JOIN song_singer_relations ssr ON ssr.singer_id=sg.id " +
                "INNER JOIN songs s ON s.id=ssr.song_id " +
                "WHERE sg.deleted_at IS NULL AND s.deleted_at IS NULL AND sg.name LIKE ?)",
            arrayOf(pattern),
        )
    }

    fun playlists(offset: Int, limit: Int): MutableList<Array<String?>> = rows(
        "SELECT id, name, song_count, hot_score FROM playlists WHERE deleted_at IS NULL " +
            "ORDER BY hot_score DESC LIMIT ? OFFSET ?",
        pageArgs(limit, offset),
    ) { cursor ->
        arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getLong(3).toString())
    }

    fun rankPlaylists(): MutableList<Array<String?>> {
        cachedRankPlaylists?.let { return it.map { row -> row.copyOf() }.toMutableList() }
        val result = rows(
            "SELECT id, name, rank_type, song_count FROM playlists " +
                "WHERE deleted_at IS NULL AND type=2 " +
                "ORDER BY CASE WHEN rank_type IS NULL THEN 1 ELSE 0 END, rank_type ASC, rec_score DESC",
        ) { cursor ->
            arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getInt(3).toString())
        }
        if (result.isNotEmpty()) cachedRankPlaylists = result.map { it.copyOf() }
        return result
    }

    @JvmOverloads
    fun rankSongs(playlistId: String, offset: Int, limit: Int, signal: CancellationSignal? = null): MutableList<Song> =
        songsInPlaylist(playlistId, offset, limit, signal)

    @JvmOverloads
    fun rankSongCount(playlistId: String, signal: CancellationSignal? = null): Int = count(
        "SELECT COUNT(*) FROM playlist_songs ps INNER JOIN songs s ON s.id=ps.song_id " +
            "WHERE ps.playlist_id=? AND s.deleted_at IS NULL",
        arrayOf(playlistId),
        signal,
    )

    @JvmOverloads
    fun playlistSongCount(playlistId: String, signal: CancellationSignal? = null): Int =
        rankSongCount(playlistId, signal)

    @JvmOverloads
    fun categoryPlaylists(
        keyword: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Array<String?>> {
        val query = keyword?.trim().orEmpty()
        val args = mutableListOf<String>()
        val searchCondition = if (query.isEmpty()) {
            ""
        } else {
            " AND " + textKeywordCondition(query, "", listOf("name", "name_cap", "name_full"), args)
        }
        args += limit.toString()
        args += offset.toString()
        return rows(
            "SELECT id, name, song_count, image FROM playlists " +
                "WHERE deleted_at IS NULL AND type=1$searchCondition " +
                "ORDER BY CASE WHEN rec_score IS NULL THEN 1 ELSE 0 END, rec_score DESC, hot_score DESC " +
                "LIMIT ? OFFSET ?",
            args.toTypedArray(),
            signal,
        ) { cursor ->
            arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getString(3))
        }
    }

    @JvmOverloads
    fun categoryPlaylistCount(keyword: String?, signal: CancellationSignal? = null): Int {
        val query = keyword?.trim().orEmpty()
        val args = mutableListOf<String>()
        val searchCondition = if (query.isEmpty()) {
            ""
        } else {
            " AND " + textKeywordCondition(query, "", listOf("name", "name_cap", "name_full"), args)
        }
        return count(
            "SELECT COUNT(*) FROM playlists WHERE deleted_at IS NULL AND type=1$searchCondition",
            args.toTypedArray(),
            signal,
        )
    }

    /** 读取 tag_groups 标签组(如"戏曲")的 tags 名称列表, 保持组内配置顺序。 */
    private fun tagGroupPlaylistNames(groupName: String?): List<String> {
        if (groupName.isNullOrBlank()) return emptyList()
        val tagsJson = rows(
            "SELECT tags FROM tag_groups WHERE deleted_at IS NULL AND name=? AND type=1 " +
                "ORDER BY sort_no LIMIT 1",
            arrayOf(groupName),
        ) { it.getString(0) }.firstOrNull() ?: return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(tagsJson)
            (0 until arr.length()).mapNotNull { index ->
                arr.optString(index).takeIf { it.isNotEmpty() }
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 标签组内歌单(如"戏曲"→黄梅戏/京剧/粤剧…type=3 剧种歌单), 按组内 tags 顺序返回分页。
     * 用于幻灯片分类入口: 金调同款"组名→子歌单网格"行为。
     */
    fun tagGroupPlaylists(groupName: String?, offset: Int, limit: Int): MutableList<Array<String?>> {
        val names = tagGroupPlaylistNames(groupName)
        if (names.isEmpty()) return mutableListOf()
        val placeholders = names.joinToString(",") { "?" }
        val all = rows(
            "SELECT id, name, song_count, image FROM playlists " +
                "WHERE deleted_at IS NULL AND type=3 AND name IN ($placeholders)",
            names.toTypedArray(),
        ) { cursor ->
            arrayOf(cursor.getString(0), cursor.getString(1), cursor.getInt(2).toString(), cursor.getString(3))
        }.sortedBy { playlist -> names.indexOfFirst { it == playlist[1] } }
        return all.drop(offset).take(limit).toMutableList()
    }

    fun tagGroupPlaylistCount(groupName: String?): Int = tagGroupPlaylistNames(groupName).size

    @JvmOverloads
    fun songsInPlaylist(
        playlistId: String,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> = deferredSongs(
        "$SONG_INNER_SELECT INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
            "WHERE ps.playlist_id=? AND s.deleted_at IS NULL " +
            "ORDER BY ps.sort_no ASC LIMIT ? OFFSET ?",
        arrayOf(playlistId, limit.toString(), offset.toString()),
        signal,
    )

    @JvmOverloads
    fun searchSongsInPlaylist(
        playlistId: String,
        keyword: String?,
        offset: Int,
        limit: Int,
        signal: CancellationSignal? = null,
    ): MutableList<Song> {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return songsInPlaylist(playlistId, offset, limit, signal)
        val args = mutableListOf(playlistId)
        val condition = songKeywordCondition(query, args)
        args += limit.toString()
        args += offset.toString()
        return deferredSongs(
            "$SONG_INNER_SELECT INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
                "WHERE ps.playlist_id=? AND s.deleted_at IS NULL AND $condition " +
                "ORDER BY ps.sort_no ASC LIMIT ? OFFSET ?",
            args.toTypedArray(),
            signal,
        )
    }

    @JvmOverloads
    fun countSearchSongsInPlaylist(
        playlistId: String,
        keyword: String?,
        signal: CancellationSignal? = null,
    ): Int {
        val query = keyword?.trim().orEmpty()
        if (query.isEmpty()) return playlistSongCount(playlistId, signal)
        val args = mutableListOf(playlistId)
        val condition = songKeywordCondition(query, args)
        return count(
            "SELECT COUNT(*) FROM songs s INNER JOIN playlist_songs ps ON s.id=ps.song_id " +
                "WHERE ps.playlist_id=? AND s.deleted_at IS NULL AND $condition",
            args.toTypedArray(),
            signal,
        )
    }

    fun songById(songId: String?): Song? {
        if (songId == null) return null
        return songs(
            "$SONG_SELECT WHERE s.id=? AND s.deleted_at IS NULL LIMIT 1",
            arrayOf(songId),
        ).firstOrNull()
    }

    /** 批量按 id 查询歌曲（消除收藏页 N+1 查询），结果按输入顺序排列。 */
    fun songsByIds(songIds: Collection<String>): MutableList<Song> {
        if (songIds.isEmpty()) return mutableListOf()
        val ordered = songIds.filter { it.isNotEmpty() }.distinct()
        if (ordered.isEmpty()) return mutableListOf()
        val byId = HashMap<String, Song>(ordered.size)
        ordered.chunked(400).forEach { chunk ->
            val placeholders = List(chunk.size) { "?" }.joinToString(",")
            songs(
                "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.id IN ($placeholders)",
                chunk.toTypedArray(),
            ).forEach { song ->
                val id = song.id ?: song.dbId
                if (!id.isNullOrEmpty()) byId[id] = song
            }
        }
        val result = ArrayList<Song>(byId.size)
        ordered.forEach { id -> byId[id]?.let(result::add) }
        return result
    }

    fun songsByFilenames(filenames: Collection<String>): MutableList<Song> {
        if (filenames.isEmpty()) return mutableListOf()
        val result = mutableListOf<Song>()
        filenames.distinct().chunked(400).forEach { chunk ->
            val placeholders = List(chunk.size) { "?" }.joinToString(",")
            result += songs(
                "$SONG_SELECT WHERE s.deleted_at IS NULL AND s.filename IN ($placeholders)",
                chunk.toTypedArray(),
            )
        }
        return result
    }

    /** Songs imported or downloaded by earlier app versions keep their directory in songs.path. */
    fun localPathSongs(): MutableList<Song> = songs(
        "$SONG_SELECT WHERE s.deleted_at IS NULL " +
            "AND s.path IS NOT NULL AND TRIM(s.path) != ''",
    )

    /** 将带 LIMIT/OFFSET 的内层查询包在外层，仅对最终命中的页面记录执行 singer_names 关联子查询。 */
    private fun deferredSongs(
        innerSql: String,
        args: Array<String>? = null,
        signal: CancellationSignal? = null,
    ): MutableList<Song> = songs("$SONG_OUTER_PREFIX($innerSql) s", args, signal)

    private fun songs(
        sql: String,
        args: Array<String>? = null,
        signal: CancellationSignal? = null,
    ): MutableList<Song> = rows(sql, args, signal, ::songFromCursor)

    private fun songFromCursor(cursor: Cursor): Song = Song().apply {
        dbId = cursor.getString(0)
        title = cursor.getString(1)
        pinyin = cursor.getString(2)
        pinyinFull = cursor.getString(3)
        language = cursor.getString(4)
        filename = cursor.getString(5)
        dbPath = cursor.getString(6)
        accomp = cursor.getString(7)?.trim()?.toIntOrNull() ?: 0
        hotScore = cursor.getInt(8)
        localHotScore = cursor.getInt(9)
        lyricPath = cursor.getString(10)
        originalPath = cursor.getString(11)
        // Column 12 mirrors the numeric accomp mode in this schema, not a file path.
        accompanyPath = ""
        pOrigin = cursor.getString(13)
        pAccomp = cursor.getString(14)
        singerNames = cursor.getString(15)
        oModeChannels = cursor.getString(16)
        recScore = cursor.getInt(17)
        remote = false
        id = dbId
        singer = singerNames ?: "未知歌手"
        category = language ?: "国语"
        playCount = if (localHotScore > 0) localHotScore else hotScore
        path = resolveSongFilePath(this)
    }

    private fun count(
        sql: String,
        args: Array<String>? = null,
        signal: CancellationSignal? = null,
    ): Int = dbLock.read {
        val db = database?.takeIf { isAvailable() } ?: return@read 0
        try {
            db.rawQuery(sql, args, signal).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 0 }
        } catch (_: OperationCanceledException) {
            0
        } catch (t: Throwable) {
            Log.e(TAG, "曲库计数查询失败", t)
            0
        }
    }

    private fun stringRows(sql: String): MutableList<String> =
        rows(sql) { it.getString(0) }.filterNotNull().filter(String::isNotEmpty).toMutableList()

    private fun <T> rows(
        sql: String,
        args: Array<String>? = null,
        signal: CancellationSignal? = null,
        mapper: (Cursor) -> T,
    ): MutableList<T> = dbLock.read {
        val db = database?.takeIf { isAvailable() } ?: return@read mutableListOf()
        try {
            db.rawQuery(sql, args, signal).use { cursor ->
                val out = ArrayList<T>(cursor.count.coerceIn(0, 64))
                while (cursor.moveToNext()) out.add(mapper(cursor))
                out
            }
        } catch (_: OperationCanceledException) {
            mutableListOf()
        } catch (t: Throwable) {
            Log.e(TAG, "曲库查询失败", t)
            mutableListOf()
        }
    }

    private fun appendSingerFilters(sql: StringBuilder, args: MutableList<String>, area: String?, type: String?) {
        if (!area.isNullOrEmpty() && area != "全部") {
            sql.append("AND area=? ")
            args += area
        }
        if (!type.isNullOrEmpty() && type != "全部") {
            sql.append("AND type=? ")
            args += type
        }
    }

    private fun songKeywordCondition(
        query: String,
        args: MutableList<String>,
        tableAlias: String = "s.",
    ): String = textKeywordCondition(
        query,
        tableAlias,
        listOf("name", "name_cap", "name_full", "name_trim"),
        args,
    )

    private fun textKeywordCondition(
        query: String,
        tableAlias: String,
        columns: List<String>,
        args: MutableList<String>,
    ): String {
        val latinQuery = query.all { it.code < 128 }
        return if (latinQuery) {
            // 拼音/英文:仅用前缀 GLOB 命中索引列(name_cap 首字母 / name_full 全拼)，并转义 GLOB 通配符。
            val pattern = escapeGlobLiteral(query.uppercase(Locale.ROOT)) + "*"
            val indexed = columns.filter { it == "name_cap" || it == "name_full" }.ifEmpty { columns }
            repeat(indexed.size) { args += pattern }
            indexed.joinToString(prefix = "(", postfix = ")", separator = " OR ") {
                "$tableAlias$it GLOB ?"
            }
        } else {
            // 中文:LIKE '%..%' 走索引顺序扫描；当查询不含空格/标点且表有 name_trim 列时，
            // 仅扫描 name_trim 可减少一半逐行字符串匹配开销。
            val pattern = "%$query%"
            val hasTrim = "name_trim" in columns
            val simpleQuery = query.none { ch ->
                ch.isWhitespace() || ch in "()（）[]【】-—_.,，。!！?？:：'\"·&/"
            }
            val textColumns = when {
                hasTrim && simpleQuery -> listOf("name_trim")
                else -> columns.filter { it == "name_trim" || it == "name" }.ifEmpty { columns }
            }
            repeat(textColumns.size) { args += pattern }
            textColumns.joinToString(prefix = "(", postfix = ")", separator = " OR ") {
                "$tableAlias$it LIKE ?"
            }
        }
    }

    private fun readCdnPathLocked(): String {
        val db = database ?: return DEFAULT_CDN_PATH
        return runCatching {
            db.rawQuery(
                "SELECT cdn_path FROM global_confs WHERE cdn_path IS NOT NULL AND TRIM(cdn_path) != '' LIMIT 1",
                null,
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else DEFAULT_CDN_PATH
            }
        }.getOrDefault(DEFAULT_CDN_PATH).trimEnd('/') + "/"
    }

    private fun resolveSingerImageUrl(image: String?): String? {
        val value = image?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.startsWith("/")) return value
        val url = if (value.startsWith("http://") || value.startsWith("https://")) {
            value
        } else {
            cdnPath + Uri.encode(value, "/")
        }
        return if ('?' in url) url else "$url?imageView2/1/w/100/h/100/q/95!/format/webp"
    }

    companion object {
        private const val TAG = "MuseDatabase"
        private const val DEFAULT_CDN_PATH = "https://pub.mcdn.cherryonline.cn/"
        const val PAGE_SIZE = 10
        /** 搜索结果条数统计上限:达到该值即视为“足够多”,终止 COUNT 扫描以加速检索。 */
        const val SEARCH_COUNT_CAP = 2000
        /**
         * 视频根目录。**必须是运行时取值**：存储根由 [AppPaths.init] 在启动时解析，
         * 不能再像以前那样用 `const val` 把 `/storage/emulated/0/...` 编译期内联进去。
         */
        val VIDEO_ROOT: String get() = AppPaths.videoDir.absolutePath
        const val CLOUD_SONG_DIR = "cloud-song"
        const val LOCAL_SONG_DIR = "local"

        private const val SONG_INNER_SELECT =
            "SELECT s.id, s.name, s.name_cap, s.name_full, s.lang, s.filename, " +
                "s.path, s.accomp, s.hot_score, s.local_hot_score, s.lyrics, " +
                "s.original, s.o_mode_channels_str, s.rec_score FROM songs s "

        private const val SONG_OUTER_PREFIX =
            "SELECT s.id, s.name, s.name_cap, s.name_full, s.lang, s.filename, " +
                "s.path, s.accomp, s.hot_score, s.local_hot_score, s.lyrics, " +
                "s.original, s.accomp as accomp_path, '' as p_origin, '' as p_accomp, " +
                "(SELECT group_concat(sg.name,'、') FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON sg.id=ssr.singer_id WHERE ssr.song_id=s.id) AS singer_names, " +
                "s.o_mode_channels_str, s.rec_score FROM "

        private const val SONG_SELECT =
            "SELECT s.id, s.name, s.name_cap, s.name_full, s.lang, s.filename, " +
                "s.path, s.accomp, s.hot_score, s.local_hot_score, s.lyrics, " +
                "s.original, s.accomp as accomp_path, '' as p_origin, '' as p_accomp, " +
                "(SELECT group_concat(sg.name,'、') FROM song_singer_relations ssr " +
                "INNER JOIN singers sg ON sg.id=ssr.singer_id WHERE ssr.song_id=s.id) AS singer_names, " +
                "s.o_mode_channels_str, s.rec_score FROM songs s "
        // Matches the source database's rec/local-hot/hot composite indexes. DESC already puts NULL last.
        private const val RECOMMEND_ORDER =
            "ORDER BY s.rec_score DESC, s.local_hot_score DESC, s.hot_score DESC"

        internal fun escapeGlobLiteral(input: String): String = buildString(input.length + 4) {
            for (ch in input) {
                when (ch) {
                    '*' -> append("[*]")
                    '?' -> append("[?]")
                    '[' -> append("[[]")
                    else -> append(ch)
                }
            }
        }

        @JvmStatic
        fun resolveSongFilePath(song: Song?): String {
            if (song == null) return ""
            song.dbPath?.takeIf(String::isNotEmpty)?.let { path ->
                val relative = path.trimStart('/')
                return File(File(AppPaths.root, relative), song.filename.orEmpty()).absolutePath
            }
            return song.filename?.takeIf(String::isNotEmpty)?.let { filename ->
                File(AppPaths.cloudSongsDir, filename).absolutePath
            }.orEmpty()
        }

        @JvmStatic
        fun getStandardLocalPath(filename: String?): String =
            filename?.takeIf(String::isNotEmpty)?.let { "$VIDEO_ROOT/$CLOUD_SONG_DIR/$it" }.orEmpty()

        @JvmStatic
        fun songDirectories(): List<File> = listOf(AppPaths.cloudSongsDir)

        @JvmStatic
        fun defaultDbFile(): File = AppPaths.databaseFile

        private fun findDatabaseFile(): File? {
            return AppPaths.databaseFile.takeIf { it.exists() && it.canRead() }
        }

        private fun pageArgs(limit: Int, offset: Int) = arrayOf(limit.toString(), offset.toString())
    }
}
