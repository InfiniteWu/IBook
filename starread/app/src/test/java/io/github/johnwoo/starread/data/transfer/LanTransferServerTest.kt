package io.github.johnwoo.starread.data.transfer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网传书服务的安全与健壮性契约:
 * - 随机 token 鉴权(GET 页面与 PUT 上传缺一不可,常量时间比较);
 * - 请求行/请求头数量上限(防内存打穿);
 * - 去重落盘的原子占位(并发上传不互相覆盖);
 * - 响应不再带通配 CORS。
 */
class LanTransferServerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------- 纯函数 ----------

    @Test
    fun `token comparison rejects empty and mismatched`() {
        assertFalse(LanTransferServer.tokensMatch(null, "abc"))
        assertFalse(LanTransferServer.tokensMatch("", "abc"))
        assertFalse(LanTransferServer.tokensMatch("abc", ""))
        assertFalse(LanTransferServer.tokensMatch("abc", "abd"))
        assertTrue(LanTransferServer.tokensMatch("abc123", "abc123"))
    }

    @Test
    fun `query param extraction and decoding`() {
        assertEquals("tok", LanTransferServer.queryParam("t=tok", "t"))
        assertEquals("a b", LanTransferServer.queryParam("x=1&t=a+b", "t"))
        assertNull(LanTransferServer.queryParam("x=1", "t"))
        assertNull(LanTransferServer.queryParam("", "t"))
    }

    @Test
    fun `ipv4 selection prefers wifi and skips tunnels`() {
        // 有 Wi-Fi 优先 Wi-Fi,即便枚举顺序靠后
        assertEquals(
            "192.168.1.7",
            LanTransferServer.selectLanIpv4(
                listOf("eth0" to "10.0.0.5", "tun0" to "10.8.0.1", "wlan0" to "192.168.1.7"),
            ),
        )
        // 无 Wi-Fi → 跳过 tun/rmnet 虚拟网卡
        assertEquals(
            "10.0.0.5",
            LanTransferServer.selectLanIpv4(
                listOf("tun0" to "10.8.0.1", "rmnet0" to "10.1.1.1", "eth0" to "10.0.0.5"),
            ),
        )
        assertNull(LanTransferServer.selectLanIpv4(emptyList()))
        assertNull(LanTransferServer.selectLanIpv4(listOf("tun0" to "10.8.0.1")))
    }

    @Test
    fun `reserve unique file dedupes and rejects bad names`() {
        val f1 = LanTransferServer.reserveUniqueFile(tmp.root, "a.txt")
        assertNotNull(f1)
        assertEquals("a.txt", f1!!.name)
        assertTrue(f1.exists()) // 占位即创建
        assertEquals("a(1).txt", LanTransferServer.reserveUniqueFile(tmp.root, "a.txt")!!.name)
        assertEquals("a(2).txt", LanTransferServer.reserveUniqueFile(tmp.root, "a.txt")!!.name)
        // 非法名/无扩展名 → null
        assertNull(LanTransferServer.reserveUniqueFile(tmp.root, "evil.exe"))
        assertNull(LanTransferServer.reserveUniqueFile(tmp.root, "noext"))
        // 路径分隔符被剥掉,不会逃出目标目录
        val f4 = LanTransferServer.reserveUniqueFile(tmp.root, "../../etc/passwd.txt")
        assertNotNull(f4)
        assertEquals("passwd.txt", f4!!.name)
        assertEquals(tmp.root.canonicalPath, f4.parentFile.canonicalPath)
    }

    @Test
    fun `concurrent reservations never collide`() {
        val threads = 8
        val perThread = 20
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val done = CountDownLatch(threads)
        val failures = AtomicInteger(0)
        repeat(threads) {
            pool.execute {
                ready.countDown()
                ready.await()
                repeat(perThread) {
                    val f = LanTransferServer.reserveUniqueFile(tmp.root, "book.txt")
                    if (f == null || !f.exists()) failures.incrementAndGet()
                }
                done.countDown()
            }
        }
        done.await()
        pool.shutdownNow()
        assertEquals(0, failures.get())
        // 160 次并发占位 → 恰好 160 个互不相同的文件,无一覆盖
        assertEquals(threads * perThread, tmp.root.listFiles { f -> f.name.startsWith("book") }!!.size)
    }

    // ---------- 服务级(本机回环真实套接字) ----------

    private class Running(val server: LanTransferServer, val url: String) {
        val port: Int = Regex(":(\\d+)/").find(url)!!.groupValues[1].toInt()
        val token: String = Regex("[?&]t=([^&]+)").find(url)!!.groupValues[1]
    }

    private fun startServer(): Running {
        val server = LanTransferServer(tmp.root) {}
        return Running(server, server.start(0))
    }

    /** 发送原始请求,返回完整响应;连接被重置(服务端提前关闭)时返回空串。 */
    private fun request(port: Int, raw: String): String = runCatching {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(raw.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }.getOrDefault("")

    private fun statusOf(response: String): Int =
        Regex("HTTP/1\\.1 (\\d+)").find(response)?.groupValues?.get(1)?.toInt() ?: -1

    @Test
    fun `root page requires token and carries no wildcard CORS`() {
        val r = startServer()
        try {
            // 无 token → 403
            assertEquals(403, statusOf(request(r.port, "GET / HTTP/1.1\r\nHost: x\r\n\r\n")))
            // 错 token → 403
            assertEquals(403, statusOf(request(r.port, "GET /?t=wrong HTTP/1.1\r\nHost: x\r\n\r\n")))
            // 正确 token → 200 + 上传页,且不再有通配 CORS 头
            val ok = request(r.port, "GET /?t=${r.token} HTTP/1.1\r\nHost: x\r\n\r\n")
            assertEquals(200, statusOf(ok))
            assertTrue(ok.contains("星阅"))
            assertFalse(ok.contains("Access-Control-Allow-Origin"))
        } finally {
            r.server.stop()
        }
    }

    @Test
    fun `upload requires token then stores deduped file`() {
        val r = startServer()
        try {
            // 无 token → 403 且不落盘
            assertEquals(
                403,
                statusOf(request(r.port, "PUT /upload/a.txt HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello")),
            )
            assertEquals(0, tmp.root.listFiles()?.size)
            // query token → 200
            val ok = request(r.port, "PUT /upload/a.txt?t=${r.token} HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhello")
            assertEquals(200, statusOf(ok))
            assertEquals("hello", File(tmp.root, "a.txt").readText())
            // header token → 200,重名自动 (1)
            val ok2 = request(
                r.port,
                "PUT /upload/a.txt HTTP/1.1\r\nHost: x\r\nX-Upload-Token: ${r.token}\r\nContent-Length: 3\r\n\r\nabc",
            )
            assertEquals(200, statusOf(ok2))
            assertEquals("abc", File(tmp.root, "a(1).txt").readText())
            // 非法名 → 400
            assertEquals(
                400,
                statusOf(request(r.port, "PUT /upload/evil.exe?t=${r.token} HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\nhi")),
            )
        } finally {
            r.server.stop()
        }
    }

    @Test
    fun `malformed percent encoding in upload name yields 400 not silent close`() {
        val r = startServer()
        try {
            // "100%.txt" 不是合法 percent 序列:URLDecoder 会抛 IllegalArgumentException,
            // 服务端必须回 400 而不是让异常吞掉连接
            val resp = request(
                r.port,
                "PUT /upload/100%.txt?t=${r.token} HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\nhi",
            )
            assertEquals(400, statusOf(resp))
        } finally {
            r.server.stop()
        }
    }

    @Test
    fun `oversized request line and header flood are refused`() {
        val r = startServer()
        try {
            // 超长请求行 → 431(或直接断开)
            val big = "GET /" + "x".repeat(16 * 1024) + " HTTP/1.1\r\n\r\n"
            val resp1 = request(r.port, big)
            assertTrue("expected 431 or closed, got: ${resp1.take(40)}", resp1.isEmpty() || statusOf(resp1) == 431)
            // Header 洪泛 → 431(或断开)
            val flood = "GET /?t=${r.token} HTTP/1.1\r\nHost: x\r\n" + "X-Pad: 1\r\n".repeat(200) + "\r\n"
            val resp2 = request(r.port, flood)
            assertTrue("expected 431 or closed, got: ${resp2.take(40)}", resp2.isEmpty() || statusOf(resp2) == 431)
            // 服务器仍存活:正常请求照常服务
            val alive = request(r.port, "GET /?t=${r.token} HTTP/1.1\r\nHost: x\r\n\r\n")
            assertEquals(200, statusOf(alive))
        } finally {
            r.server.stop()
        }
    }

    @Test
    fun `bounded executor has finite queue and rejects overflow`() {
        val exec = LanTransferServer.newBoundedExecutor()
        try {
            assertEquals(6, exec.corePoolSize)
            assertEquals(6, exec.maximumPoolSize)
            assertEquals(12, exec.queue.remainingCapacity())
            val gate = CountDownLatch(1)
            val started = CountDownLatch(6)
            // 6 个 worker 占满 + 12 个排队 = 18,第 19 个必须被 AbortPolicy 拒绝
            repeat(18) {
                exec.execute {
                    started.countDown()
                    gate.await()
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            try {
                exec.execute {}
                fail("expected RejectedExecutionException when queue is full")
            } catch (_: RejectedExecutionException) {
                // expected
            }
            gate.countDown()
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun `connection flood is rejected and server stays responsive`() {
        val r = startServer()
        try {
            // 6 worker + 12 队列只容纳 18 个空闲连接,其余连接应被立即关闭
            val idle = (0 until 23).map {
                Socket("127.0.0.1", r.port).apply { soTimeout = 1_500 }
            }
            Thread.sleep(400)
            val closed = idle.count { s ->
                try {
                    s.getInputStream().read() == -1
                } catch (_: Exception) {
                    true
                }
            }
            assertTrue("expected excess connections to be closed, got $closed", closed >= 1)
            idle.forEach { runCatching { it.close() } }
            Thread.sleep(200)
            assertEquals(200, statusOf(request(r.port, "GET /?t=${r.token} HTTP/1.1\r\nHost: x\r\n\r\n")))
        } finally {
            r.server.stop()
        }
    }
}
