package io.github.johnwoo.starread.data.text

import org.junit.Assert.assertEquals
import org.junit.Test

class TextNormalizerTest {

    @Test
    fun `去除空白行并保留段落分隔`() {
        val raw = "第一段。\n\n\n第二段内容。\n"
        assertEquals("\u3000\u3000第一段。\n\u3000\u3000第二段内容。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `拼接被错误截断的行`() {
        val raw = "他抬头望着山道，人\n民密密麻麻全是,\n少男少女。\n"
        assertEquals("\u3000\u3000他抬头望着山道，人民密密麻麻全是,少男少女。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `句末标点后的无缩进行作为新段落并补缩进`() {
        val raw = "他说完了。\n下一段没有缩进。\n"
        assertEquals("\u3000\u3000他说完了。\n\u3000\u3000下一段没有缩进。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `保留既有全角缩进不重复叠加`() {
        val raw = "\u3000\u3000已有缩进的段落。\n"
        assertEquals("\u3000\u3000已有缩进的段落。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `半角缩进归一为全角`() {
        val raw = "    四个空格开头。\n"
        assertEquals("\u3000\u3000四个空格开头。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `章标题不缩进`() {
        val raw = "第1章 武道之路\n正文从这里开始。"
        assertEquals("第1章 武道之路\n\u3000\u3000正文从这里开始。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `常见小标题不缩进`() {
        val raw = "楔子\n很多年前。"
        assertEquals("楔子\n\u3000\u3000很多年前。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `中西文混排断行补空格`() {
        val raw = "He ran to the\nstore quickly."
        assertEquals("\u3000\u3000He ran to the store quickly.", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `引号收尾视为句末`() {
        val raw = "他说:\u201C走。\u201D\n然后离开了。"
        assertEquals("\u3000\u3000他说:\u201C走。\u201D\n\u3000\u3000然后离开了。", TextNormalizer.smartFormat(raw))
    }

    @Test
    fun `大写中文数字章标题按标题处理`() {
        // 「第壹章」必须与目录识别口径一致:独立成段、不加正文缩进
        val raw = "上一章的内容到此结束。\n第壹章 风云骤起\n"
        val out = TextNormalizer.smartFormat(raw)
        org.junit.Assert.assertTrue(out.contains("\n第壹章 风云骤起"))
        org.junit.Assert.assertFalse(out.contains("\u3000\u3000第壹章"))
    }

    @Test
    fun `全角数字章标题按标题处理`() {
        val raw = "上一章的内容到此结束。\n第３章 转折\n"
        val out = TextNormalizer.smartFormat(raw)
        org.junit.Assert.assertTrue(out.contains("\n第３章 转折"))
        org.junit.Assert.assertFalse(out.contains("\u3000\u3000第３章"))
    }
}
