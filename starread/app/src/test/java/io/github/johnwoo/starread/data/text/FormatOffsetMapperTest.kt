package io.github.johnwoo.starread.data.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * smartFormat 切换时的字符偏移映射(M2:单书实时切换智能排版)。
 * 排版重写会移动所有偏移,必须靠内容锚点而非比例换算找回原位置。
 */
class FormatOffsetMapperTest {

    @Test
    fun `maps offset from formatted text back to raw text`() {
        // 智能排版去掉空行与缩进:raw → formatted
        val raw = "第一章 启程\n\n  天色 east 发白。\n\n  他出发了。\n"
        val formatted = TextNormalizer.smartFormat(raw)
        val target = "他出发了"
        val mapper = FormatOffsetMapper(formatted, raw)
        val mapped = mapper.mapOffset(formatted.indexOf(target))
        assertEquals(raw.indexOf(target), mapped)
    }

    @Test
    fun `maps offset from raw text to formatted text`() {
        // 反方向:raw → formatted(开启智能排版)
        val raw = "第一章 启程\n\n  天色发白。\n\n  他出发了。\n"
        val formatted = TextNormalizer.smartFormat(raw)
        val target = "他出发了"
        val mapper = FormatOffsetMapper(raw, formatted)
        val mapped = mapper.mapOffset(raw.indexOf(target))
        assertEquals(formatted.indexOf(target), mapped)
    }

    @Test
    fun `remaps across paragraph merge`() {
        // smartFormat 会并段:raw 两行 → formatted 一行(混排补空格规则见 TextNormalizer)
        val raw = "Hello\nWorld"
        val formatted = TextNormalizer.smartFormat(raw)
        // formatted 中 "World" 的起点
        val mapper = FormatOffsetMapper(raw, formatted)
        val wInRaw = raw.indexOf("World")
        val wInFormatted = formatted.indexOf("World")
        assertEquals(wInFormatted, mapper.mapOffset(wInRaw))
    }

    @Test
    fun `returns null when anchor cannot be found`() {
        val mapper = FormatOffsetMapper("完全不同的内容甲", "另一本书的内容乙丙丁")
        assertNull(mapper.mapOffset(3))
    }

    @Test
    fun `handles boundary offsets without crashing`() {
        val text = "开头\n正文内容。"
        val mapper = FormatOffsetMapper(text, text)
        // 相同文本:偏移应原样返回
        assertEquals(0, mapper.mapOffset(0))
        assertEquals(text.length, mapper.mapOffset(text.length))
        assertEquals(text.indexOf("正"), mapper.mapOffset(text.indexOf("正")))
    }

    @Test
    fun `finds exact position when text is shifted`() {
        // 新版全文前移 2 个字符:映射结果应精确跟随位移
        val old = "解説。".repeat(40)
        val new = "XX$old"
        val mapper = FormatOffsetMapper(old, new)
        assertEquals(102, mapper.mapOffset(100))
    }
}