package com.local.ktv

import android.util.Log
import java.io.File
import java.util.Locale

/**
 * 曲库下载引导（仅官方 Muse 同步源）。
 *
 * 说明：已移除分片/镜像数据库下载路径（database_publish 不再发布到代码仓库，
 * 代码仓库此后只存代码）。曲库统一从官方 Muse 服务（mconn.cherryonline.cn mls-api）
 * 同步，由 [MuseDbSync] 负责登录、同步、校验与安装；本类负责同步时效、版本文件
 * 与可读错误包装。
 *
 * 同步时效：默认 **30 天**（[SYNC_TTL_DAYS]）。未到期时启动不联网同步，直接用
 * 本地曲库；到期后才向服务器查询版本并在有更新时下载。
 */
object DatabaseBootstrapper {
    private const val TAG = "DatabaseBootstrapper"

    /** 曲库同步时效(天)：达到时效后才触发服务器同步。 */
    const val SYNC_TTL_DAYS = 30
    private const val SYNC_TTL_MS = SYNC_TTL_DAYS * 24L * 60 * 60 * 1000
    private const val DAY_MS = 24L * 60 * 60 * 1000

    private val versionFile: File get() = File(MuseDatabase.defaultDbFile().parentFile, "db_version.txt")
    private val syncStampFile: File get() = File(MuseDatabase.defaultDbFile().parentFile, "db_sync_at.txt")

    /** 上次成功同步(或成功校验为最新)的时间戳(毫秒)；无记录返回 0。 */
    fun lastSyncAt(): Long = runCatching {
        syncStampFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull()
    }.getOrNull() ?: 0L

    /** 记录一次成功同步/校验，作为 30 天时效的起点。 */
    fun markSynced(at: Long = System.currentTimeMillis()) {
        runCatching { syncStampFile.writeText(at.toString()) }
    }

    /** 同步是否已到期；无记录(从未同步)视为到期。 */
    fun isSyncDue(now: Long = System.currentTimeMillis()): Boolean {
        val last = lastSyncAt()
        return last <= 0L || now - last >= SYNC_TTL_MS
    }

    /** 距离下次同步的剩余毫秒；已到期或无记录返回 0。 */
    fun syncRemainingMs(now: Long = System.currentTimeMillis()): Long {
        val last = lastSyncAt()
        if (last <= 0L) return 0L
        return (last + SYNC_TTL_MS - now).coerceAtLeast(0L)
    }

    /** 同步状态文案(用于设置界面展示)。 */
    fun syncStatusText(now: Long = System.currentTimeMillis()): String {
        val last = lastSyncAt()
        if (last <= 0L) return "未同步"
        val remaining = syncRemainingMs(now)
        if (remaining <= 0L) return "已到期"
        val days = (remaining + DAY_MS - 1) / DAY_MS
        return "$days 天后同步"
    }

    /**
     * 远端曲库版本。
     *
     * 优先问**精简库镜像**（GitHub Release `library`，142MB vs 官方 420MB），
     * 取不到再问官方 mls-api —— 镜像只是分发加速，版本号与官方 `date` 完全一致。
     */
    fun fetchRemoteVersion(): String? =
        runCatching { SlimLibrary.fetchDescriptor()?.version }.getOrNull()
            ?: MuseDbSync.fetchVersion()

    fun getLocalDbVersion(): String? = runCatching {
        versionFile.takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    /**
     * 启动时修复/清理曲库目录的残留文件（**必须在打开曲库之前调用**）。
     *
     * 安装曲库是「旧库改名 .backup → 新库改名正式库 → 删 .backup」三步，
     * 断电/被杀可能停在中间：
     * - 正式库缺失、`.backup` 存在 → 把 `.backup` 改回来（否则 App 会白下 430MB 重装）；
     * - 正式库存在 → `.backup` / `.download` / `.gz.download` 都是可丢弃的残留，直接删。
     *
     * @return 处理结果（单行，便于远程日志检索）
     */
    @Synchronized
    fun recoverStaleFiles(): String {
        val db = MuseDatabase.defaultDbFile()
        val dir = db.parentFile ?: return "no-dir"
        val tmp = File(dir, "${db.name}.download")
        val backup = File(dir, "${db.name}.backup")
        val gz = File(dir, "${db.name}.gz.download")
        // 精简库镜像路径的断点文件（muse.db-slim.gz.download），失败/中断后同样要清掉
        val slimGz = File(dir, "${db.name}-slim.gz.download")
        var note = "clean"
        if (!db.exists() && backup.exists()) {
            note = if (backup.renameTo(db)) "restored-backup" else "restore-failed"
            MiliLog.warn("DB-RECOVER 正式库缺失，尝试用 .backup 恢复：$note")
        }
        if (db.exists()) {
            var freed = 0L
            listOf(backup, tmp, gz, slimGz).forEach { file ->
                if (!file.exists()) return@forEach
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) freed += size
            }
            if (freed > 0) {
                note = "$note, freed=${formatSize(freed)}"
                MiliLog.notice("DB-RECOVER 清理曲库残留 ${formatSize(freed)}")
            }
        }
        return note
    }

    /**
     * 下载曲库：**优先精简库镜像，失败回落官方同步**。
     *
     * 镜像体积 142MB（解压 374MB），官方 420MB（解压 988MB）—— 对低存储/慢网络设备差别很大。
     * 两者写同一个 `db_version.txt`（官方 date），所以 30 天时效与强制更新逻辑不受影响。
     */
    fun download(onProgress: (Int, String?) -> Unit): Result<File> {
        return runCatching {
            val slim = runCatching { SlimLibrary.fetchDescriptor() }.getOrNull()
            val file = if (slim != null) {
                runCatching { SlimLibrary.install(slim, onProgress) }.getOrElse { error ->
                    MiliLog.warn(
                        "SLIM-LIB 安装失败，回落官方同步：" +
                            "${error.javaClass.simpleName}: ${error.message}",
                    )
                    // 让界面说清「为什么曲库变大了」：现场看到 990MB 会以为没瘦身成功
                    onProgress(2, "精简曲库不可用（${error.message}），改用官方曲库约 990MB")
                    MuseDbSync.download(onProgress)
                }
            } else {
                MuseDbSync.download(onProgress)
            }
            // MuseDbSync / SlimLibrary 内部都会写版本文件；这里记录同步时间作为 30 天时效起点。
            markSynced()
            MiliLog.info("DB-SYNC download OK: ${file.absolutePath} size=${formatSize(file.length())}")
            file
        }.mapError(::readableError)
    }

    private inline fun <T> Result<T>.mapError(transform: (Throwable) -> Throwable): Result<T> =
        fold(onSuccess = { Result.success(it) }, onFailure = { Result.failure(transform(it)) })

    private fun formatSize(bytes: Long): String =
        String.format(Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0)

    private fun isNoSpaceError(error: Throwable?): Boolean = generateSequence(error) { it.cause }
        .mapNotNull { it.message?.lowercase(Locale.ROOT) }
        .any { "enospc" in it || "no space left" in it || "空间不足" in it || "空间紧张" in it }

    private fun readableError(error: Throwable): Throwable {
        val target = MuseDatabase.defaultDbFile()
        val free = target.parentFile?.usableSpace ?: 0L
        // 完整异常链：老设备上「表面原因」常常误导（例如 ENOSPC 其实不是块空间不足）。
        val chain = generateSequence(error) { it.cause }
            .take(5)
            .joinToString(" <- ") { "${it.javaClass.simpleName}: ${it.message}" }
        val diagnose = runCatching { AppPaths.diagnose() }.getOrDefault("(diagnose failed)")
        MiliLog.warn("DB-SYNC download failed | $chain | $diagnose | ${SongCacheGuard.stats()}")
        Log.w(TAG, "Database download failed: $chain | $diagnose")

        if (isNoSpaceError(error)) {
            // ⚠️ 不能只看异常消息就断言"空间不足"：inode 耗尽 / 配额 / ROM 限制同样报 ENOSPC，
            // 而 usableSpace 可能还显示好几 GB（本机实测：报空间不足时可用 6.04GB）。
            // 用真实写入探针区分"真的写不进去" vs "其实能写"。
            val probe = runCatching { AppPaths.probeWrite(target.parentFile!!) }.getOrDefault("?")
            return IllegalStateException(
                "曲库写入被系统拒绝（探针 $probe，可用 ${formatSize(free)}，" +
                    "${SongCacheGuard.stats()}）\n原始错误：$chain",
                error,
            )
        }
        return IllegalStateException(
            "曲库下载失败：$chain（可用 ${formatSize(free)}，${SongCacheGuard.stats()}）",
            error,
        )
    }
}
