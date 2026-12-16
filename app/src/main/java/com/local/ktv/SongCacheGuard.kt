package com.local.ktv

import android.util.Log
import java.io.File
import java.util.Locale

/**
 * 歌曲缓存（公放曲库）的空间管家 —— 面向**低存储空间的老设备**。
 *
 * 背景：老盒子常见 8GB 存储，曲库本体就要 ~1GB，再加上按需下载的歌曲（每首 30~80MB），
 * 空间一旦吃紧就会出现「下载到一半 ENOSPC / 曲库更新失败 / 点歌没反应」。
 * 本类把这些场景收敛成三件事：
 *
 * 1. **下载前预留**：[hasRoomForNewSong] 要求「可用空间 - 预留空间」至少还剩一首歌的预算；
 *    不够就由 [makeRoomForNewSong] 按**最近使用时间**淘汰最久没唱的缓存（真听过的歌不会被误删）。
 * 2. **低于预留就回收**：[enforceReserve] 供「下载完成 / 切换设置」时调用，把空间拉回预留线以上。
 * 3. **启动清残留**：[cleanupLeftovers] 只清 `.download` / `.tmp` / `.decrypted` 这类**中间文件**
 *    —— 崩溃或断电后它们会静默占掉数百 MB，而清理它们对使用没有任何影响。
 *
 * ⚠️ 三条硬约束（见 AGENTS.md「本地歌曲缓存 = 公放曲库，绝不能整目录清空」）：
 * - 正在播放的歌、已点清单里的歌（[protectedProvider]）**永不删除**；
 * - 最近 15 分钟内落盘的文件不参与淘汰（可能是正在写入的下载）；
 * - 只删「能确认属于缓存」的媒体文件及其同名 sidecar，不碰任何目录。
 */
object SongCacheGuard {
    private const val TAG = "SongCache"

    /** 单曲下载预算：KTV 的 TS 普遍 30~80MB，取 96MB 作为「还能再下一首」的保守值。 */
    const val SONG_BUDGET_BYTES = 96L * 1024 * 1024

    /**
     * 预留线达不到时仍允许下载的**保底余量**（在 [SONG_BUDGET_BYTES] 之外）。
     *
     * 96 + 192 = 288MB 可用就允许点歌：够放一首 30~80MB 的 TS，也不会把系统盘写到危险水位。
     */
    private const val MIN_HEADROOM_BYTES = 192L * 1024 * 1024

    /** 15 分钟内写过的文件视为「正在写盘」，不参与淘汰。 */
    private const val RECENT_GRACE_MS = 15 * 60 * 1000L

    /**
     * 淘汰的**保底数量**：无论多缺空间，至少留这么多首可播的歌。
     *
     * 没有这条，低空间设备上会出现「预留线根本达不到（曲库本身占了 1GB），
     * 于是每次下载完成都把缓存删光」——公放曲库被清空、随机播歌选不出候选。
     */
    private const val MIN_KEEP_SONGS = 8

    /** 未完成下载的残留文件，超过这个时长才清理（短时间内的断点仍可续传）。 */
    private const val STALE_PARTIAL_MS = 24 * 60 * 60 * 1000L

    /**
     * 缓存**过期时间**：一首歌最后一次播放后超过 24 小时没再唱，就不再保留。
     *
     * KTV 的热门歌曲高度重复，当天点过的歌当天大概率还会再点；隔天没点的，
     * 重新下载的成本（几十秒）低于长期占着 30~80MB 的空间。`playLocalFile()`
     * 每次播放都会刷新 `lastModified`，所以「常唱」的歌永远不会过期。
     */
    const val CACHE_TTL_MS = 24L * 60 * 60 * 1000

    /** 缓存上限 = 总存储的这一比例，再夹在 [CACHE_CAP_MIN] / [CACHE_CAP_MAX] 之间。 */
    private const val CACHE_CAP_RATIO = 0.20
    private const val CACHE_CAP_MIN = 512L * 1024 * 1024
    private const val CACHE_CAP_MAX = 4L * 1024 * 1024 * 1024

    /** 解密中间文件的保护窗口（finalizeDownload 里会短暂存在）。 */
    private const val DECRYPTED_GRACE_MS = 10 * 60 * 1000L

    /** 是否为「未完成的中间文件」（不参与播放，也不计入缓存歌曲数）。 */
    private val PARTIAL_SUFFIXES = arrayOf(".download", ".tmp", ".decrypted")

    /** 播放器/歌词的同名附属文件，删歌时一并清掉，否则会留下碎片。 */
    private val SIDECAR_SUFFIXES = arrayOf(".original", ".accompany", ".lrc", ".decrypted", ".download", ".tmp")

    @Volatile var autoDelete: Boolean = true
    @Volatile var reserveBytes: Long = 1024L * 1024 * 1024

    /** 受保护的文件名（正在播 / 已点清单），由 MainActivity 注入。 */
    @Volatile var protectedProvider: () -> Set<String> = { emptySet() }

    /** 淘汰回调：把被删掉的文件名交给上层，用于同步清掉 `Song.path` 与下载记录。 */
    @Volatile var evictedListener: ((List<String>) -> Unit)? = null

    fun cacheDir(): File = AppPaths.cloudSongsDir

    fun freeBytes(): Long = runCatching { cacheDir().usableSpace }.getOrDefault(0L)

    /** 目录内全部文件（含未完成的中间文件）。 */
    fun allFiles(): List<File> = runCatching {
        cacheDir().listFiles()?.filter { it.isFile }.orEmpty()
    }.getOrDefault(emptyList())

    /** 可作为播放源的媒体文件（排除 `.download` / `.tmp` / `.decrypted`）。 */
    fun cachedFiles(): List<File> = allFiles().filter { file ->
        PARTIAL_SUFFIXES.none { file.name.endsWith(it, ignoreCase = true) }
    }

    fun cachedCount(): Int = cachedFiles().size

    fun cachedBytes(): Long {
        var total = 0L
        cachedFiles().forEach { total += it.length() }
        return total
    }

    /**
     * 「可用空间」扣掉预留后，是否还够再下一首歌。
     *
     * ⚠️ **预留是软目标，不能当成硬门槛**：曲库本身就占几百 MB，小容量设备上
     * 「预留 1GB」可能永远达不到。2026-12-05 现场：盒子可用 834MB、预留 1GB，
     * 结果每一首歌都判空间不足，点歌全部报「未加入已点」——机器有电有网却唱不了。
     * 所以预留线达不到时，只要还够「一首歌 + 保底余量」就放行；真正防写满靠
     * [SONG_BUDGET_BYTES] 与写入/解密前的硬护栏。
     */
    fun hasRoomForNewSong(): Boolean {
        val free = freeBytes()
        if (free - reserveBytes >= SONG_BUDGET_BYTES) return true
        return free >= SONG_BUDGET_BYTES + MIN_HEADROOM_BYTES
    }

    /** 下载前的空间不足提示文案（带上可用/预留，现场一眼能判断是空间还是网络问题）。 */
    fun roomFailureText(): String = "存储空间不足（可用 ${mb(freeBytes())}，需保留 ${mb(reserveBytes)}）" +
        if (!autoDelete) "，可在设置中开启「自动删歌」" else "，请先清理设备空间"

    /**
     * 腾出「预留空间 + 一首歌」的预算。
     *
     * 预留线不可达（盘太小）时退而求其次：只凑「一首歌 + 保底余量」，
     * 否则会把公放缓存删空却依然不达标。
     *
     * @return 实际删除的文件数
     */
    fun makeRoomForNewSong(reason: String): Int {
        val hardTarget = reserveBytes + SONG_BUDGET_BYTES
        val target = if (freeBytes() + cachedBytes() >= hardTarget) {
            hardTarget
        } else {
            SONG_BUDGET_BYTES + MIN_HEADROOM_BYTES
        }
        return evictUntil(target, reason)
    }

    /**
     * 缓存大小**自动上限**：总存储的 20%，夹在 512MB~4GB。
     *
     * 依据：8GB 老盒子 → 512MB（下限兜底，约 10 首歌）；16GB → 3.2GB（约 50 首）；
     * 32GB+ → 4GB（上限，再多就浪费盘了）。加上 [CACHE_TTL_MS] 的 24 小时过期，
     * 缓存实际占用 = min(热门歌曲 24h 的用量, 上限)。
     */
    fun cacheCapBytes(): Long = runCatching {
        val stat = android.os.StatFs(AppPaths.root.absolutePath)
        val total = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.JELLY_BEAN_MR2) {
            stat.totalBytes
        } else {
            @Suppress("DEPRECATION")
            stat.blockCount.toLong() * stat.blockSize.toLong()
        }
        (total * CACHE_CAP_RATIO).toLong().coerceIn(CACHE_CAP_MIN, CACHE_CAP_MAX)
    }.getOrDefault(CACHE_CAP_MIN)

    /**
     * **统一缓存策略入口**（2026-12-05 起）：过期 → 超限 → 预留线，依次执行。
     *
     * 调用时机：启动、每张歌曲下载完成后、每小时定时。
     * 每一步都遵守三条硬约束：受保护文件不删、15 分钟内落盘的不删、保底 [MIN_KEEP_SONGS] 首。
     */
    fun enforcePolicy(reason: String = "缓存维护"): Int {
        if (!autoDelete) return 0
        var removed = purgeExpired(reason)
        removed += trimToCap(reason)
        removed += enforceReserve(reason)
        return removed
    }

    /** 1) 过期清理：超过 [CACHE_TTL_MS] 没唱过的歌直接删（按最久未播放的先删）。 */
    private fun purgeExpired(reason: String): Int {
        val now = System.currentTimeMillis()
        val horizon = now - CACHE_TTL_MS
        val protectedNames = runCatching { protectedProvider() }.getOrDefault(emptySet())
        val candidates = cachedFiles()
            .filter { it.name !in protectedNames }
            .filter { now - it.lastModified() > RECENT_GRACE_MS }
            .sortedBy { it.lastModified() }
        if (candidates.none { it.lastModified() < horizon }) return 0

        val removed = ArrayList<String>()
        var remaining = cachedCount()
        for (file in candidates) {
            if (remaining <= MIN_KEEP_SONGS) break
            if (file.lastModified() >= horizon) break   // 已按时间升序，后面都更新
            deleteSongFile(file)
            if (!file.exists()) {
                removed += file.name
                remaining--
            }
        }
        notifyRemoved("TTL 过期（$reason）", removed)
        return removed.size
    }

    /** 2) 超限清理：缓存总量超过 [cacheCapBytes] 时，按最久未播放淘汰到位。 */
    private fun trimToCap(reason: String): Int {
        val cap = cacheCapBytes()
        var used = cachedBytes()
        if (used <= cap) return 0
        val now = System.currentTimeMillis()
        val protectedNames = runCatching { protectedProvider() }.getOrDefault(emptySet())
        val candidates = cachedFiles()
            .filter { it.name !in protectedNames }
            .filter { now - it.lastModified() > RECENT_GRACE_MS }
            .sortedBy { it.lastModified() }
        val removed = ArrayList<String>()
        var remaining = cachedCount()
        for (file in candidates) {
            if (used <= cap || remaining <= MIN_KEEP_SONGS) break
            val size = file.length()
            deleteSongFile(file)
            if (!file.exists()) {
                removed += file.name
                used -= size
                remaining--
            }
        }
        notifyRemoved("超上限（$reason）", removed)
        return removed.size
    }

    /** 删除结果统一上报（日志 + evictedListener 同步 Song.path / 下载记录）。 */
    private fun notifyRemoved(reason: String, removed: List<String>) {
        if (removed.isEmpty()) return
        Log.i(TAG, "evicted ${removed.size} cached song(s) for $reason, free=${mb(freeBytes())}")
        MiliLog.notice(
            "CACHE 清理 reason=$reason 删除=${removed.size}首 " +
                "剩余=${cachedCount()}首/${mb(cachedBytes())} 可用=${mb(freeBytes())}",
        )
        runCatching { evictedListener?.invoke(removed) }
    }

    /**
     * 把可用空间拉回到预留线以上。
     *
     * ⚠️ 预留线可能**物理上达不到**：曲库本身就占近 1GB，若用户把预留设成 1GB，
     * 在一个只剩 1GB 的盘上，把缓存删光也凑不出 1GB —— 老版本会一路删到空，
     * 结果「空间没达标 + 公放曲库被清空」。这里先做可达性判断，达不到就直接跳过：
     * 「还能不能下歌」由 [hasRoomForNewSong] 逐首歌判断，不需要靠清空缓存来凑数。
     */
    fun enforceReserve(reason: String = "低于预留空间"): Int {
        if (!autoDelete) return 0
        if (freeBytes() >= reserveBytes) return 0
        var cacheBytes = 0L
        cachedFiles().forEach { cacheBytes += it.length() }
        if (freeBytes() + cacheBytes < reserveBytes) {
            MiliLog.warn(
                "CACHE 预留线不可达，跳过清理 free=${mb(freeBytes())} " +
                    "cache=${mb(cacheBytes)} reserve=${mb(reserveBytes)}",
            )
            return 0
        }
        return evictUntil(reserveBytes, reason)
    }

    /**
     * 确保至少 [bytes] 可用（不足时按最久未使用淘汰）。
     *
     * 用于「下载完成后还要再写一份等大文件」的场景（TS 解密），
     * 否则低空间设备会卡在解密这步失败，而界面上只显示一句含糊的下载失败。
     * @return 是否已达标
     */
    fun ensureFreeAtLeast(bytes: Long, reason: String = "空间不足"): Boolean {
        if (freeBytes() >= bytes) return true
        evictUntil(bytes, reason)
        return freeBytes() >= bytes
    }

    /**
     * 按**最久未使用**顺序删除缓存，直到可用空间达到 [targetFreeBytes]。
     *
     * 淘汰顺序取 `File.lastModified()`：`playLocalFile()` 每次真正播放都会刷新它，
     * 所以「最近唱过的歌」天然排在后面，不会出现「刚唱过就被删」。
     *
     * @return 实际删除的文件数
     */
    fun evictUntil(targetFreeBytes: Long, reason: String = "空间不足"): Int {
        if (!autoDelete) return 0
        if (freeBytes() >= targetFreeBytes) return 0
        val protectedNames = runCatching { protectedProvider() }.getOrDefault(emptySet())
        val now = System.currentTimeMillis()
        val candidates = cachedFiles()
            .filter { it.name !in protectedNames }
            .filter { now - it.lastModified() > RECENT_GRACE_MS }
            .sortedBy { it.lastModified() }

        val removed = ArrayList<String>()
        var remaining = cachedFiles().size
        for (file in candidates) {
            if (freeBytes() >= targetFreeBytes) break
            // 保底：至少留 MIN_KEEP_SONGS 首，宁可下载失败也不把公放曲库删空。
            if (remaining <= MIN_KEEP_SONGS) break
            val before = freeBytes()
            deleteSongFile(file)
            if (file.exists()) continue
            removed += file.name
            remaining--
            if (freeBytes() <= before) {
                // 删了却没腾出空间（只读挂载/配额异常），继续删也没有意义。
                Log.w(TAG, "evict made no progress after ${file.name}, stop")
                break
            }
        }
        notifyRemoved(reason, removed)
        return removed.size
    }

    /**
     * 空间急救：回收**中间文件**（不是正常歌曲），供曲库更新前腾地方。
     *
     * 与 [cleanupLeftovers] 的区别是阈值更激进（启动时保守，急救时只要确定不是
     * 正在写的下载就删）。`.download` 保留 6 小时，避免打断可续传的歌曲下载。
     * @return 释放的字节数
     */
    fun reclaimTemporaries(): Long {
        val now = System.currentTimeMillis()
        var freed = 0L
        allFiles().forEach { file ->
            val name = file.name.lowercase(Locale.ROOT)
            val reclaimable = when {
                name.endsWith(".tmp") -> true
                name.endsWith(".decrypted") -> now - file.lastModified() > 2 * 60 * 1000L
                name.endsWith(".download") -> now - file.lastModified() > 6 * 60 * 60 * 1000L
                else -> false
            }
            if (!reclaimable) return@forEach
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) freed += size
        }
        if (freed > 0) MiliLog.notice("CACHE 急救清理中间文件 ${freed / 1048576}MB")
        return freed
    }

    /**
     * 启动清理：只删**中间文件**，不碰任何正常歌曲。
     *
     * - `.decrypted`：解密中间产物，正常流程会立即改名覆盖，残留说明上次被杀；
     * - `.download` / `.tmp`：未完成下载，超过 [STALE_PARTIAL_MS] 即视为断点失效。
     */
    fun cleanupLeftovers(): Long {
        val now = System.currentTimeMillis()
        var freed = 0L
        allFiles().forEach { file ->
            val name = file.name.lowercase(Locale.ROOT)
            val stale = when {
                name.endsWith(".decrypted") -> now - file.lastModified() > DECRYPTED_GRACE_MS
                name.endsWith(".download") || name.endsWith(".tmp") ->
                    now - file.lastModified() > STALE_PARTIAL_MS
                else -> false
            }
            if (!stale) return@forEach
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) freed += size
        }
        if (freed > 0) {
            Log.i(TAG, "cleaned ${freed / 1048576}MB of stale partial files")
            MiliLog.notice("CACHE 启动清理残留 ${freed / 1048576}MB")
        }
        return freed
    }

    /** 单行统计，便于远程日志检索。 */
    fun stats(): String = "缓存=${cachedCount()}首/${mb(cachedBytes())} " +
        "可用=${mb(freeBytes())} 预留=${mb(reserveBytes)} " +
        "上限=${mb(cacheCapBytes())} TTL=24h auto=${if (autoDelete) 1 else 0}"

    /** 删一首歌及其同名 sidecar（`xxx.original.ts` / `xxx.lrc` 等）。 */
    private fun deleteSongFile(file: File) {
        val dir = file.parentFile
        val base = file.name.substringBeforeLast('.')
        if (dir != null && base.isNotEmpty()) {
            dir.listFiles()?.forEach { sibling ->
                if (!sibling.isFile || sibling.name == file.name) return@forEach
                if (!sibling.name.startsWith("$base.", ignoreCase = true)) return@forEach
                // 只认 `xxx.<sidecar>.<ext>`：这样 `123.ts` 不会误删同前缀的 `1234.ts`。
                val rest = sibling.name.substring(base.length + 1).lowercase(Locale.ROOT)
                val sidecar = SIDECAR_SUFFIXES.any { rest.startsWith(it.removePrefix(".")) }
                if (sidecar) {
                    SongFileValidator.forget(sibling)
                    runCatching { sibling.delete() }
                }
            }
        }
        SongFileValidator.forget(file)
        runCatching { file.delete() }
    }

    private fun mb(bytes: Long): String =
        String.format(Locale.ROOT, "%.1fMB", bytes / 1024.0 / 1024.0)
}
