package com.local.ktv

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/** Rejects complete-looking CDN previews that pass the old size-only check. */
object SongFileValidator {
    const val MIN_VALID_FILE_SIZE = 6L * 1024L * 1024L
    const val MIN_SONG_DURATION_MS = 60_000L
    private const val TS_PACKET_SIZE = 188
    private const val PROBE_PACKET_COUNT = 24_000 // about 4.3 MiB at each end
    // Exact multiple of 188 bytes (~64 KiB) to replace 48,000 tiny syscalls with ~138 bulk reads.
    private const val READ_CHUNK_PACKETS = 348
    private const val READ_CHUNK_BYTES = TS_PACKET_SIZE * READ_CHUNK_PACKETS
    private const val PTS_WRAP = 1L shl 33
    private const val MAX_CACHE_ENTRIES = 2_048

    data class Result(
        val valid: Boolean,
        val durationMs: Long? = null,
        val reason: String = "",
    )

    private data class Cached(val length: Long, val modified: Long, val result: Result)
    private val cache = ConcurrentHashMap<String, Cached>()

    private fun cacheKey(file: File, requireTransportStream: Boolean): String =
        "${file.absolutePath}|${if (requireTransportStream) '1' else '0'}"

    fun inspect(file: File, requireTransportStream: Boolean = true): Result {
        if (!file.isFile) return Result(false, reason = "file missing")
        val len = file.length()
        val mod = file.lastModified()
        val key = cacheKey(file, requireTransportStream)
        cache[key]?.takeIf { it.length == len && it.modified == mod }?.let {
            return it.result
        }
        val result = runCatching { inspectUncached(file, requireTransportStream) }
            .getOrElse { Result(false, reason = "read error: ${it.message ?: it.javaClass.simpleName}") }
        putCache(key, Cached(len, mod, result))
        return result
    }

    /** 迁移/记录已验证结果（如 .download 重命名为正式文件后复用校验结果，避免重复读 8.6MB）。 */
    fun recordVerified(file: File, requireTransportStream: Boolean, result: Result) {
        if (!file.isFile) return
        putCache(cacheKey(file, requireTransportStream), Cached(file.length(), file.lastModified(), result))
    }

    /** 更新文件 lastModified 后同步刷新缓存时间戳，避免播放打标把有效缓存打失效。 */
    fun updateModified(file: File) {
        if (!file.isFile) return
        val len = file.length()
        val mod = file.lastModified()
        for (req in booleanArrayOf(true, false)) {
            val key = cacheKey(file, req)
            cache[key]?.takeIf { it.length == len }?.let { entry ->
                cache[key] = entry.copy(modified = mod)
            }
        }
    }

    fun forget(file: File) {
        cache.remove(cacheKey(file, true))
        cache.remove(cacheKey(file, false))
    }

    private fun putCache(key: String, entry: Cached) {
        if (cache.size >= MAX_CACHE_ENTRIES) {
            cache.clear()
        }
        cache[key] = entry
    }

    fun requiresTransportStream(file: File): Boolean =
        file.extension.equals("ts", true) || file.extension.equals("ls", true)

    private fun inspectUncached(file: File, requireTransportStream: Boolean): Result {
        if (file.length() < MIN_VALID_FILE_SIZE) {
            return Result(false, reason = "file too small: ${file.length()}")
        }
        RandomAccessFile(file, "r").use { input ->
            val syncOffset = findSyncOffset(input)
            if (syncOffset < 0) {
                return if (requireTransportStream) Result(false, reason = "not an MPEG-TS file") else Result(true)
            }
            val packetCount = ((input.length() - syncOffset) / TS_PACKET_SIZE).coerceAtLeast(0)
            if (packetCount < 10) return Result(false, reason = "incomplete MPEG-TS file")
            val headPackets = minOf(packetCount, PROBE_PACKET_COUNT.toLong()).toInt()
            val startPts = readBoundaryPts(input, syncOffset, headPackets, findMax = false)
            val tailPackets = minOf(packetCount, PROBE_PACKET_COUNT.toLong()).toInt()
            val tailOffset = syncOffset + (packetCount - tailPackets) * TS_PACKET_SIZE
            val endPts = readBoundaryPts(input, tailOffset, tailPackets, findMax = true)
            if (startPts < 0L || endPts < 0L) {
                // Some valid transport streams omit PTS in the sampled range; keep the old size check in that case.
                return Result(true, reason = "duration unavailable")
            }
            val ticks = if (endPts >= startPts) endPts - startPts else endPts + PTS_WRAP - startPts
            val durationMs = ticks * 1_000L / 90_000L
            return if (durationMs < MIN_SONG_DURATION_MS) {
                Result(false, durationMs, "preview too short: ${durationMs}ms")
            } else {
                Result(true, durationMs)
            }
        }
    }

    private fun findSyncOffset(input: RandomAccessFile): Long {
        val probeSize = minOf(input.length(), TS_PACKET_SIZE.toLong() * 8).toInt()
        if (probeSize < TS_PACKET_SIZE * 3) return -1
        val probe = ByteArray(probeSize)
        input.seek(0)
        input.readFully(probe)
        for (offset in 0 until minOf(TS_PACKET_SIZE, probe.size)) {
            var matches = 0
            var index = offset
            while (index < probe.size && matches < 5) {
                if (probe[index].toInt() and 0xff != 0x47) break
                matches++
                index += TS_PACKET_SIZE
            }
            if (matches >= 3) return offset.toLong()
        }
        return -1
    }

    /**
     * 按 64KB 块顺序扫描 TS 包并直接追踪最小/最大 PTS（零装箱分配，显著降低老设备系统调用开销）。
     * 未找到任何 PTS 时返回 -1L。
     */
    private fun readBoundaryPts(input: RandomAccessFile, offset: Long, count: Int, findMax: Boolean): Long {
        var best = -1L
        val buffer = ByteArray(READ_CHUNK_BYTES)
        input.seek(offset)
        var remainingPackets = count
        while (remainingPackets > 0) {
            val packetsToRead = minOf(remainingPackets, READ_CHUNK_PACKETS)
            val bytesWanted = packetsToRead * TS_PACKET_SIZE
            val bytesRead = readFullyUpTo(input, buffer, bytesWanted)
            if (bytesRead < TS_PACKET_SIZE) break
            val fullPackets = bytesRead / TS_PACKET_SIZE
            var base = 0
            for (i in 0 until fullPackets) {
                if ((buffer[base].toInt() and 0xff) == 0x47 && (buffer[base + 1].toInt() and 0x40) != 0) {
                    val adaptationControl = buffer[base + 3].toInt().ushr(4) and 0x03
                    if (adaptationControl == 1 || adaptationControl == 3) {
                        var payload = 4
                        if (adaptationControl == 3) payload += 1 + (buffer[base + 4].toInt() and 0xff)
                        if (payload + 14 <= TS_PACKET_SIZE) {
                            val p0 = base + payload
                            if (buffer[p0].toInt() == 0 &&
                                buffer[p0 + 1].toInt() == 0 &&
                                (buffer[p0 + 2].toInt() and 0xff) == 1 &&
                                (buffer[p0 + 7].toInt() and 0x80) != 0
                            ) {
                                val p = p0 + 9
                                val pts = (((buffer[p].toLong() ushr 1) and 0x07) shl 30) or
                                    ((buffer[p + 1].toLong() and 0xff) shl 22) or
                                    (((buffer[p + 2].toLong() ushr 1) and 0x7f) shl 15) or
                                    ((buffer[p + 3].toLong() and 0xff) shl 7) or
                                    ((buffer[p + 4].toLong() ushr 1) and 0x7f)
                                if (best < 0L || (if (findMax) pts > best else pts < best)) {
                                    best = pts
                                }
                            }
                        }
                    }
                }
                base += TS_PACKET_SIZE
            }
            if (bytesRead < bytesWanted) break
            remainingPackets -= fullPackets
        }
        return best
    }

    private fun readFullyUpTo(input: RandomAccessFile, buffer: ByteArray, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = input.read(buffer, total, length - total)
            if (n < 0) break
            total += n
        }
        return total
    }
}
