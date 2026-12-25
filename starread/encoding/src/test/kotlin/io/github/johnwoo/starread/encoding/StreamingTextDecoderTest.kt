package io.github.johnwoo.starread.encoding

import java.io.InputStream
import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [StreamingTextDecoder] 与旧实现(整读 → String(charset) → replace 归一)的等价性。
 * 重点:块边界劈开的 \r\n、多字节字符、SAF 短读。
 */
class StreamingTextDecoderTest {

    private val utf8: Charset = Charset.forName("UTF-8")
    private val gb: Charset = Charset.forName("GB18030")

    /** 旧实现基线:整读 + replace 归一。 */
    private fun legacy(bytes: ByteArray, cs: Charset): String =
        String(bytes, cs).replace("\r\n", "\n").replace('\r', '\n')

    private fun stream(bytes: ByteArray, maxRead: Int = Int.MAX_VALUE): InputStream =
        object : InputStream() {
            private var pos = 0
            override fun read(): Int = if (pos < bytes.size) bytes[pos++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= bytes.size) return -1
                val n = minOf(len, maxRead, bytes.size - pos)
                System.arraycopy(bytes, pos, b, off, n)
                pos += n
                return n
            }
        }

    private fun decode(bytes: ByteArray, cs: Charset, maxRead: Int = Int.MAX_VALUE): String {
        val sb = StringBuilder()
        StreamingTextDecoder.readNormalized(stream(bytes, maxRead), cs) { sb.append(it) }
        return sb.toString()
    }

    @Test
    fun `plain ascii passes through`() {
        val text = "hello world 0123456789".repeat(10)
        val bytes = text.toByteArray(utf8)
        assertEquals(legacy(bytes, utf8), decode(bytes, utf8))
    }

    @Test
    fun `crlf and bare cr normalize`() {
        val text = "a\r\nb\rc\nd\r\n\r\ne"
        val bytes = text.toByteArray(utf8)
        val out = decode(bytes, utf8)
        assertEquals("a\nb\nc\nd\n\ne", out)
        assertEquals(legacy(bytes, utf8), out)
    }

    @Test
    fun `crlf split across block boundary`() {
        // \r 落在块尾最后一字节,\n 落在下一块首字节
        val prefix = "x".repeat(StreamingTextDecoder.BLOCK_SIZE - 1)
        val text = prefix + "\r\n" + "y".repeat(100)
        val bytes = text.toByteArray(utf8)
        val out = decode(bytes, utf8)
        assertTrue(out.contains("x\n"), "边界 \\r\\n 应归一为单个 \\n")
        assertEquals(legacy(bytes, utf8), out)
    }

    @Test
    fun `four byte emoji straddles block boundary`() {
        val prefix = "z".repeat(StreamingTextDecoder.BLOCK_SIZE - 2)
        val text = prefix + "😀" + "tail"
        val bytes = text.toByteArray(utf8)
        assertEquals(legacy(bytes, utf8), decode(bytes, utf8))
    }

    @Test
    fun `gb18030 two byte char straddles block boundary`() {
        val prefix = "a".repeat(StreamingTextDecoder.BLOCK_SIZE - 1)
        val text = prefix + "漢字_test"
        val bytes = text.toByteArray(gb)
        assertEquals(legacy(bytes, gb), decode(bytes, gb))
    }

    @Test
    fun `trailing cr at eof becomes newline`() {
        val bytes = "abc\r".toByteArray(utf8)
        assertEquals("abc\n", decode(bytes, utf8))
    }

    @Test
    fun `cr cr lf yields two newlines`() {
        val bytes = "a\r\r\nb".toByteArray(utf8)
        assertEquals("a\n\nb", decode(bytes, utf8))
    }

    @Test
    fun `empty stream yields nothing`() {
        assertEquals("", decode(ByteArray(0), utf8))
    }

    @Test
    fun `short reads still work`() {
        // SAF 短读模拟:每次 read 至多 7 字节
        val sb = StringBuilder()
        val rnd = kotlin.random.Random(42)
        repeat(20_000) {
            sb.append(
                when (rnd.nextInt(6)) {
                    0 -> "汉"
                    1 -> "字"
                    2 -> "\r\n"
                    3 -> "\r"
                    4 -> "abc😀"
                    else -> " "
                }
            )
        }
        val text = sb.toString()
        val bytes = text.toByteArray(utf8)
        assertEquals(legacy(bytes, utf8), decode(bytes, utf8, maxRead = 7))
    }

    @Test
    fun `large mixed file matches legacy byte for byte`() {
        // 产品上限 20MB 的缩比验证:~1.5MB 混合内容
        val sb = StringBuilder()
        val rnd = kotlin.random.Random(7)
        val para = "读书破万卷,下笔如有神。the quick brown fox jumps over 0123456789。"
        while (sb.length < 500_000) {
            repeat(rnd.nextInt(5, 20)) { sb.append(para) }
            sb.append('\n')
            if (rnd.nextInt(4) == 0) sb.append('\r')
            if (rnd.nextInt(10) == 0) sb.append("行内\r\n混排\r")
        }
        val bytes = sb.toString().toByteArray(utf8)
        assertEquals(legacy(bytes, utf8), decode(bytes, utf8))
    }

    @Test
    fun `decodeToString equals readNormalized accumulation`() {
        val bytes = "a\r\nb\rc".toByteArray(utf8)
        val sb = StringBuilder()
        StreamingTextDecoder.readNormalized(stream(bytes), utf8) { sb.append(it) }
        assertEquals(sb.toString(), StreamingTextDecoder.decodeToString(stream(bytes), utf8))
    }
}