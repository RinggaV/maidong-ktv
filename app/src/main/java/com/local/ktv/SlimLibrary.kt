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
     * 顺序 = 下载优先级：
     * 1. `gh-proxy.com` / `ghfast.top`：国内公共 GitHub 加速（2026-12-04 实测可用、支持 Range）；
     * 2. 官方 GitHub：兜底，也是最可信的一份。
     *
     * ⚠️ 描述文件（`library.json`）**先从 GitHub 取**，取不到才用代理 —— md5 以官方为准，
     * 这样即使代理不可信，篡改后的库也会被校验拦下。
     *
     * 有自己的静态服务器时，把基址插到数组最前面即可（放 `library.json` + `muse-slim.db.gz` 两个文件）。
     */
    private const val GITHUB_BASE =
        "https://github.com/RinggaV/maidong-ktv/releases/download/library"

    private val MIRRORS = arrayOf(
        "https://gh-proxy.com/$GITHUB_BASE",
        "https://ghfast.top/$GITHUB_BASE",
        GITHUB_BASE,
    )

    /** 取描述文件时的尝试顺序：官方优先（可信），失败再用代理。 */
    private val DESCRIPTOR_ORDER = arrayOf(GITHUB_BASE, "https://gh-proxy.com/$GITHUB_BASE")

    private const val DESCRIPTOR = "library.json"
    private const val PAYLOAD = "muse-slim.db.gz"
    private const val MARGIN_BYTES = 48L * 1024 * 1024
    private const val MIN_FREE_AFTER_WRITE = 32L * 1024 * 1024

    data class Descriptor(
        val version: String,
        val md5: String,
        val size: Long,
        val dbSize: Long,
    )

    private val target: File get() = MuseDatabase.defaultDbFile()

    private fun partialGz(): File = File(target.parentFile, "${target.name}-slim.gz.download")

    private fun partialDb(): File = File(target.parentFile, "${target.name}.download")

    /** 取镜像上的库描述；都不可达时返回 null（调用方回落官方同步）。 */
    fun fetchDescriptor(): Descriptor? {
        for (base in DESCRIPTOR_ORDER) {
            val text = runCatching { getText("$base/$DESCRIPTOR") }.getOrNull() ?: continue
            val json = runCatching { JSONObject(text) }.getOrNull() ?: continue
            val version = json.optString("version").trim()
            val md5 = json.optString("md5").trim()
            val size = json.optLong("size", 0L)
            if (version.isEmpty() || md5.isEmpty() || size <= 0) {
                Log.w(TAG, "descriptor invalid at $base")
                continue
            }
            return Descriptor(version, md5, size, json.optLong("dbSize", 0L))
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
            downloadFromMirrors(gz, descriptor.size) { pct ->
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
     * 依次尝试 [MIRRORS]，任意一个成功就结束；每个镜像最多试 2 次。
     *
     * 换镜像时**不清空已下载的部分**：所有镜像给的是同一个文件（md5 已固定），
     * 半截文件可以从下一个镜像继续续传。
     */
    private fun downloadFromMirrors(
        dest: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
    ) {
        var lastError: Throwable? = null
        for (base in MIRRORS) {
            val host = base.substringAfter("//").substringBefore("/")
            val url = "$base/$PAYLOAD"
            repeat(2) { attempt ->
                try {
                    downloadOnce(url, dest, expectedSize, onProgress)
                    MiliLog.info("SLIM-LIB 下载完成 host=$host size=${dest.length() / 1048576}MB")
                    return
                } catch (error: Throwable) {
                    lastError = error
                    Log.w(TAG, "mirror $host attempt ${attempt + 1} failed: ${error.message}")
                    MiliLog.warn(
                        "SLIM-LIB 镜像失败 host=$host attempt=${attempt + 1} " +
                            "${error.javaClass.simpleName}: ${error.message}",
                    )
                    Thread.sleep(800L)
                }
            }
        }
        throw lastError ?: IllegalStateException("精简曲库下载失败：所有镜像均不可用")
    }

    /**
     * 单次下载（支持断点续传）。
     *
     * 服务器返回 206 时追加写；返回 200（不支持 Range）时清空重下。
     */
    private fun downloadOnce(
        url: String,
        dest: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
    ) {
        var offset = if (dest.exists()) dest.length() else 0L
        if (expectedSize > 0 && offset >= expectedSize) {
            dest.delete()
            offset = 0L
        }
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 45_000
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
            if (offset > 0) MiliLog.info("SLIM-LIB 续传 from ${offset / 1048576}MB")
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
        } finally {
            conn.disconnect()
        }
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
