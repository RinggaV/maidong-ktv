package com.local.ktv

import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.GZIPInputStream

/**
 * 精简曲库（slim library）分发。
 *
 * ## 为什么要有这条通道
 *
 * 官方 muse.db 解压后约 **988MB**，其中 77% 是索引（51 个，含 282MB 的 `disk_id` 系列、
 * 106MB 的 `name_trim` 系列 —— App 一个都不查）。低存储设备（可用常年 <1.2GB）光是
 * 「旧库 + 新库」就装不下。
 *
 * CI（`.github/workflows/library-slim.yml`）在 InstaBox 上把官方库瘦身成 374MB、gzip 后 142MB，
 * 挂到 Release 的**固定预发布标签 `library`**（必须是 prerelease，否则会顶掉 App 更新用的
 * `releases/latest`）。App 优先走这条，失败再回落到官方 [MuseDbSync]。
 *
 * ## 版本语义
 *
 * `library.json` 里的 `version` 就是官方 `sqlite/sync` 返回的 `date`（毫秒时间戳），
 * 与 `db_version.txt` 同一套比较逻辑 —— 30 天时效、强制更新都不受影响。
 *
 * ## 下载策略（针对国内访问 GitHub 慢）
 *
 * - **断点续传**：`Range: bytes=N-`，弱网下断了重连不会从头再来；
 * - **多镜像**：[MIRRORS] 从上到下试，任意一个能连上就够；
 * - **边下边解压**：空间紧张时不落 142MB 压缩包，直接解到 374MB 的新库（峰值最低）。
 */
object SlimLibrary {
    private const val TAG = "SlimLibrary"

    /**
     * 镜像基址，下面的文件名为 `library.json` 与 `muse-slim.db.gz`。
     *
     * 默认 GitHub Release；国内如果慢，把两个文件放到自己的服务器/Gitea 静态目录，
     * 把地址插到**前面**即可（例如 `http://ck.ac19.cn:6699/admin/maidong-ktv/releases/download/library`）。
     */
    private val MIRRORS = arrayOf(
        "https://github.com/RinggaV/maidong-ktv/releases/download/library",
    )

    private const val DESCRIPTOR = "library.json"
    private const val PAYLOAD = "muse-slim.db.gz"
    private const val MARGIN_BYTES = 48L * 1024 * 1024
    private const val MIN_FREE_AFTER_WRITE = 32L * 1024 * 1024

    data class Descriptor(
        val base: String,
        val version: String,
        val md5: String,
        val size: Long,
        val dbSize: Long,
    )

    private val target: File get() = MuseDatabase.defaultDbFile()

    private fun partialGz(): File = File(target.parentFile, "${target.name}-slim.gz.download")

    private fun partialDb(): File = File(target.parentFile, "${target.name}.download")

    /** 取镜像上的库描述；镜像都不可达时返回 null（调用方回落官方同步）。 */
    fun fetchDescriptor(): Descriptor? {
        for (base in MIRRORS) {
            val text = runCatching { getText("$base/$DESCRIPTOR") }.getOrNull() ?: continue
            val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val version = json.optString("version").trim()
            val md5 = json.optString("md5").trim()
            val size = json.optLong("size", 0L)
            if (version.isEmpty() || md5.isEmpty() || size <= 0) {
                Log.w(TAG, "descriptor invalid at $base")
                continue
            }
            return Descriptor(base, version, md5, size, json.optLong("dbSize", 0L))
        }
        return null
    }

    /**
     * 下载并安装精简曲库。
     *
     * @param onProgress (百分比, 明细文案)
     * @return 安装好的 muse.db
     */
    fun install(descriptor: Descriptor, onProgress: (Int, String?) -> Unit): File {
        val dir = target.parentFile ?: error("曲库目录不可用")
        val expectedDb = if (descriptor.dbSize > 0) descriptor.dbSize else 380L * 1024 * 1024
        ensureSpace(dir, expectedDb + MARGIN_BYTES, onProgress)

        val gz = partialGz()
        val tmpDb = partialDb()
        try {
            onProgress(0, "正在下载精简曲库 0%")
            downloadResumable("${descriptor.base}/$PAYLOAD", gz, descriptor.size) { pct ->
                onProgress((pct * 88 / 100).coerceIn(0, 88), "正在下载精简曲库 $pct%")
            }
            onProgress(89, "正在校验曲库文件")
            check(md5(gz).equals(descriptor.md5, ignoreCase = true)) { "精简曲库校验失败" }

            onProgress(90, "正在解压曲库 0MB")
            streamDecompress(gz, tmpDb, expectedDb, onProgress)
            // 解压完就删压缩包：安装阶段不同时占两份
            runCatching { gz.delete() }

            onProgress(97, "正在安装曲库")
            installFile(tmpDb)
            File(dir, "db_version.txt").writeText(descriptor.version)
            onProgress(100, "曲库就绪")
            MiliLog.info(
                "SLIM-LIB 安装完成 version=${descriptor.version} " +
                    "size=${target.length() / 1048576}MB free=${dir.usableSpace / 1048576}MB",
            )
            return target
        } finally {
            runCatching { gz.delete() }
            runCatching { tmpDb.delete() }
        }
    }

    /**
     * 空间预检：精简库只要 374MB 左右，先回收缓存再判断。
     * 这里不删旧库——镜像路径的峰值本来就比官方低得多，留着旧库能回退。
     */
    private fun ensureSpace(dir: File, need: Long, onProgress: (Int, String?) -> Unit) {
        var free = dir.usableSpace
        if (free >= need) return
        onProgress(0, "空间不足，正在清理缓存")
        SongCacheGuard.evictUntil(need, "精简曲库更新")
        songCacheReclaim()
        free = dir.usableSpace
        if (free < need) {
            error("存储空间不足：精简曲库需要约 ${mb(need)} 可用空间，当前 ${mb(free)}")
        }
    }

    private fun songCacheReclaim() {
        runCatching { SongCacheGuard.reclaimTemporaries() }
    }

    /**
     * 断点续传下载。
     *
     * 服务器返回 206 时追加写；返回 200（不支持 Range）时清空重下。
     * 中途断开只保留已下载部分，下次进来接着传。
     */
    private fun downloadResumable(
        url: String,
        dest: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
    ) {
        var lastError: Throwable? = null
        repeat(3) { attempt ->
            try {
                val existing = if (dest.exists()) dest.length() else 0L
                if (expectedSize > 0 && existing >= expectedSize) {
                    dest.delete()
                }
                var offset = if (dest.exists()) dest.length() else 0L
                if (attempt == 0 && offset > 0) {
                    MiliLog.info("SLIM-LIB 续传 from ${offset / 1048576}MB")
                }
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "MaidongKTV/1.2")
                    setRequestProperty("Accept", "*/*")
                    if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
                }
                try {
                    val code = conn.responseCode
                    if (code == HttpURLConnection.HTTP_OK) {
                        offset = 0L   // 服务器忽略 Range：从头写
                    } else if (code != 206) {
                        error("HTTP $code")
                    }
                    val bodyLength = conn.contentLengthCompat()
                    val total = if (code == 206 && bodyLength > 0) offset + bodyLength else bodyLength
                    var written = offset
                    var lastPercent = -1
                    conn.inputStream.buffered(256 * 1024).use { input ->
                        FileOutputStream(dest, offset > 0).use { raw ->
                            BufferedOutputStream(raw, 256 * 1024).use { out ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    out.write(buffer, 0, count)
                                    written += count
                                    if (total > 0) {
                                        val pct = (written * 100 / total).toInt().coerceIn(0, 99)
                                        if (pct != lastPercent) {
                                            lastPercent = pct
                                            onProgress(pct)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (expectedSize > 0 && dest.length() != expectedSize) {
                        error("下载长度不符：${dest.length()} != $expectedSize")
                    }
                    return
                } finally {
                    conn.disconnect()
                }
            } catch (error: Throwable) {
                lastError = error
                Log.w(TAG, "download attempt ${attempt + 1} failed: ${error.message}")
                MiliLog.warn("SLIM-LIB 下载失败 attempt=${attempt + 1}: ${error.javaClass.simpleName}")
                Thread.sleep(1_500L * (attempt + 1))
            }
        }
        throw lastError ?: IllegalStateException("精简曲库下载失败")
    }

    /** 边解压边落盘，每 64MB 校验剩余空间。 */
    private fun streamDecompress(
        gzFile: File,
        dest: File,
        expectedDb: Long,
        onProgress: (Int, String?) -> Unit,
    ) {
        GZIPInputStream(gzFile.inputStream().buffered(256 * 1024), 256 * 1024).use { gz ->
            BufferedOutputStream(FileOutputStream(dest), 256 * 1024).use { out ->
                val buffer = ByteArray(256 * 1024)
                var written = 0L
                var lastStep = -1L
                while (true) {
                    val count = gz.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    written += count
                    val step = written / (64L * 1024 * 1024)
                    if (step != lastStep) {
                        lastStep = step
                        val free = runCatching { dest.parentFile?.usableSpace ?: 0L }.getOrDefault(0L)
                        if (free < MIN_FREE_AFTER_WRITE) {
                            error("存储空间不足：曲库写入中断（剩余 ${mb(free)}）")
                        }
                        val pct = if (expectedDb > 0) {
                            (90 + (written * 6 / expectedDb).toInt()).coerceIn(90, 96)
                        } else {
                            92
                        }
                        onProgress(pct, "正在解压曲库 ${written / 1048576}MB")
                    }
                }
            }
        }
    }

    /** 安装：旧库改名为 `.backup` 暂留，新库就位后再删，失败可回退。 */
    private fun installFile(tmpDb: File) {
        val backup = File(target.parentFile, "${target.name}.backup")
        if (target.exists()) {
            backup.delete()
            check(target.renameTo(backup)) { "无法备份旧曲库" }
            if (!tmpDb.renameTo(target)) {
                backup.renameTo(target)
                error("无法安装下载的曲库")
            }
            backup.delete()
        } else {
            check(tmpDb.renameTo(target)) { "无法安装下载的曲库" }
        }
    }

    private fun getText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MaidongKTV/1.2")
            setRequestProperty("Accept", "application/json")
        }
        return try {
            require(conn.responseCode == HttpURLConnection.HTTP_OK) { "HTTP ${conn.responseCode}" }
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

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
        String.format(Locale.ROOT, "%.0fMB", bytes / 1024.0 / 1024.0)

}
