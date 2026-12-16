package com.local.ktv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Singer-image loader following the original app's Glide behavior: recycled-view protection,
 * memory and disk cache, request coalescing and sampled decoding instead of full-size bitmaps.
 */
object SingerAvatarLoader {
    private const val MAX_DOWNLOAD_BYTES = 8L * 1024L * 1024L
    private const val MAX_DISK_CACHE_BYTES = 24L * 1024L * 1024L
    private const val DISK_TRIM_INTERVAL = 64
    private val executor = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    // 按可用堆内存的 1/12 动态分配（4MB~16MB），避免低内存老设备（64MB/96MB 堆）OOM 或频繁 GC。
    private val memoryCacheKb = ((Runtime.getRuntime().maxMemory() / 1024L) / 12L)
        .coerceIn(4L * 1024L, 16L * 1024L).toInt()
    private val memory = object : LruCache<String, Bitmap>(memoryCacheKb) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }
    private val waitLock = Any()
    private val waiting = HashMap<String, MutableList<WeakReference<ImageView>>>()
    private val diskWrites = AtomicInteger(0)
    @Volatile private var avatarCacheDir: File? = null

    fun load(view: ImageView, imageUrl: String?, placeholder: Int) {
        val key = imageUrl.orEmpty()
        view.tag = key
        if (key.isEmpty()) {
            view.setImageResource(placeholder)
            return
        }
        // 命中内存缓存直接贴图，避免先刷占位图造成闪烁与多余重绘。
        memory.get(key)?.let { bitmap ->
            view.setImageBitmap(bitmap)
            return
        }
        view.setImageResource(placeholder)

        val shouldFetch: Boolean
        synchronized(waitLock) {
            val existing = waiting[key]
            if (existing != null) {
                existing.add(WeakReference(view))
                shouldFetch = false
            } else {
                waiting[key] = arrayListOf(WeakReference(view))
                shouldFetch = true
            }
        }
        if (!shouldFetch) return
        val appContext = view.context.applicationContext
        executor.execute {
            val cacheDir = avatarCacheDir ?: File(appContext.cacheDir, "singer_avatars").also {
                it.mkdirs()
                avatarCacheDir = it
            }
            val bitmap = runCatching { decode(key, cacheDir) }.getOrNull()
            if (bitmap != null) memory.put(key, bitmap)
            val targets = synchronized(waitLock) { waiting.remove(key) }.orEmpty()
            if (bitmap != null && targets.isNotEmpty()) {
                main.post {
                    targets.forEach { reference ->
                        reference.get()?.takeIf { it.tag == key }?.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    private fun decode(value: String, cacheDir: File): Bitmap? {
        if (value.startsWith("/")) return decodeSampled(File(value))
        val cacheFile = File(cacheDir, sha256(value) + ".img")
        if (cacheFile.isFile && cacheFile.length() > 0) {
            decodeSampled(cacheFile)?.let { return it }
            cacheFile.delete()
        }
        val temporary = File(cacheDir, "${cacheFile.name}.${Thread.currentThread().id}.${System.nanoTime()}.tmp")
        val connection = URL(value).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 8_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "MaidongKTV/${BuildConfig.VERSION_NAME}")
            require(connection.responseCode in 200..299)
            val declared = connection.contentLengthCompat()
            require(declared <= 0 || declared <= MAX_DOWNLOAD_BYTES)
            var total = 0L
            connection.inputStream.buffered().use { input ->
                FileOutputStream(temporary).buffered().use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_DOWNLOAD_BYTES)
                        output.write(buffer, 0, count)
                    }
                }
            }
            if (!temporary.renameTo(cacheFile)) {
                temporary.copyTo(cacheFile, overwrite = true)
                temporary.delete()
            }
            if (diskWrites.incrementAndGet() % DISK_TRIM_INTERVAL == 0) {
                runCatching { trimDiskCache(cacheDir) }
            }
            return decodeSampled(cacheFile)
        } finally {
            connection.disconnect()
            temporary.delete()
        }
    }

    private fun trimDiskCache(cacheDir: File) {
        val files = cacheDir.listFiles { file -> file.isFile && file.name.endsWith(".img") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= MAX_DISK_CACHE_BYTES) return
        val target = (MAX_DISK_CACHE_BYTES * 3) / 4
        files.sortBy { it.lastModified() }
        for (file in files) {
            if (total <= target) break
            val len = file.length()
            if (file.delete()) total -= len
        }
    }

    private fun decodeSampled(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) sample *= 2
        return BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        })
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
