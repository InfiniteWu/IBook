package io.github.johnwoo.starread.data.transfer

import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import io.github.johnwoo.starread.data.ResourceLimits
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 局域网传书:零依赖的极简 HTTP 服务(仅监听局域网,零外联、零采集)。
 *
 * - GET  /?t=<token>  → 上传页(token 为 [start] 时随机生成,缺失或错误一律 403)
 * - PUT  /upload/{文件名}?t=<token>(或 X-Upload-Token 头)→ 原始字节流上传(仅 .txt/.epub,上限 100MB)
 * - 其余路径一律 404。
 *
 * 防护:随机 token 鉴权(常量时间比较)、请求行/请求头数量上限、上传大小上限、
 * 真正有界 worker 线程池(fixed 池 + 有界队列 + 拒绝即关 Socket)、去重落盘原子占位。
 *
 * 仅在 [start] 后运行;[stop]、页面销毁或进程被杀即停。
 * 不申请任何额外权限(仅复用 Manifest 已声明的 INTERNET)。
 */
class LanTransferServer(
    private val targetDir: File,
    /** 上传完成回调(参数为已落盘到 targetDir 的去重后文件)。 */
    private val onFileReceived: (File) -> Unit,
) {
    private var serverSocket: ServerSocket? = null
    private var pool: ThreadPoolExecutor? = null

    /** 已 accept、尚未关闭的连接(含排队与处理中),stop() 时逐一关闭防 FD 泄漏。 */
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()

    @Volatile
    private var running = false

    /** 本次启动的随访问令牌;每次 [start] 重新生成。 */
    @Volatile
    private var authToken: String = ""

    /** 绑定并启动;返回 http://<局域网IPv4>:<端口>/?t=<token>。失败抛异常。 */
    @Synchronized
    fun start(port: Int = 0): String {
        // 先确认有可用的局域网 IPv4 再绑定:否则绑定成功后无法组 URL,
        // 会留下 UI 不知情、也无法停止的「幽灵」监听端口。
        val ip = localIpv4() ?: throw IllegalStateException("未找到局域网 IP,请连接 Wi-Fi 后重试")
        if (running) {
            val ss = checkNotNull(serverSocket)
            return "http://$ip:${ss.localPort}/?$TOKEN_KEY=$authToken"
        }
        authToken = newToken()
        val ss = try {
            ServerSocket(port)
        } catch (e: Exception) {
            throw IllegalStateException("端口绑定失败:${e.message}", e)
        }
        serverSocket = ss
        val exec = newBoundedExecutor()
        pool = exec
        running = true
        Thread(
            {
                while (running) {
                    val client = runCatching { ss.accept() }.getOrNull() ?: break
                    activeClients.add(client)
                    val task = ClientTask(client) { handleClient(client) }
                    try {
                        exec.execute(task)
                    } catch (_: RejectedExecutionException) {
                        // 队列已满:立即拒绝并关闭 Socket,不允许排队中的连接无限堆积
                        activeClients.remove(client)
                        runCatching { client.close() }
                    }
                }
            },
            "lan-transfer-accept",
        ).apply { isDaemon = true }.start()
        return "http://$ip:${ss.localPort}/?$TOKEN_KEY=$authToken"
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        // shutdownNow 返回尚未开始的排队任务;连同活跃连接一并关闭,避免 Socket/FD 泄漏
        pool?.shutdownNow()?.forEach { task ->
            if (task is ClientTask) {
                activeClients.remove(task.client)
                runCatching { task.client.close() }
            }
        }
        activeClients.forEach { client -> runCatching { client.close() } }
        activeClients.clear()
        serverSocket = null
        pool = null
    }

    /** 携带所属 Socket 的任务:队列被拒或服务停止时可立即关闭连接。 */
    private class ClientTask(
        val client: Socket,
        private val body: () -> Unit,
    ) : Runnable {
        override fun run() = body()
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { socket ->
                socket.soTimeout = SOCKET_TIMEOUT_MS
                val input = socket.getInputStream()
                val requestLine = try {
                    readLine(input) ?: return
                } catch (_: LineTooLong) {
                    respond(socket, 431, "text/plain", "request line too long")
                    return
                }
                val parts = requestLine.split(' ')
                if (parts.size < 2) return
                val method = parts[0].uppercase()
                val requestTarget = parts[1]
                val qIdx = requestTarget.indexOf('?')
                val path = if (qIdx >= 0) requestTarget.substring(0, qIdx) else requestTarget
                val query = if (qIdx >= 0) requestTarget.substring(qIdx + 1) else ""

                val headers = try {
                    readHeaders(input)
                } catch (_: LineTooLong) {
                    respond(socket, 431, "text/plain", "too many headers")
                    return
                }

                when {
                    method == "GET" && (path == "/" || path == "/index.html") ->
                        if (tokensMatch(queryParam(query, TOKEN_KEY), authToken)) {
                            respond(socket, 200, "text/html; charset=utf-8", UPLOAD_PAGE)
                        } else {
                            respond(socket, 403, "text/plain", "forbidden")
                        }
                    method == "PUT" && path.startsWith("/upload/") -> {
                        // 非法 percent 序列(如 "100%.txt")解码会抛异常:兜底为 null → 回 400,不断连
                        val name = runCatching {
                            URLDecoder.decode(path.removePrefix("/upload/"), "UTF-8")
                        }.getOrNull()
                        val token = queryParam(query, TOKEN_KEY) ?: headers.uploadToken
                        val contentLength = headers.contentLength
                        when {
                            !tokensMatch(token, authToken) -> respond(socket, 403, "text/plain", "forbidden")
                            name == null || !SAFE_NAME.matches(name) -> respond(socket, 400, "text/plain", "bad name")
                            contentLength == null -> respond(socket, 411, "text/plain", "length required")
                            contentLength > MAX_UPLOAD_BYTES -> respond(socket, 413, "text/plain", "too large")
                            else -> {
                                // 原子占位:去重文件名在锁内 createNewFile 占住,杜绝检查-写入竞态
                                val file = reserveUniqueFile(targetDir, name)
                                if (file == null) {
                                    respond(socket, 500, "text/plain", "cannot create file")
                                } else {
                                    var received = 0L
                                    var overflow = false
                                    RandomAccessFile(file, "rw").use { raf ->
                                        val buf = ByteArray(64 * 1024)
                                        while (received < contentLength) {
                                            val n = input.read(
                                                buf, 0, minOf(buf.size.toLong(), contentLength - received).toInt(),
                                            )
                                            if (n <= 0) break
                                            raf.write(buf, 0, n)
                                            received += n
                                            if (received > MAX_UPLOAD_BYTES) {
                                                overflow = true
                                                break
                                            }
                                        }
                                    }
                                    if (overflow || received != contentLength) {
                                        file.delete()
                                        respond(socket, 400, "text/plain", "incomplete")
                                    } else {
                                        respond(socket, 200, "text/plain", "ok")
                                        onFileReceived(file)
                                    }
                                }
                            }
                        }
                    }
                    else -> respond(socket, 404, "text/plain", "not found")
                }
            }
        } finally {
            activeClients.remove(client)
        }
    }

    private class RequestHeaders(val contentLength: Long?, val uploadToken: String?)

    private class LineTooLong : Exception()

    /** 消耗请求头至空行;返回 Content-Length 与 X-Upload-Token。超限抛 [LineTooLong]。 */
    private fun readHeaders(input: java.io.InputStream): RequestHeaders {
        var length: Long? = null
        var uploadToken: String? = null
        var count = 0
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            if (++count > MAX_HEADER_COUNT) throw LineTooLong()
            val idx = line.indexOf(':')
            if (idx > 0) {
                val name = line.substring(0, idx).trim()
                val value = line.substring(idx + 1).trim()
                if (name.equals("Content-Length", ignoreCase = true)) length = value.toLongOrNull()
                if (name.equals(TOKEN_HEADER, ignoreCase = true)) uploadToken = value
            }
        }
        return RequestHeaders(length, uploadToken)
    }

    /** 读一行(上限 [MAX_REQUEST_LINE_CHARS] 字符);EOF 且无内容返回 null;超限抛 [LineTooLong]。 */
    private fun readLine(input: java.io.InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
            if (sb.length >= MAX_REQUEST_LINE_CHARS) throw LineTooLong()
            if (b == 10) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
        }
    }

    private fun respond(socket: Socket, code: Int, type: String, body: String) {
        val bytes = body.toByteArray()
        val head = buildString {
            append("HTTP/1.1 ").append(code).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        socket.getOutputStream().run {
            write(head.toByteArray())
            write(bytes)
            flush()
        }
    }

    companion object {
        val MAX_UPLOAD_BYTES = ResourceLimits.MAX_UPLOAD_BYTES
        private const val SOCKET_TIMEOUT_MS = 120_000

        /** worker 线程上限与等待队列上限:超出即在 accept 处拒绝并立即关闭 Socket。 */
        private const val MAX_WORKER_THREADS = 6
        private const val MAX_PENDING_CONNECTIONS = 12

        /** 真正有界的执行器:固定 worker + ArrayBlockingQueue + AbortPolicy。 */
        internal fun newBoundedExecutor(): ThreadPoolExecutor = ThreadPoolExecutor(
            MAX_WORKER_THREADS,
            MAX_WORKER_THREADS,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_PENDING_CONNECTIONS),
            { r -> Thread(r, "lan-transfer").apply { isDaemon = true } },
            ThreadPoolExecutor.AbortPolicy(),
        )

        /** 单行(请求行/请求头)长度上限:防超长行打爆内存。 */
        private const val MAX_REQUEST_LINE_CHARS = 8 * 1024

        /** 请求头数量上限:防 header 洪泛。 */
        private const val MAX_HEADER_COUNT = 64

        /** 去重后缀 (n) 的搜索上限(正常远达不到,防极端情况死循环)。 */
        private const val MAX_DEDUPE_SUFFIX = 10_000

        /** token 的 query 参数名与上传头名。 */
        private const val TOKEN_KEY = "t"
        private const val TOKEN_HEADER = "X-Upload-Token"

        /** 白名单文件名:无路径分隔符/控制字符,.txt 或 .epub 结尾。 */
        private val SAFE_NAME =
            Regex("^[^\\\\/:*?\"<>|\\u0000-\\u001F]{1,120}\\.(txt|epub)$", RegexOption.IGNORE_CASE)

        /** reserveUniqueFile 的占位锁(实例内共享)。 */
        private val reserveLock = Any()

        private fun newToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }

        /** 常量时间比较,避免按字节短路泄露 token 前缀。 */
        internal fun tokensMatch(provided: String?, expected: String): Boolean {
            if (provided == null || expected.isEmpty()) return false
            return MessageDigest.isEqual(
                provided.toByteArray(Charsets.UTF_8),
                expected.toByteArray(Charsets.UTF_8),
            )
        }

        /** 从 query 串取指定键的值(URL 解码);不存在返回 null。 */
        internal fun queryParam(query: String, key: String): String? =
            query.split('&').firstNotNullOfOrNull { pair ->
                val idx = pair.indexOf('=')
                if (idx <= 0) return@firstNotNullOfOrNull null
                runCatching {
                    val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                    if (k != key) null
                    else URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                }.getOrNull()
            }

        /**
         * 在 [dir] 中原子占位一个去重文件:重名追加 (n)、(n+1)…。
         * 占位在锁内用 createNewFile 完成,杜绝「exists 检查→写入」之间被并发请求插队
         * (TOCTOU)导致互相覆盖;名字非法或无法创建时返回 null。
         */
        internal fun reserveUniqueFile(dir: File, rawName: String): File? {
            val clean = rawName.substringAfterLast('/').substringAfterLast('\\').ifBlank { "未命名.txt" }
            if (!SAFE_NAME.matches(clean)) return null
            return synchronized(reserveLock) {
                val base = clean.substringBeforeLast('.')
                val ext = clean.substringAfterLast('.', "")
                var i = 0
                while (i < MAX_DEDUPE_SUFFIX) {
                    val name = when {
                        i == 0 -> clean
                        ext.isEmpty() -> "$base($i)"
                        else -> "$base($i).$ext"
                    }
                    val candidate = File(dir, name)
                    if (candidate.createNewFile()) return@synchronized candidate
                    // createNewFile 失败且文件不存在 → 权限/空间等问题,非重名
                    if (!candidate.exists()) return@synchronized null
                    i++
                }
                null // 重名后缀撞上罕见上限,放弃(调用方回 500)
            }
        }

        /** 本机局域网 IPv4:优先 Wi-Fi/热点接口(wlan、ap 前缀),跳过 tun/rmnet 等隧道网卡。 */
        internal fun localIpv4(): String? = runCatching {
            val candidates = NetworkInterface.getNetworkInterfaces().toList().flatMap { ni ->
                if (!ni.isUp || ni.isLoopback) emptyList()
                else ni.inetAddresses.toList()
                    .filter { it is Inet4Address && !it.isLoopbackAddress }
                    .map { ni.name to it.hostAddress }
            }
            selectLanIpv4(candidates)
        }.getOrNull()

        /** 从 (接口名, 地址) 候选中挑选展示/访问用地址;纯函数,便于单测。 */
        internal fun selectLanIpv4(candidates: List<Pair<String, String?>>): String? {
            fun rank(name: String): Int = when {
                name.startsWith("wlan", ignoreCase = true) || name.startsWith("ap", ignoreCase = true) -> 0
                name.startsWith("tun", ignoreCase = true) || name.startsWith("rmnet", ignoreCase = true) -> 2
                else -> 1
            }
            return candidates
                .filter { it.second != null }
                .filter { rank(it.first) != 2 }
                .sortedBy { rank(it.first) } // 稳定排序:同级保持枚举顺序
                .firstOrNull()?.second
        }
    }
}
