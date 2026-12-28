package io.github.johnwoo.starread.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 备份导入等入口的流式限额契约:超限在读取过程中即抛出,不先整包 readBytes()。 */
class ResourceLimitsTest {

    @Test
    fun `readTextBounded accepts exact limit and utf8 text`() {
        val text = "星读阅测试".repeat(10)
        val bytes = text.toByteArray(Charsets.UTF_8)
        assertEquals(text, ByteArrayInputStream(bytes).readTextBounded(bytes.size.toLong()))
    }

    @Test
    fun `readTextBounded rejects over-limit stream and writes at most limit bytes`() {
        val out = ByteArrayOutputStream()
        try {
            ByteArrayInputStream(ByteArray(1001) { 65 }).copyBoundedTo(out, 1000L)
            fail("expected IOException")
        } catch (expected: IOException) {
            assertTrue(out.size() <= 1000)
        }
        try {
            ByteArrayInputStream(ByteArray(1001) { 65 }).readTextBounded(1000L)
            fail("expected IOException")
        } catch (expected: IOException) {
            // expected
        }
    }
}
