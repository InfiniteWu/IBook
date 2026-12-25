package io.github.johnwoo.starread.data.epub

import io.github.johnwoo.starread.data.epub.EpubParser.copyBoundedTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * copyBoundedTo 是防「恶意 EPUB 超大图解包打满磁盘」的唯一闸口，
 * 超限必须抛 IOException（调用方 EpubParser 会落 〔插图缺失〕 并删半截文件）。
 */
class CopyBoundedToTest {

    private fun stream(size: Int) =
        ByteArrayInputStream(ByteArray(size) { ('a' + it % 26).code.toByte() })

    @Test
    fun `rejects input exceeding limit and writes at most limit bytes`() {
        val limit = 1000L
        val out = ByteArrayOutputStream()
        try {
            stream(1001).copyBoundedTo(out, limit)
            fail("expected IOException when input exceeds limit")
        } catch (expected: IOException) {
            // 半截输出不得多于 limit，防止磁盘被打穿
            assertTrue("wrote ${out.size()} > $limit", out.size() <= limit)
        }
    }

    @Test
    fun `accepts input exactly at limit`() {
        val limit = 4096L
        val out = ByteArrayOutputStream()
        val written = stream(limit.toInt()).copyBoundedTo(out, limit)
        assertEquals(limit, written)
        assertEquals(limit.toInt(), out.size())
    }

    @Test
    fun `passes through small input untouched`() {
        val out = ByteArrayOutputStream()
        val written = stream(64).copyBoundedTo(out, 20L * 1024 * 1024)
        assertEquals(64L, written)
        assertEquals(64, out.size())
    }
}
