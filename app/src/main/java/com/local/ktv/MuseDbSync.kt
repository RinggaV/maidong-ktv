package com.local.ktv

import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestInputStream
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher

/**
 * 官方曲库同步：login → cookie → sqlite/sync → 下载 → 解压安装。
 *
 * 这是原版「时光KTV / 麦动」的曲库分发方式，取代此前临时使用的分片分发方案。
 * 授权门控发生在服务端(未授权设备 sync 返回空 files)，本地只负责完整复刻请求协议。
 *
 * ## 低存储空间设备的峰值控制（v1.6.0 起）
 *
 * 曲库压缩包约 430MB、解压后约 965MB。老版本在安装阶段会出现
 * 「旧库 965 + 新库 965 + 压缩包 430 ≈ 2.36GB」三份共存，8GB 的老盒子（可用常常只有 1~2GB）
 * 到这一步就 ENOSPC。现在按**实测可用空间**选路径（`need` 见 [planSpace]，当前约 1.06GB）：
 *
 * | 可用空间 | 路径 | 峰值 |
 * |---|---|---|
 * | ≥ 压缩包 + need + 160MB | 先落压缩包 → 校验 → 解压 → 安装（保留旧库可回退） | ≈1.65GB |
 * | ≥ need | **边下边解压**（不落压缩包）→ 校验 → 安装（保留旧库） | ≈1.93GB* |
 * | ≥ need - 旧库 | 边下边解压，**先删旧库**再安装 | ≈1.0GB |
 * | 更低 | 先回收歌曲缓存/中间文件再判断；仍不够则明确报错（不再白下 430MB） | — |
 *
 * \* 保留旧库时的实际峰值 = 旧库 + 新库 ≈1.93GB；若可用空间只够一份，会走「先删旧库」这行。
 * 结论：**1.1GB 可用空间即可完成曲库更新**（早期版本要 1.29GB，卡死了大量设备）。
 *
 * 关键收益：**任何情况下都不再落 430MB 的 `.gz` 临时文件**（除空间充裕时为了「校验后再解压」
 * 的可回退性），并且空间紧张时不再同时保留新旧两份曲库。下载/解压过程中每 64MB 校验一次
 * 剩余空间，一旦低于 32MB 立即中止并给出可读原因，避免把系统分区写到 0 字节。
 */
object MuseDbSync {
    private const val TAG = "MuseDbSync"
    private const val LOGIN_URL = "https://mconn.cherryonline.cn/mls-api/v1/login"
    private const val SYNC_URL = "https://mconn.cherryonline.cn/mls-api/v1/sqlite/sync"
    private const val RSA_PUBLIC_KEY =
        "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAucL0oFErd7REM6TSNa3EZdN1YaOs4J1eCybLPyoQ9ru3q1HU67agC9FzhrCG/RvAQUya5iPmQ8Caed05vqcCVcyJChmkSOGQ7DVShe2rGuTMNlpoRV6UzfcraaVS++7m2K/+kSZJ8OAhhhVuqPruMjsFYpdtstAwvyZT28b+eENwzpp9UHqsooZc7FZ0H8kTbs6XMkw4nIWo+4HoPAhNLEY+xdHvwY6drF/3WDTvsaoMrs73TVQCEEHzZNIz2H/is9VLMnIyOfnfcJi9br78Fj2xHzxu3sAySBOTVLmUMxqYh/g1ox5OXGcW93HJkQLkBi42tFAEkWYlYyl93+jbbQIDAQAB"
    private const val MUSIC_FILE_TYPE = 214
    private const val CHANNEL = "common"
    private const val MODE = "ott"
    private const val IP = "172.16.32.15"

    /**
     * 压缩包 → 解压后的大小倍率。实测 430MB → 965MB（2.24×），取 2.35 留一点增长余量。
     *
     * ⚠️ 不要再调回 2.4/2.5：这个系数直接决定「1.2GB 可用空间的设备能不能更新」。
     * 2.4+256MB 余量会把门槛推到 1288MB，恰好卡死大量 8GB 老盒子（现场实测）。
     */
    private const val DB_EXPAND_RATIO = 2.35
    /** 取不到 Content-Length 时的解压后大小兜底（当前约 965MB）。 */
    private const val FALLBACK_DB_BYTES = 980L * 1024 * 1024
    /**
     * 安装/解压期间要保留的余量。
     *
     * 只要 48MB：`guardFreeSpace` 每 64MB 还会硬校验一次（低于 32MB 立即中止），
     * 这层兜底足以保证不会把系统分区写爆；余量再大就只是白抬门槛。
     */
    private const val MARGIN_BYTES = 48L * 1024 * 1024
    /** 「压缩包也落盘」这条舒服路径额外需要的余量（只影响是否走可回退模式，不影响能否更新）。 */
    private const val COMFORT_BYTES = 160L * 1024 * 1024
    /** 解压后大小的经验下限：曲库再怎么变也不会低于这个数。 */
    private const val FLOOR_DB_BYTES = 900L * 1024 * 1024
    /** 写盘过程中剩余空间低于该值立即中止，保证系统还能正常运转。 */
    private const val MIN_FREE_AFTER_WRITE = 32L * 1024 * 1024

    private data class DbFile(val url: String, val md5: String, val version: String)

    /** 本次下载采用的空间策略。 */
    private class SpacePlan(
        /** true=先把压缩包落盘再解压（可校验、可重试）；false=边下边解压（省 430MB）。 */
        val useCompressedFile: Boolean,
        /** true=开始之前先删掉旧曲库（低空间设备唯一可行的路径）。 */
        val dropOldDb: Boolean,
    )

    private val target: File get() = MuseDatabase.defaultDbFile()

    // 原版「时光KTV」mls-api 登录使用的设备标识(已验证:用该 id 从任意网络
    // 调 sqlite/sync 都能返回文件;随机 id 或 b 前缀的 mad-api box id 均返回空)。
    // 注意 muse_open=0 并不阻止下载,真正门槛是 mls 登录的 device_id。
    private val deviceId: String = "s00e04b021b2d"

    /** 取远端曲库版本；失败返回 null。版本取自 files[0].date(毫秒时间戳)。 */
    fun fetchVersion(): String? = runCatching {
        val cookie = login() ?: return null
        val file = sync(cookie) ?: return null
        file.version
    }.getOrNull()

    /**
     * 下载并安装曲库。
     * @param onProgress (百分比, 明细文案)；明细非空时优先显示（如「正在解压曲库 512MB」），
     *        因为解压/校验阶段很慢，只给百分比会让界面长时间不动、看着像卡死。
     */
    @Synchronized
    fun download(onProgress: (Int, String?) -> Unit): File {
        val cookie = login() ?: error("登录曲库服务失败")
        val file = sync(cookie) ?: error("曲库同步失败或无可用文件")
        val version = file.version

        val dir = target.parentFile ?: error("曲库目录不可用")
        val gzFile = File(dir, "${target.name}.gz.download")
        val tmpDb = File(dir, "${target.name}.download")
        // 崩溃/断电留下的临时文件会静默吃掉上百 MB（老设备上正是「空间不足」的常见来源），
        // 本次一定会重新生成，先无条件清掉。
        cleanupStaleTemporaries(dir, gzFile, tmpDb)

        var conn: HttpURLConnection? = null
        try {
            val connection = openConnection(file.url)
            conn = connection
            val code = connection.responseCode
            check(code in 200..299) { "HTTP $code" }
            val compressedBytes = connection.contentLengthCompat()
            val plan = planSpace(dir, compressedBytes, onProgress)

            if (plan.dropOldDb) {
                // ⚠️ 低空间设备唯一可行的路径：旧库与新库无法同时容下。
                // 删除后若下载失败，App 会显示「曲库初始化失败」并允许重新下载，不会闪退，
                // 也不会出现「半份曲库被当成好库打开」。
                val oldBytes = if (target.exists()) target.length() else 0L
                MiliLog.warn(
                    "MUSE-DB 空间紧张，先删除旧曲库 free=${mb(dir.usableSpace)} old=${mb(oldBytes)}",
                )
                onProgress(0, "空间紧张，先移除旧曲库再安装新曲库")
                if (target.exists() && !target.delete()) error("无法移除旧曲库（可能仍被占用）")
            }
            if (plan.useCompressedFile) {
                onProgress(0, "正在下载曲库 0%")
                downloadToFile(connection, gzFile) { pct ->
                    onProgress((pct * 78 / 100).coerceIn(0, 78), "正在下载曲库 $pct%")
                }
                onProgress(80, "正在校验曲库文件")
                if (file.md5.isNotEmpty()) {
                    check(md5(gzFile).equals(file.md5, ignoreCase = true)) { "曲库文件校验失败" }
                }
                onProgress(82, "正在解压曲库 0MB")
                decompress(gzFile, tmpDb, onProgress)
                // 解压完立刻删压缩包：安装阶段就不会是「旧库 + 新库 + 压缩包」三份共存。
                runCatching { gzFile.delete() }
            } else {
                onProgress(0, "正在下载并解压曲库 0MB")
                val actualMd5 = streamDecompress(connection, tmpDb, onProgress)
                onProgress(94, "正在校验曲库文件")
                if (file.md5.isNotEmpty() && !actualMd5.equals(file.md5, ignoreCase = true)) {
                    error("曲库文件校验失败")
                }
            }

            onProgress(96, "正在安装曲库")
            install(tmpDb, keepBackup = !plan.dropOldDb)
            saveVersion(version)
            onProgress(100, "曲库就绪")
            MiliLog.info(
                "MUSE-DB install OK version=$version size=${mb(target.length())} " +
                    "mode=${if (plan.useCompressedFile) "gz" else "stream"} " +
                    "dropOld=${plan.dropOldDb} free=${mb(dir.usableSpace)}",
            )
            return target
        } finally {
            conn?.disconnect()
            // 失败时两个临时文件都要清掉：残留的 .gz.download(430MB) + .download(965MB)
            // 白占约 1.4GB，反复重试时正是"空间不足"的常见来源。
            // 成功路径上 tmpDb 已 rename 成正式库、gz 已删除，这里的 delete 是空操作。
            runCatching { gzFile.delete() }
            runCatching { tmpDb.delete() }
        }
    }

    /**
     * 按**当前真实可用空间**决定走哪条路（见类注释的表格）。
     *
     * 门槛计算（这是低空间设备能不能更新的关键，改动前先看现场数据）：
     * ```
     * 解压后大小 ≈ max(压缩包 × 2.35, 旧库实测 + 8MB, 900MB)
     * 需要空间   = 解压后大小 + 48MB
     * ```
     * 当前曲库：压缩包 430MB → 推算 1010MB，实测解压后 965MB → need ≈ 1058MB。
     * 也就是说 **1.1GB 可用空间就能更新**；不再像早期那样要 1.29GB。
     */
    private fun planSpace(
        dir: File,
        compressedBytes: Long,
        onProgress: (Int, String?) -> Unit,
    ): SpacePlan {
        val oldDbBytes = if (target.exists()) target.length() else 0L
        val expectedDb = maxOf(
            if (compressedBytes > 0) (compressedBytes * DB_EXPAND_RATIO).toLong() else 0L,
            if (oldDbBytes > 0) oldDbBytes + 8L * 1024 * 1024 else 0L,
            FLOOR_DB_BYTES,
        )
        val need = expectedDb + MARGIN_BYTES
        var free = dir.usableSpace
        MiliLog.info(
            "DB-SPACE free=${mb(free)} old=${mb(oldDbBytes)} compressed=${mb(compressedBytes)} " +
                "expectDb=${mb(expectedDb)} need=${mb(need)}",
        )

        // 1. 空间充裕：压缩包也落盘（先校验、失败可回退旧库）
        if (compressedBytes > 0 && free >= compressedBytes + need + COMFORT_BYTES) {
            return SpacePlan(useCompressedFile = true, dropOldDb = false)
        }
        // 2. 中等：边下边解压，旧库保留
        if (free >= need) return SpacePlan(useCompressedFile = false, dropOldDb = false)
        // 3. 紧张：旧库占着约 1GB，删掉它换空间（新库装好后即可用）
        if (free + oldDbBytes >= need) return SpacePlan(useCompressedFile = false, dropOldDb = true)

        // 4. 还不够：先回收歌曲缓存 + 中间文件，再判断一次
        onProgress(0, "空间不足，正在清理缓存")
        val evicted = SongCacheGuard.evictUntil(need, "曲库更新")
        val reclaimed = SongCacheGuard.reclaimTemporaries()
        free = dir.usableSpace
        MiliLog.warn(
            "DB-SPACE rescue evicted=${evicted}首 reclaimed=${mb(reclaimed)} " +
                "free=${mb(free)} need=${mb(need)}",
        )
        if (free >= need) return SpacePlan(useCompressedFile = false, dropOldDb = false)
        if (free + oldDbBytes >= need) return SpacePlan(useCompressedFile = false, dropOldDb = true)

        val cleaned = buildString {
            if (evicted > 0) append("已清理 $evicted 首歌曲缓存")
            if (reclaimed > 0) {
                if (isNotEmpty()) append("、")
                append("已清理 ${mb(reclaimed)} 临时文件")
            }
        }
        error(
            "存储空间不足：曲库更新需要约 ${gb(need)} 可用空间，当前 ${gb(free)}" +
                if (cleaned.isEmpty()) {
                    "。请清理设备空间，或在「设置 → 数据设置」里调低「预留存储空间」后重试"
                } else {
                    "（$cleaned，仍不够）。请在「设置 → 数据设置」里调低「预留存储空间」，或清理设备上的其他文件"
                },
        )
    }

    private fun saveVersion(version: String) {
        runCatching { File(target.parentFile, "db_version.txt").writeText(version) }
    }

    private fun cleanupStaleTemporaries(dir: File, gzFile: File, tmpDb: File) {
        runCatching { gzFile.delete() }
        runCatching { tmpDb.delete() }
        // `.backup` 只在正式库存在时才可安全删除；否则它可能是崩溃前唯一可用的曲库，
        // 交由 DatabaseBootstrapper.recoverStaleFiles() 恢复。
        if (target.exists()) runCatching { File(dir, "${target.name}.backup").delete() }
    }

    /**
     * 安装：rename 而不是 copy——不产生第二份数据。
     * @param keepBackup true=旧库改名为 `.backup` 暂留，新库就位后再删（可回退）
     */
    private fun install(tmpDb: File, keepBackup: Boolean) {
        // 清理残留 SQLite 日志文件，防止新库被旧 journal/WAL 回放导致损坏。
        listOf("-journal", "-wal", "-shm").forEach { suffix ->
            runCatching { File(target.parentFile, "${target.name}$suffix").delete() }
        }
        val backup = File(target.parentFile, "${target.name}.backup")
        if (keepBackup && target.exists()) {
            backup.delete()
            check(target.renameTo(backup)) { "无法备份旧曲库" }
            if (!tmpDb.renameTo(target)) {
                backup.renameTo(target)
                error("无法安装下载的曲库")
            }
            backup.delete()
        } else {
            if (target.exists() && !target.delete()) error("无法移除旧曲库（可能仍被占用）")
            check(tmpDb.renameTo(target)) { "无法安装下载的曲库" }
        }
    }

    private fun login(): String? {
        val encrypted = rsaEncrypt(RSA_PUBLIC_KEY, """{"device_id":"$deviceId"}""")
        val body = JSONObject()
            .put("encrypted_data", encrypted)
            .put("ip", IP)
            .put("dns", "")
            .put("router", "")
            .put("subnet_mask", "255.255.255.0")
            .put("channel", CHANNEL)
            .put("mode", MODE)
            .toString()
        return postForCookie(LOGIN_URL, body)
    }

    private fun sync(cookie: String): DbFile? {
        val body = JSONObject()
            .put("last_sync_at", 0)
            .put("music_file_type", MUSIC_FILE_TYPE)
            .toString()
        val resp = postJson(SYNC_URL, body, cookie) ?: return null
        val files = resp.optJSONArray("files") ?: return null
        if (files.length() == 0) return null
        val f = files.getJSONObject(0)
        val url = f.optString("url")
        if (url.isBlank()) return null
        val version = f.optLong("date", 0L).takeIf { it > 0 }?.toString()
            ?: f.optString("day").takeIf(String::isNotBlank)
            ?: f.optLong("db_vc", 0L).takeIf { it > 0 }?.toString()
            ?: "0"
        return DbFile(url, f.optString("md5"), version)
    }

    /** POST 并捕获 Set-Cookie 中的 muse-portal-connector。 */
    private fun postForCookie(url: String, jsonBody: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("User-Agent", "MaidongKTV/1.2")
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                MiliLog.warn("MUSE-DB login HTTP ${conn.responseCode} (url=$url)")
                return null
            }
            conn.inputStream.use { it.readBytes() }
            // 遍历全部 Set-Cookie 头（服务端/网关可能返回多条，getHeaderField 只取其中一条）。
            val cookies = conn.headerFields.entries
                .filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }
            cookies.asSequence()
                .map { it.substringBefore(';').trim() }
                .firstOrNull { it.startsWith("muse-portal-connector=") }
                ?: conn.getHeaderField("Set-Cookie")
                    ?.substringBefore(';')
                    ?.takeIf { it.startsWith("muse-portal-connector=") }
        } catch (error: Throwable) {
            Log.w(TAG, "login failed: ${error.message}")
            // 老设备上最常见的就是证书链校验失败（SSLHandshakeException），必须上报。
            MiliLog.warn("MUSE-DB login error: ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun postJson(url: String, jsonBody: String, cookie: String): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                instanceFollowRedirects = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Accept", "*/*")
                setRequestProperty("Cookie", cookie)
                setRequestProperty("User-Agent", "MaidongKTV/1.2")
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) {
                MiliLog.warn("MUSE-DB sync HTTP ${conn.responseCode} (url=$url)")
                return null
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(text)
        } catch (error: Throwable) {
            Log.w(TAG, "sync failed: ${error.message}")
            MiliLog.warn("MUSE-DB sync error: ${error.javaClass.simpleName}: ${error.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun openConnection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 120_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MaidongKTV/1.2")
            setRequestProperty("Accept", "*/*")
        }

    /** 把响应体原样落盘（仅「空间充裕」路径使用），进度 0~99，按百分比去重。 */
    private fun downloadToFile(conn: HttpURLConnection, dest: File, onProgress: (Int) -> Unit) {
        val total = conn.contentLengthCompat()
        val startedAt = System.currentTimeMillis()
        var lastPercent = -1
        conn.inputStream.buffered(256 * 1024).use { input ->
            dest.outputStream().buffered(256 * 1024).use { out ->
                val buffer = ByteArray(256 * 1024)
                var read = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    read += count
                    if (total > 0) {
                        val percent = ((read * 100) / total).toInt().coerceIn(0, 99)
                        // ⚠️ 必须按百分比去重：430MB 会读约 1700 个 256KB 分块，
                        // 每块都回调一次会把主线程 Looper 队列压满（界面卡死、整机 CPU 被
                        // 布局任务吃掉，下载本身也跟着变慢）。
                        if (percent != lastPercent) {
                            lastPercent = percent
                            onProgress(percent)
                            if (percent % 10 == 0) {
                                val seconds = ((System.currentTimeMillis() - startedAt) / 1000.0)
                                    .coerceAtLeast(0.001)
                                MiliLog.info(
                                    "MUSE-DB progress $percent% " +
                                        "${read / 1048576}MB/${total / 1048576}MB " +
                                        "${String.format(Locale.ROOT, "%.2f", read / 1048576.0 / seconds)}MB/s",
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    /** 解压已落盘的压缩包（进度固定 84%，靠明细文案体现进度）。 */
    private fun decompress(gzFile: File, tmpDb: File, onProgress: (Int, String?) -> Unit) {
        GZIPInputStream(gzFile.inputStream().buffered(256 * 1024), 256 * 1024).use { gz ->
            BufferedOutputStream(FileOutputStream(tmpDb), 256 * 1024).use { out ->
                val buffer = ByteArray(256 * 1024)
                var written = 0L
                var lastStep = -1L
                while (true) {
                    val count = gz.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    written += count
                    // 解压约 1GB、在该设备上要几分钟：每 64MB 报一次，界面才不会像是卡死。
                    val step = written / (64L * 1024 * 1024)
                    if (step != lastStep) {
                        lastStep = step
                        guardFreeSpace(tmpDb)
                        onProgress(84, "正在解压曲库 ${written / 1048576}MB")
                    }
                }
            }
        }
    }

    /**
     * **边下边解压**：压缩流不落盘，直接 gzip 解码写入 `.download`。
     * 峰值只多出一份解压后的库（约 965MB），比老实现少占 430MB。
     *
     * 压缩流的 MD5 由 [DigestInputStream] 同步计算，用于安装前的完整性校验。
     * @return 压缩流的 MD5（大写十六进制）
     */
    private fun streamDecompress(
        conn: HttpURLConnection,
        dest: File,
        onProgress: (Int, String?) -> Unit,
    ): String {
        val digest = MessageDigest.getInstance("MD5")
        val total = conn.contentLengthCompat()
        val counting = CountingInputStream(conn.inputStream.buffered(256 * 1024))
        val startedAt = System.currentTimeMillis()
        var lastPercent = -1
        var lastStep = -1L
        var written = 0L
        GZIPInputStream(DigestInputStream(counting, digest), 256 * 1024).use { gz ->
            BufferedOutputStream(FileOutputStream(dest), 256 * 1024).use { out ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val count = gz.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    written += count
                    val percent = if (total > 0) {
                        (counting.count * 100 / total).toInt().coerceIn(0, 93)
                    } else {
                        // 服务端没给 Content-Length（chunked）时按解压量估算，
                        // 否则进度会一直停在 0%，看着像卡死。
                        (written * 100 / FALLBACK_DB_BYTES).toInt().coerceIn(0, 93)
                    }
                    val step = written / (64L * 1024 * 1024)
                    if (step != lastStep) {
                        lastStep = step
                        // 每 64MB 检查一次剩余空间：宁可早停，也不要把系统分区写到 0。
                        guardFreeSpace(dest)
                        if (lastPercent < 0 || percent / 10 != lastPercent / 10) {
                            val seconds = ((System.currentTimeMillis() - startedAt) / 1000.0)
                                .coerceAtLeast(0.001)
                            MiliLog.info(
                                "MUSE-DB stream $percent% " +
                                    "已解压${written / 1048576}MB " +
                                    "已下载${counting.count / 1048576}MB " +
                                    "${String.format(Locale.ROOT, "%.2f", counting.count / 1048576.0 / seconds)}MB/s",
                            )
                        }
                    }
                    if (percent != lastPercent) {
                        // 文案始终带「已解压多少 MB」：边下边解压时百分比与解压量同步增长，
                        // 不会出现「只报百分比」和「只报 MB」两种文案来回跳的情况。
                        onProgress(percent, "正在下载并解压曲库 ${written / 1048576}MB")
                        lastPercent = percent
                    }
                }
                // GZIPInputStream 读完 gzip 尾部可能提前结束，剩余字节也要计入 MD5，
                // 否则「完整下载」会被误判成校验失败。这些字节还没经过 DigestInputStream，
                // 必须手工喂给 digest（此时 counting 尚未被 close）。
                val tail = ByteArray(64 * 1024)
                while (true) {
                    val rest = counting.read(tail)
                    if (rest < 0) break
                    if (rest > 0) digest.update(tail, 0, rest)
                }
            }
        }
        return digest.digest().joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    /** 写盘过程中的空间护栏：剩余空间低于 32MB 立即中止，别把系统分区写到 0。 */
    private fun guardFreeSpace(dest: File) {
        val free = runCatching { dest.parentFile?.usableSpace ?: 0L }.getOrDefault(0L)
        if (free < MIN_FREE_AFTER_WRITE) {
            error("存储空间不足：曲库写入中断（剩余 ${mb(free)}）")
        }
    }

    private fun rsaEncrypt(publicKeyBase64: String, plaintext: String): String = runCatching {
        val keyBytes = Base64.decode(publicKeyBase64.replace("\\s".toRegex(), ""), Base64.DEFAULT)
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(keyBytes))
        val cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        cipher.init(Cipher.ENCRYPT_MODE, publicKey)
        Base64.encodeToString(cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
    }.getOrDefault("")

    private fun md5(file: File): String {
        val digest = MessageDigest.getInstance("MD5")
        file.inputStream().buffered(256 * 1024).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02X".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    private fun mb(bytes: Long): String =
        String.format(Locale.ROOT, "%.1fMB", bytes / 1024.0 / 1024.0)

    private fun gb(bytes: Long): String =
        String.format(Locale.ROOT, "%.2fGB", bytes / 1024.0 / 1024.0 / 1024.0)

    /** 统计「从网络实际读了多少字节」，用于在边下边解压时给出下载进度。 */
    private class CountingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        var count: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) count++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) count += read
            return read
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) count += skipped
            return skipped
        }
    }
}
