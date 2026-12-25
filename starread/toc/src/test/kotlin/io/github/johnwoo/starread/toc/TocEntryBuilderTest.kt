package io.github.johnwoo.starread.toc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TocEntryBuilderTest {

    @Test
    fun `collects chapters with char offsets`() {
        val lines = listOf(
            "内容简介",
            "第一章 起步",
            "正文正文正文",
            "第二章 转折",
        )
        val builder = TocEntryBuilder()
        var offset = 0L
        lines.forEachIndexed { i, line ->
            builder.feed(line, offset)
            offset += line.length + 1 // +换行符
        }
        assertEquals(2, builder.entries.size)
        assertEquals("第一章 起步", builder.entries[0].title)
        assertEquals(5L, builder.entries[0].charOffset) // "内容简介\n" 共 5 字符
        assertEquals("第二章 转折", builder.entries[1].title)
    }

    @Test
    fun `adjacent duplicate titles deduped`() {
        val builder = TocEntryBuilder()
        builder.feed("第一章", 0)
        builder.feed("第一章", 4) // 排版错误重复
        builder.feed("第二章", 8)
        assertEquals(2, builder.entries.size)
    }

    @Test
    fun `decreasing chapter numbers rejected`() {
        val builder = TocEntryBuilder()
        builder.feed("第10章", 0)
        builder.feed("第3章", 10) // 明显乱序 → 拒绝
        builder.feed("第11章", 20)
        assertEquals(2, builder.entries.size)
        assertEquals(listOf("第10章", "第11章"), builder.entries.map { it.title })
    }

    @Test
    fun `density guard triggers on suspicious books`() {
        val builder = TocEntryBuilder()
        repeat(100) { i ->
            builder.feed(if (i % 2 == 0) "第${i}章" else "正文", 0)
        }
        assertTrue(builder.suspiciousDensity())
    }

    @Test
    fun `normal book not suspicious`() {
        val builder = TocEntryBuilder()
        repeat(100) { i -> builder.feed(if (i == 0) "第一章" else "正文内容", 0) }
        assertFalse(builder.suspiciousDensity())
    }

    @Test
    fun `volume marker resets monotonic chapter guard`() {
        val builder = TocEntryBuilder()
        builder.feed("第一卷 风起", 0)
        builder.feed("第三章 转折", 10)
        builder.feed("第十一章 高峰", 20)
        // 新卷开启:章号重新计数,不得被上一卷的大章号单调性护栏误杀
        builder.feed("第二卷 落幕", 30)
        builder.feed("第一章 回归", 40)
        assertEquals(
            listOf("第一卷 风起", "第三章 转折", "第十一章 高峰", "第二卷 落幕", "第一章 回归"),
            builder.entries.map { it.title },
        )
    }

    @Test
    fun `volume-level reset covers 部 and 册 for multi-volume sets`() {
        // 实体书套装:卷/部/册都是卷级标题,章号在其内重新计数,
        // 单调性护栏随卷级标题重置(与"卷"同一语义)。
        val builder = TocEntryBuilder()
        builder.feed("第一部 启程", 0)
        builder.feed("第五章 夜行", 10)
        builder.feed("第十一章 逆风", 20)
        builder.feed("第二部 归来", 30)
        builder.feed("第二章 灯火", 40)
        builder.feed("第三册 远行", 50)
        builder.feed("第一章 新生", 60)
        assertEquals(
            listOf("第一部 启程", "第五章 夜行", "第十一章 逆风", "第二部 归来", "第二章 灯火", "第三册 远行", "第一章 新生"),
            builder.entries.map { it.title },
        )
    }

    @Test
    fun `chinese numerals parse to values`() {
        // 回归:ChineseNumber.parse 曾因 return@let 后落入 return null 而对一切输入返回 null,
        // 导致中文数字章的单调性护栏整体失效。
        assertEquals(1L, TocEntryBuilder.parseChineseOrArabic("一"))
        assertEquals(11L, TocEntryBuilder.parseChineseOrArabic("十一"))
        assertEquals(108L, TocEntryBuilder.parseChineseOrArabic("一百零八"))
        assertEquals(250L, TocEntryBuilder.parseChineseOrArabic("二百五十"))
        assertEquals(10_000L, TocEntryBuilder.parseChineseOrArabic("一万"))
        assertEquals(100_000L, TocEntryBuilder.parseChineseOrArabic("十万"))
        assertNull(TocEntryBuilder.parseChineseOrArabic("甲乙"))
    }

    @Test
    fun `decreasing chinese chapter numbers rejected`() {
        val builder = TocEntryBuilder()
        builder.feed("第一章", 0)
        builder.feed("第三十章", 10)
        builder.feed("第二章", 20) // 2+1 < 30 →明显乱序,拒绝
        assertEquals(listOf("第一章", "第三十章"), builder.entries.map { it.title })
    }

    @Test
    fun `unitless chinese digits assemble by decimal place`() {
        // 无边位词(十/百/千/万)的纯数字串按十进制位权拼数,而不是末位覆盖:
        // 「一二三」是 123 而非 3,「二〇五」是 205。
        assertEquals(123L, TocEntryBuilder.parseChineseOrArabic("一二三"))
        assertEquals(205L, TocEntryBuilder.parseChineseOrArabic("二〇五"))
        assertEquals(5L, TocEntryBuilder.parseChineseOrArabic("五"))
        // 含数位词的仍走位值算法,不受影响
        assertEquals(25L, TocEntryBuilder.parseChineseOrArabic("二十五"))
        assertEquals(122L, TocEntryBuilder.parseChineseOrArabic("一百二十二"))
    }

    @Test
    fun `place-value chapter keeps monotonic guard sane`() {
        // 回归:「第一百二十二章」之后的「第一二三章」(=123)不得被误判乱序丢弃
        val builder = TocEntryBuilder()
        builder.feed("第一百二十二章", 0)
        builder.feed("第一二三章", 50)
        assertEquals(listOf("第一百二十二章", "第一二三章"), builder.entries.map { it.title })
    }
}