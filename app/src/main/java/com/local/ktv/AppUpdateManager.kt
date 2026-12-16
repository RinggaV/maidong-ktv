package com.local.ktv

import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

/**
 * App 内更新（**带国内镜像加速**）。
 *
 * ## 为什么不再直接用 GitHub API
 *
 * 旧实现读 `api.github.com/repos/.../releases/latest`：国内多数网络下要么超时、要么被限流
 * （未认证 60 次/小时/IP，门店多台设备同出口很容易触发 403），表现为「检查更新失败」，而且
 * 拿到 APK 后还是从 `objects.githubusercontent.com` 直连，几十 MB 经常几 KB/s。
 *
 * 现在改为**描述文件 + 多镜像**，与 [SlimLibrary] 同一套策略：
 *
 * ```
 * update.json   （约 1KB，固定预发布标签 update 的附件）
 *    → 记录 version / versionCode / apk / size / sha256 / notes
 * APK（版本化 Release 的附件，约 23MB）
 *    → 依次尝试 gh-proxy.com → ghfast.top → github.com
 * ```
 *
 * - **描述文件**：先从 GitHub 取（可信），取不到再用代理；体积只有 1KB，慢也慢不到哪去；
 * - **APK**：优先走国内加速器，任意一个能连上就够；
 * - **断点续传**：`Range: bytes=N-`，弱网断了换镜像接着传，不从头再来；
 * - **完整性**：`size` + `sha256` 双重校验，代理即使不可信也换不掉包。
 *
 * 兼容：描述文件不可达时仍回落到旧的 `releases/latest` 接口，不会因为通道切换而失去更新能力。
 *
 * ## 发布侧约定（.github/workflows/build-instabox.yml）
 *
 * `publish=release` 时先上传 APK 到 `v<version>`，最后才更新 `update` 标签下的 `update.json`
 * —— 顺序反了会把「指向不存在的包」的描述推给所有设备。
 */
object AppUpdateManager {
    private const val TAG = "AppUpdate"

    /** 版本化 Release 的固定前缀（tag = `v<versionName>`）。 */
    private const val RELEASE_BASE = "https://github.com/RinggaV/maidong-ktv/releases/download"

    /** 更新描述文件所在的固定**预发布**标签（必须是 prerelease，否则会顶掉 updates/latest）。 */
    private const val UPDATE_TAG = "update"

    private const val DESCRIPTOR_URL = "$RELEASE_BASE/$UPDATE_TAG/update.json"

    /**
     * 公共 GitHub 加速器（2026-12-04 实测可用且支持 Range）。
     *
     * 顺序即下载优先级。有自己的静态服务器时，把基址插到数组最前面即可
     * （放 `update.json` 与对应 APK 的转发即可，代码不用改）。
     */
    private val PROXIES = arrayOf(
        "https://gh-proxy.com/",
        "https://ghfast.top/",
    )

    /** 兜底通道：描述文件取不到时仍按旧逻辑读 GitHub API。 */
    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/RinggaV/maidong-ktv/releases/latest"

    /** 下载 APK 前保留的余量。 */
    private const val MIN_FREE_MARGIN = 32L * 1024 * 1024

    /** 单个地址**连续无进展**的最大尝试次数（有进展的重试不计入，见 downloadFromMirrors）。 */
    private const val ATTEMPTS_PER_URL = 3

    /** 单个地址的总轮次上限，防止极端情况下死循环。 */
    private const val MAX_ROUNDS_PER_URL = 60

    /** 吞吐看门狗：窗口内低于该速度就判定连接假死，换下一个地址。 */
    private const val MIN_SPEED_BPS = 16L * 1024
    private const val SPEED_WINDOW_MS = 15_000L

    /** 低速/假死连接：直接换源，不在同一个连接上重试。 */
    private class SlowLinkException(message: String) : IllegalStateException(message)

    data class Release(
        val version: String,
        val versionCode: Int,
        val title: String,
        val notes: String,
        val apkName: String,
        /** 按优先级排列的下载地址（镜像在前、官方在后）。 */
        val apkUrls: List<String>,
        val size: Long,
        val sha256: String,
    )

    /**
     * 检查更新。[currentCode] 传 `BuildConfig.VERSION_CODE`；
     * 描述文件带 versionCode 时**只认 versionCode**（版本号改名也不会误判）。
     */
    fun check(currentVersion: String, currentCode: Int, result: (Result<Release?>) -> Unit) {
        Thread({
            result(runCatching {
                val release = runCatching { checkByDescriptor() }
                    .onFailure {
                        MiliLog.warn(
                            "UPDATE 描述文件不可用，回落 GitHub API：" +
                                "${it.javaClass.simpleName}: ${it.message}",
                        )
                    }
                    .getOrNull()
                    ?: checkByApi()
                if (release != null && isNewer(release, currentVersion, currentCode)) release else null
            })
        }, "update-check").start()
    }

    fun download(
        activity: Activity,
        release: Release,
        progress: (Int) -> Unit,
        result: (Result<File>) -> Unit,
    ) {
        val appContext = activity.applicationContext
        Thread({
            result(runCatching {
                val directory = File(appContext.externalCacheDir ?: appContext.cacheDir, "updates").apply { mkdirs() }
                val name = release.apkName.ifBlank { "maidong-ktv-${release.version}.apk" }
                val target = File(directory, name)
                val partial = File(directory, "$name.download")
                ensureSpace(directory, release.size, progress)
                downloadFromMirrors(release.apkUrls, partial, release.size, progress)
                try {
                    verify(appContext, partial, release)
                } catch (error: Throwable) {
                    // 坏包必须删掉：否则下次会「复用已下载」再失败一次
                    runCatching { partial.delete() }
                    throw error
                }
                target.delete()
                require(partial.renameTo(target)) { "无法保存安装包" }
                MiliLog.info(
                    "UPDATE 下载完成 ${release.version}(${release.versionCode}) " +
                        "size=${target.length() / 1048576}MB",
                )
                target
            })
        }, "update-download").start()
    }

    /**
     * 直接启动系统 Package Installer 安装 APK。
     *
     * Android 7+(API 24+) 必须用 FileProvider content:// URI；
     * Android 4.4–6.0(API 19–23) 的系统 PackageInstaller 不支持 content://，必须使用 file:// URI。
     */
    fun install(activity: Activity, apk: File) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } else {
                setDataAndType(Uri.fromFile(apk), "application/vnd.android.package-archive")
            }
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    // ---------------------------------------------------------------- 检查

    /** 读 update.json；多个来源按「GitHub → 代理」顺序尝试。 */
    private fun checkByDescriptor(): Release? {
        var lastError: Throwable? = null
        for (url in descriptorSources()) {
            try {
                val json = JSONObject(getText(url))
                val version = json.optString("version").trim().removePrefix("v")
                val apk = json.optString("apk").trim()
                val tag = json.optString("tag").trim()
                if (version.isEmpty() || apk.isEmpty()) {
                    lastError = IllegalStateException("update.json 缺少 version/apk")
                    continue
                }
                val canonical = json.optString("url").trim().takeIf { it.startsWith("http") }
                    ?: "$RELEASE_BASE/${tag.ifBlank { "v$version" }}/$apk"
                return Release(
                    version = version,
                    versionCode = json.optInt("versionCode", 0),
                    title = json.optString("title").ifBlank { "麦动 KTV $version" },
                    notes = json.optString("notes"),
                    apkName = apk,
                    apkUrls = withMirrors(canonical),
                    size = json.optLong("size", 0L),
                    sha256 = json.optString("sha256").trim(),
                )
            } catch (error: Throwable) {
                lastError = error
                Log.w(TAG, "descriptor failed at ${hostOf(url)}: ${error.message}")
            }
        }
        throw lastError ?: IllegalStateException("更新描述不可达")
    }

    /** 旧通道（GitHub API），仅在描述文件不可用时使用。 */
    private fun checkByApi(): Release? {
        val root = JSONObject(getText(LATEST_RELEASE_API))
        val version = root.optString("tag_name").trim().removePrefix("v")
        val assets = root.optJSONArray("assets")
        var apkName = ""
        var apkUrl = ""
        if (assets != null) {
            for (index in 0 until assets.length()) {
                val asset = assets.optJSONObject(index) ?: continue
                val name = asset.optString("name")
                val url = asset.optString("browser_download_url")
                if (name.endsWith(".apk", ignoreCase = true) || url.contains(".apk", ignoreCase = true)) {
                    apkName = name.ifBlank { "maidong-ktv-$version.apk" }
                    apkUrl = url
                    break
                }
            }
        }
        if (version.isBlank() || apkUrl.isBlank()) return null
        return Release(
            version = version,
            versionCode = 0,
            title = root.optString("name").ifBlank { "麦动 KTV $version" },
            notes = root.optString("body"),
            apkName = apkName,
            apkUrls = withMirrors(apkUrl),
            size = 0L,
            sha256 = "",
        )
    }

    private fun isNewer(release: Release, currentVersion: String, currentCode: Int): Boolean {
        if (release.versionCode > 0 && currentCode > 0) return release.versionCode > currentCode
        return compareVersions(release.version, currentVersion) > 0
    }

    /** 描述文件顺序：官方优先（可信）；不可达时再用代理。 */
    private fun descriptorSources(): List<String> =
        listOf(DESCRIPTOR_URL) + PROXIES.map { it + DESCRIPTOR_URL }

    /** APK 顺序：加速器优先（体积大）；官方兜底。 */
    private fun withMirrors(canonical: String): List<String> {
        if (canonical.isBlank()) return emptyList()
        return PROXIES.map { it + canonical } + canonical
    }

    // ---------------------------------------------------------------- 下载

    private fun ensureSpace(dir: File, size: Long, progress: (Int) -> Unit) {
        val need = (if (size > 0) size else 40L * 1024 * 1024) + MIN_FREE_MARGIN
        if (dir.usableSpace >= need) return
        progress(0)
        // 只有同一存储卷上的歌曲缓存才有回收意义（内部存储 /data 与 /storage/emulated/0 不是一卷）
        if (sameVolume(dir, SongCacheGuard.cacheDir())) {
            runCatching { SongCacheGuard.evictUntil(need, "应用更新") }
            runCatching { SongCacheGuard.reclaimTemporaries() }
        }
        val free = dir.usableSpace
        if (free < need) {
            error("存储空间不足：更新包需要约 ${mb(need)}，当前可用 ${mb(free)}")
        }
    }

    private fun downloadFromMirrors(
        urls: List<String>,
        dest: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
    ) {
        if (urls.isEmpty()) error("没有可用的下载地址")
        if (expectedSize > 0 && dest.exists() && dest.length() == expectedSize) {
            MiliLog.info("UPDATE 复用已下载的安装包 ${dest.length() / 1048576}MB")
            return
        }
        var lastError: Throwable? = null
        for (url in urls) {
            val host = hostOf(url)
            var stalled = 0
            var rounds = 0
            while (stalled < ATTEMPTS_PER_URL && rounds < MAX_ROUNDS_PER_URL) {
                rounds++
                val before = if (dest.exists()) dest.length() else 0L
                try {
                    downloadOnce(url, dest, expectedSize, onProgress)
                    MiliLog.info("UPDATE 镜像成功 host=$host size=${dest.length() / 1048576}MB")
                    return
                } catch (error: Throwable) {
                    lastError = error
                    val after = if (dest.exists()) dest.length() else 0L
                    val gained = after - before
                    Log.w(TAG, "mirror $host round $rounds failed, +$gained bytes: ${error.message}")
                    if (error is SlowLinkException) {
                        MiliLog.warn("UPDATE 换源 host=$host ${error.message}")
                        break
                    }
                    if (gained > 0) {
                        // **有进展就不算失败**：弱网/代理常在几 MB 处掐断连接，
                        // 直接换源会白白丢掉已下的部分，继续从断点续传才是对的。
                        MiliLog.warn(
                            "UPDATE 断点续传 host=$host at ${after / 1048576}MB " +
                                "(${error.javaClass.simpleName})",
                        )
                        continue
                    }
                    stalled++
                    MiliLog.warn(
                        "UPDATE 镜像失败 host=$host attempt=$stalled " +
                            "${error.javaClass.simpleName}: ${error.message}",
                    )
                    Thread.sleep(800L * stalled)
                }
            }
        }
        throw lastError ?: IllegalStateException("更新包下载失败：所有地址均不可用")
    }

    /**
     * 单次下载（支持断点续传）。
     *
     * 服务器返回 206 时追加写；返回 200（忽略 Range）时清空重下。
     * 换镜像时**保留已下载部分**：同一份 APK、同一个 sha256，半截文件可以接着传。
     */
    private fun downloadOnce(
        url: String,
        dest: File,
        expectedSize: Long,
        onProgress: (Int) -> Unit,
    ) {
        var offset = if (dest.exists()) dest.length() else 0L
        if (expectedSize > 0 && offset > expectedSize) {
            dest.delete()
            offset = 0L
        }
        if (offset > 0) MiliLog.info("UPDATE 续传 from ${offset / 1048576}MB")
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            // 大包在弱网下容易卡住，读超时不能太短，但也不能无限等
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MaidongKTV/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "*/*")
            if (offset > 0) setRequestProperty("Range", "bytes=$offset-")
        }
        try {
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_OK) {
                offset = 0L   // 服务器忽略 Range：从头写
            } else if (code != 206) {
                error("HTTP $code")
            }
            val bodyLength = connection.contentLengthCompat()
            val total = if (code == 206 && bodyLength > 0) offset + bodyLength else bodyLength
            var written = offset
            var lastPercent = -1
            var windowStart = System.currentTimeMillis()
            var windowBytes = 0L
            var firstWindow = true
            connection.inputStream.buffered(256 * 1024).use { input ->
                FileOutputStream(dest, offset > 0).use { raw ->
                    BufferedOutputStream(raw, 256 * 1024).use { output ->
                        val buffer = ByteArray(256 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            written += count
                            windowBytes += count

                            val now = System.currentTimeMillis()
                            if (now - windowStart >= SPEED_WINDOW_MS) {
                                val elapsed = (now - windowStart).coerceAtLeast(1L)
                                val bps = windowBytes * 1000 / elapsed
                                // 第一个窗口算预热（建连 + 起步慢），不计入判定
                                if (!firstWindow && bps < MIN_SPEED_BPS) {
                                    throw SlowLinkException(
                                        "下载速度过低 ${bps / 1024}KB/s（<16KB/s）",
                                    )
                                }
                                firstWindow = false
                                windowStart = now
                                windowBytes = 0L
                            }

                            if (total > 0) {
                                val pct = (written * 100 / total).toInt().coerceIn(0, 100)
                                if (pct != lastPercent) {
                                    lastPercent = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                        raw.fd.sync()
                    }
                }
            }
            if (expectedSize > 0 && dest.length() != expectedSize) {
                error("下载长度不符：${dest.length()} != $expectedSize")
            }
        } finally {
            connection.disconnect()
        }
    }

    // ---------------------------------------------------------------- 校验

    private fun verify(context: android.content.Context, file: File, release: Release) {
        require(file.length() > 1_000_000L) { "下载的安装包不完整（${file.length()} 字节）" }
        if (release.size > 0) {
            require(file.length() == release.size) {
                "安装包大小不符：${file.length()} != ${release.size}"
            }
        }
        if (release.sha256.isNotBlank()) {
            val actual = sha256(file)
            require(actual.equals(release.sha256, ignoreCase = true)) { "安装包校验失败，请重试" }
        }
        file.inputStream().use { input ->
            require(input.read() == 'P'.code && input.read() == 'K'.code) { "下载内容不是 APK" }
        }
        val info = context.packageManager.getPackageArchiveInfo(file.absolutePath, 0)
        require(info != null) { "安装包解析失败" }
        require(info.packageName == context.packageName) { "安装包应用标识不匹配" }
        if (release.versionCode > 0) {
            require(info.versionCode == release.versionCode) {
                "安装包版本不符：${info.versionCode} != ${release.versionCode}"
            }
        }
        // 换过签名密钥：旧版机器装新包会直接「应用未安装」，这里提前说清楚原因
        if (signatureDiffers(context, file)) {
            error("安装包签名与当前版本不一致（本版更换了签名密钥）。请先在系统里卸载旧版，再安装新版本。")
        }
    }

    /**
     * 签名是否与已安装版本不同。
     *
     * 读不到签名（新系统上 `GET_SIGNATURES` 可能为空）时返回 false —— **宁可让系统安装器去判断，
     * 也不要因为读不到就拦住一次正常更新**。
     */
    @Suppress("DEPRECATION")
    private fun signatureDiffers(context: android.content.Context, apk: File): Boolean = runCatching {
        val manager = context.packageManager
        val archive = manager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
        val incoming = archive?.signatures?.firstOrNull()?.toByteArray() ?: return@runCatching false
        val installed = manager.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
            .signatures?.firstOrNull()?.toByteArray() ?: return@runCatching false
        !incoming.contentEquals(installed)
    }.getOrDefault(false)

    internal fun compareVersions(left: String, right: String): Int {
        fun parts(value: String) = value.removePrefix("v").split(Regex("[^0-9]+"))
            .filter(String::isNotEmpty).map { it.toIntOrNull() ?: 0 }
        val a = parts(left)
        val b = parts(right)
        for (index in 0 until maxOf(a.size, b.size)) {
            val compared = (a.getOrNull(index) ?: 0).compareTo(b.getOrNull(index) ?: 0)
            if (compared != 0) return compared
        }
        return 0
    }

    // ---------------------------------------------------------------- 工具

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered(256 * 1024).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
    }

    /** 同一个存储卷才做缓存回收（`/storage/emulated/0` 与 `/data` 是两卷）。 */
    private fun sameVolume(a: File, b: File): Boolean = runCatching {
        fun root(file: File) = file.canonicalPath.substringBefore("/Android/").substringBefore("/data/")
        root(a) == root(b)
    }.getOrDefault(false)

    private fun hostOf(url: String): String = url.substringAfter("//").substringBefore("/")

    private fun mb(bytes: Long): String =
        String.format(Locale.ROOT, "%.0fMB", bytes / 1024.0 / 1024.0)

    private fun getText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
            instanceFollowRedirects = true
            setRequestProperty("Accept", "application/json, */*")
            // GitHub API 对**缺少 User-Agent** 的请求直接 403，这一行不能删。
            setRequestProperty("User-Agent", "MaidongKTV/${BuildConfig.VERSION_NAME}")
        }
        return try {
            require(connection.responseCode == HttpURLConnection.HTTP_OK) {
                "检查更新失败：HTTP ${connection.responseCode}"
            }
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }
}
