package com.local.ktv

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Small, dependency-free HTTP server for the mobile song-request web app.
 * 仅面向局域网: 手机连接同一 Wi-Fi/有线局域网后直接扫码使用。
 */
class LocalRemoteServer(private val context: Context) {
    data class ApiResponse(
        val status: Int = 200,
        val body: String = "",
        val contentType: String = "application/json; charset=utf-8",
        val bytes: ByteArray? = null
    )

    interface Callback {
        fun statusJson(): String
        fun catalogJson(): String
        fun queueJson(): String
        fun rankJson(): String
        fun filterJson(type: String?, value: String?): String
        fun favoritesJson(): String
        fun search(query: String?): String
        fun order(query: String?): String
        fun command(action: String?, params: Map<String, String>): String
        fun handle(method: String, path: String, query: Map<String, String>, body: String): ApiResponse =
            ApiResponse(404, "{\"ok\":false,\"code\":\"NOT_FOUND\",\"error\":\"接口不存在\"}")
    }

    private var pool: ExecutorService = createWorkerPool()
    private var acceptThread: Thread? = null
    private val assetCache = ConcurrentHashMap<String, ApiResponse>()
    @Volatile private var running = false
    @Volatile private var boundAddress: String? = null
    @Volatile private var boundPort = -1
    @Volatile private var lastError: String? = null
    @Volatile private var lastActivityAtMs = 0L
    private var server: ServerSocket? = null
    private var callback: Callback? = null

    private fun createWorkerPool(): ExecutorService = ThreadPoolExecutor(
        2,
        6,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(32),
    ).apply { allowCoreThreadTimeOut(true) }

    @Synchronized
    fun start(address: String?, callback: Callback): Boolean {
        if (running && address == boundAddress) return true
        stop()
        this.callback = callback
        if (!isPrivateIpv4(address)) {
            lastError = "请先连接 Wi-Fi 或有线局域网"
            return false
        }
        if (pool.isShutdown) pool = createWorkerPool()
        var candidate: ServerSocket? = null
        for (port in 8765..8775) {
            try {
                candidate = ServerSocket(port, 32)
                boundPort = port
                break
            } catch (_: Exception) {
            }
        }
        if (candidate == null) {
            lastError = "端口 8765–8775 均被占用"
            return false
        }
        server = candidate
        boundAddress = address
        lastError = null
        running = true
        acceptThread = Thread({
            try {
                while (running) {
                    val socket = server?.accept() ?: break
                    try {
                        pool.execute { handle(socket) }
                    } catch (_: Exception) {
                        runCatching { socket.close() }
                    }
                }
            } catch (e: Exception) {
                if (running) lastError = e.message ?: "本地服务异常"
            } finally {
                running = false
            }
        }, "local-remote-accept").also { it.isDaemon = true; it.start() }
        return true
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        boundPort = -1
        boundAddress = null
        acceptThread?.interrupt()
        acceptThread = null
        pool.shutdownNow()
    }

    fun isRunning(): Boolean = running
    fun port(): Int = boundPort
    fun address(): String? = boundAddress
    fun error(): String? = lastError

    /** 是否在 [withinMs] 内有手机端请求(扫码点歌页面可见时每秒轮询 state)。 */
    fun hasRecentActivity(withinMs: Long): Boolean {
        val last = lastActivityAtMs
        return last > 0 && System.currentTimeMillis() - last <= withinMs
    }

    fun url(): String? = if (running && boundAddress != null && boundPort > 0) {
        "http://$boundAddress:$boundPort/mobile"
    } else null

    private fun handle(socket: Socket) {
        runCatching {
            socket.soTimeout = 5000
            socket.use { client ->
                val input = BufferedInputStream(client.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2) {
                    write(client, ApiResponse(400, error("BAD_REQUEST", "请求格式错误")))
                    return
                }
                val method = parts[0].uppercase(Locale.US)
                val target = parts[1]
                val headers = linkedMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val colon = line.indexOf(':')
                    if (colon > 0) headers[line.substring(0, colon).lowercase(Locale.US)] = line.substring(colon + 1).trim()
                }
                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))
                val pageRequest = path == "/" || path == "/mobile" || path == "/mobile/"
                if (!validHost(headers["host"]) || !validOrigin(headers["origin"])) {
                    write(client, ApiResponse(403, error("BAD_ORIGIN", "请求来源无效")))
                    return
                }
                val length = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 65536) ?: 0
                val bodyBytes = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val count = input.read(bodyBytes, offset, length - offset)
                    if (count < 0) break
                    offset += count
                }
                val body = String(bodyBytes, 0, offset, Charsets.UTF_8)
                // 手机端已成功建立会话并访问页面/接口 → 记录活跃(用于控制二维码显隐)。
                lastActivityAtMs = System.currentTimeMillis()
                val response = when {
                    pageRequest -> asset("mobile/index.html", "text/html; charset=utf-8")
                    path == "/mobile/app.css" -> asset("mobile/app.css", "text/css; charset=utf-8")
                    path == "/mobile/logo.css" -> asset("mobile/logo.css", "text/css; charset=utf-8")
                    path == "/mobile/app.js" -> asset("mobile/app.js", "application/javascript; charset=utf-8")
                    path == "/res/drawable-nodpi/ktv_logo.png" -> logoAsset()
                    path.startsWith("/api/v1/") -> callback?.handle(method, path, query, body)
                        ?: ApiResponse(503, error("NOT_READY", "服务尚未准备完成"))
                    else -> ApiResponse(404, error("NOT_FOUND", "接口不存在"))
                }
                write(client, response)
            }
        }
    }

    private fun asset(name: String, type: String): ApiResponse {
        assetCache[name]?.let { return it }
        return try {
            val bytes = context.assets.open(name).use { it.readBytes() }
            val cached = ApiResponse(200, contentType = type, bytes = bytes)
            assetCache[name] = cached
            cached
        } catch (_: Exception) {
            ApiResponse(404, error("ASSET_NOT_FOUND", "页面资源缺失"))
        }
    }

    private fun logoAsset(): ApiResponse {
        assetCache["__logo__"]?.let { return it }
        return try {
            val bytes = context.resources.openRawResource(R.drawable.ktv_logo).use { it.readBytes() }
            val cached = ApiResponse(200, contentType = "image/png", bytes = bytes)
            assetCache["__logo__"] = cached
            cached
        } catch (_: Exception) {
            ApiResponse(404, error("ASSET_NOT_FOUND", "Logo 资源缺失"))
        }
    }

    private fun validHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val expected = boundAddress ?: return false
        val name = host.substringBefore(':')
        return name == expected || isPrivateIpv4(name)
    }

    private fun validOrigin(origin: String?): Boolean {
        if (origin.isNullOrBlank() || origin == "null") return true
        return runCatching {
            val uri = URI(origin)
            if (uri.scheme != "http") return@runCatching false
            val host = uri.host ?: return@runCatching false
            uri.port == boundPort && isPrivateIpv4(host)
        }.getOrDefault(false)
    }

    private fun readLine(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        while (out.size() < 8192) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun parseQuery(query: String): Map<String, String> = buildMap {
        if (query.isBlank()) return@buildMap
        query.split('&').forEach { part ->
            val rawKey = part.substringBefore('=')
            val rawValue = part.substringAfter('=', "")
            val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
            val value = runCatching { URLDecoder.decode(rawValue, "UTF-8") }.getOrDefault(rawValue)
            put(key, value)
        }
    }

    private fun write(socket: Socket, response: ApiResponse) {
        val bytes = response.bytes ?: response.body.toByteArray(Charsets.UTF_8)
        val reason = when (response.status) {
            200 -> "OK"; 201 -> "Created"; 204 -> "No Content"; 400 -> "Bad Request"
            403 -> "Forbidden"; 404 -> "Not Found"; 409 -> "Conflict"; else -> "Error"
        }
        val output = socket.getOutputStream()
        output.write(("HTTP/1.1 ${response.status} $reason\r\n" +
            "Content-Type: ${response.contentType}\r\n" +
            "Cache-Control: no-store\r\n" +
            "X-Content-Type-Options: nosniff\r\n" +
            "Content-Security-Policy: default-src 'self'; style-src 'self'; script-src 'self'; connect-src 'self'\r\n" +
            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
        output.write(bytes)
        output.flush()
    }

    companion object {
        fun isPrivateIpv4(value: String?): Boolean {
            val text = value?.trim().orEmpty()
            if (text.isEmpty()) return false
            // 仅解析纯 IPv4 字面量，避免误触发阻塞式 DNS 查询。
            val parts = text.split('.')
            if (parts.size != 4) return false
            val b0 = parts[0].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b1 = parts[1].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b2 = parts[2].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            val b3 = parts[3].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
            return b0 == 127 ||
                b0 == 10 ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 100 && (b1 and 0xc0) == 64)
        }

        private fun error(code: String, message: String): String =
            "{\"ok\":false,\"code\":\"$code\",\"error\":\"$message\"}"
    }
}
