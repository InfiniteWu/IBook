package io.github.johnwoo.starread.toc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ChapterMatcherTest {

    private val matcher = ChapterMatcher()

    @Test
    fun `simple arabic chapter`() {
        val m = matcher.match("第1章 初入江湖")
        assertNotNull(m)
        assertEquals("1", m.numberToken)
        assertEquals("初入江湖", m.chapterName)
    }

    @Test
    fun `chinese numeral with surrounding spaces`() {
        // 注意:数字串内部不允许夹空格(与原版一致),只容忍"第"后与量词前的空白
        val m = matcher.match("第 二十三 章")
        assertNotNull(m)
        assertEquals("二十三", m.numberToken)
    }

    @Test
    fun `uppercase numerals and circled zero`() {
        assertNotNull(matcher.match("第壹佰零捌章"))
        assertNotNull(matcher.match("第○七回"))
    }

    @Test
    fun `all quantifiers recognized`() {
        for (q in listOf("章", "节", "卷", "回", "集")) {
            assertNotNull(matcher.match("第三$q 标题"), "量词 $q 应命中")
        }
    }

    @Test
    fun `title only no chapter name`() {
        val m = matcher.match("第二章")
        assertNotNull(m)
        assertEquals("", m.chapterName)
    }

    @Test
    fun `small prefix junk tolerated`() {
        assertNotNull(matcher.match("  ·第一章"))
        assertNotNull(matcher.match("　　序第一章")) // ≤20 杂质字符
    }

    @Test
    fun `prefix too long rejected`() {
        val junk = "杂".repeat(21)
        assertNull(matcher.match("${junk}第一章"))
    }

    @Test
    fun `long body line with chapter reference rejected by length window`() {
        // 整行锚定 + 长度窗:长正文行(>128)内的"第X章"引用不误报。
        // 注意:短正文行内嵌"第X章"在原版算法中同样会命中(已知局限),
        // 由 TocEntryBuilder 的单调性校验与密度护栏兜底。
        val body = "他忽然想起《三体》里写道黑暗森林法则的那一段剧情".repeat(6)
        assertNull(matcher.match("${body}第二章的内容"))
    }

    @Test
    fun `too short line rejected`() {
        assertNull(matcher.match("第1")) // < minLength
    }

    @Test
    fun `too long line rejected`() {
        assertNull(matcher.match("第一章" + "很长的正文".repeat(40)))
    }

    @Test
    fun `invalid number token rejected`() {
        assertNull(matcher.match("第ABC章"))
    }

    @Test
    fun `quantifier is captured for volume resets`() {
        assertEquals("章", matcher.match("第三十章 突围")?.quantifier)
        assertEquals("卷", matcher.match("第二卷 风起")?.quantifier)
    }

    @Test
    fun `digit set covers 万 and 两 like TextNormalizer`() {
        // 口径对齐:排版层(TextNormalizer)认「第一万章」「第两章」,目录层也必须认
        val wan = matcher.match("第一万章")
        assertNotNull(wan)
        assertEquals("一万", wan.numberToken)
        assertEquals(10_000L, TocEntryBuilder.parseChineseOrArabic("一万"))
        val liang = matcher.match("第两章")
        assertNotNull(liang)
        assertEquals("两", liang.numberToken)
        assertEquals(2L, TocEntryBuilder.parseChineseOrArabic("两"))
    }
}
