package io.github.johnwoo.starread.encoding

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [CharsetDetector.streamingCharset] 的 BOM 跳数契约:
 * 三种 BOM 的识别与跳过字节数(剥离发生在解码源拼接处,U+FEFF 不得进入正文)。
 */
class CharsetDetectorStreamingCharsetTest {

    private fun plan(bytes: ByteArray): Pair<String, Int> {
        val result = CharsetDetector.detect(bytes)
        val (cs, skip) = CharsetDetector.streamingCharset(result, bytes)
        return cs.name() to skip
    }

    @Test
    fun `utf-8 bom skipped`() {
        val bytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte(), 'a'.code.toByte())
        assertEquals("UTF-8" to 3, plan(bytes))
    }

    @Test
    fun `utf-8 without bom no skip`() {
        val bytes = "中文abc".toByteArray(Charsets.UTF_8)
        assertEquals("UTF-8" to 0, plan(bytes))
    }

    @Test
    fun `utf-16le bom skipped`() {
        val bytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x2D, 0x4E)
        assertEquals("UTF-16LE" to 2, plan(bytes))
    }

    @Test
    fun `utf-16be bom skipped`() {
        val bytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte(), 0x4E, 0x2D)
        assertEquals("UTF-16BE" to 2, plan(bytes))
    }

    @Test
    fun `gb18030 no bom no skip`() {
        val bytes = "漢字文本".toByteArray(charset("GB18030"))
        assertEquals("GB18030" to 0, plan(bytes))
    }
}