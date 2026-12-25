package io.github.johnwoo.starread.data.epub

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * squeezeWithOffsets:\n 压缩 + trim 的同时把旧坐标映射到新坐标。
 * 这是 EPUB 章节目录偏移在排版压缩后不错位的关键(第二批修复)。
 */
class EpubSqueezeTest {

    @Test
    fun `no squeeze needed keeps text and offsets`() {
        val raw = "a\nb\nc"
        val r = EpubParser.squeezeWithOffsets(raw, intArrayOf(0, 2, 4))
        assertEquals("a\nb\nc", r.text)
        assertArrayEquals(intArrayOf(0, 2, 4), r.offsets)
    }

    @Test
    fun `three newlines collapse to two and marker maps past collapse`() {
        val raw = "ab\n\n\n\ncd" // a(0) b(1) \n(2) \n(3) \n(4) \n(5) c(6) d(7)
        val r = EpubParser.squeezeWithOffsets(raw, intArrayOf(0, 2, 3))
        assertEquals("ab\n\ncd", r.text)
        // a→0、第一个\n→2、第二个\n→3(压缩后的第二个 \n 位置)
        assertEquals(0, r.offsets[0])
        assertEquals(2, r.offsets[1])
        assertEquals(3, r.offsets[2])
    }

    @Test
    fun `marker still points at same character after squeeze`() {
        val raw = "第一章\n\n\n正文\n\n\n\n结尾"
        // 标记指向各段首字符:第(0)、正(6)、结(12)
        val markers = intArrayOf(0, 6, 12)
        val r = EpubParser.squeezeWithOffsets(raw, markers)
        for (i in markers.indices) {
            val ch = raw[markers[i]]
            assertEquals("标记 $i 应仍指向同一字符", ch.toString(), r.text[r.offsets[i]].toString())
        }
    }

    @Test
    fun `leading whitespace trimmed maps to zero`() {
        val raw = "\n\n  正文"
        val r = EpubParser.squeezeWithOffsets(raw, intArrayOf(0, 4))
        assertEquals("正文", r.text)
        assertEquals(0, r.offsets[0])
        assertEquals(0, r.offsets[1])
    }

    @Test
    fun `trailing whitespace trim does not disturb earlier markers`() {
        val raw = "正文\n\n\n\n"
        val r = EpubParser.squeezeWithOffsets(raw, intArrayOf(0, 2))
        assertEquals("正文", r.text)
        assertArrayEquals(intArrayOf(0, 2), r.offsets)
    }

    @Test
    fun `all whitespace collapses to empty`() {
        val r = EpubParser.squeezeWithOffsets("  \n\n ", intArrayOf(0, 2))
        assertEquals("", r.text)
        assertArrayEquals(intArrayOf(0, 0), r.offsets)
    }

    @Test
    fun `run longer than two still leaves at most two newlines`() {
        val raw = "a\n\n\n\n\n\nb"
        val r = EpubParser.squeezeWithOffsets(raw, intArrayOf(0))
        assertEquals("a\n\nb", r.text)
    }
}