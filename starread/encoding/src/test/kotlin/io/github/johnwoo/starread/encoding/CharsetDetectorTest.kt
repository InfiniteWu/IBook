package io.github.johnwoo.starread.encoding

import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals

class CharsetDetectorTest {

    @Test
    fun `utf8 bom detected`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "第一章".toByteArray(Charsets.UTF_8)
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.UTF8, r.charset)
        assertEquals(CharsetDetector.Confidence.BOM, r.confidence)
    }

    @Test
    fun `utf16le bom detected`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "第一章".toByteArray(Charsets.UTF_16LE)
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.UTF16LE, r.charset)
    }

    @Test
    fun `utf16be bom detected`() {
        val bytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            "第一章".toByteArray(Charsets.UTF_16BE)
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.UTF16BE, r.charset)
    }

    @Test
    fun `pure ascii treated as utf8`() {
        val r = CharsetDetector.detect("Hello world\n".toByteArray())
        assertEquals(CharsetDetector.Charset0.UTF8, r.charset)
    }

    @Test
    fun `utf8 without bom high confidence`() {
        val r = CharsetDetector.detect("第一章 测试内容\n".toByteArray(Charsets.UTF_8))
        assertEquals(CharsetDetector.Charset0.UTF8, r.charset)
        assertEquals(CharsetDetector.Confidence.HIGH, r.confidence)
    }

    @Test
    fun `gbk bytes detected as gb18030`() {
        // GBK 编码的"第一章 中文内容"(与 UTF-8 字节序列不同,且非法 UTF-8)
        val gbkBytes = "第一章 中文内容".toByteArray(Charset.forName("GBK"))
        val r = CharsetDetector.detect(gbkBytes)
        assertEquals(CharsetDetector.Charset0.GB18030, r.charset)
    }

    @Test
    fun `utf8 split across 64kb sample boundary is not misdetected as gb18030`() {
        // 21843 个「中」(65529 字节) + 5 个 ASCII = 65534 字节,
        // 采样截断在第 65536 字节:恰好把下一个「中」(E4 B8 AD)切成 E4 B8 残留。
        // 修复前:UTF-8 严格解码失败 → GB18030 恰好能吃下 E4 B8 → 误判 GB18030 全文乱码。
        val text = "中".repeat(21843) + "abcde" + "中测试文本"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.UTF8, r.charset, "采样边界截断多字节字符不应误判")
        // 全文解码应还原原文(而不是 GB18030 乱码)
        val full = CharsetDetector.decodeFull(r, bytes)
        assertEquals(text, full)
    }

    @Test
    fun `utf8 4-byte emoji split across sample boundary`() {
        // 4 字节 emoji(F0 9F 98 80)同样可能被采样边界拦腰切断
        val prefix = "b".repeat(65535)
        val text = prefix + "😀" + "结尾"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.UTF8, r.charset)
        assertEquals(text, CharsetDetector.decodeFull(r, bytes))
    }

    @Test
    fun `gb18030 file whose sample cut lands mid double-byte char still detected`() {
        // 反向场景:真 GB18030 中文文件,采样边界(65536)恰好切在一个双字节字符中间。
        // "X"(1 字节) + 全 2 字节 GB 字符 → 总字节奇偶错位,边界必切半字。
        val text = "X" + "中文内容测试".repeat(5462)
        val bytes = text.toByteArray(Charset.forName("GB18030"))
        require(bytes.size > 65536) { "测试数据必须超过采样窗口" }
        val r = CharsetDetector.detect(bytes)
        assertEquals(CharsetDetector.Charset0.GB18030, r.charset)
        assertEquals(text, CharsetDetector.decodeFull(r, bytes))
    }

    @Test
    fun `bomless utf16le heuristic`() {
        // 无 BOM、奇数字节位全 0 的 UTF-16LE 文本
        val text = "第一章 序言内容".repeat(10)
        val bytes = text.toByteArray(Charsets.UTF_16LE) // 无 BOM 手写
        val noBom = if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte())
            bytes.copyOfRange(2, bytes.size)
        else bytes
        val r = CharsetDetector.detect(noBom)
        assertEquals(CharsetDetector.Charset0.UTF16LE, r.charset)
        assertEquals(CharsetDetector.Confidence.LOW, r.confidence)
    }
}