package io.github.johnwoo.starread.data.epub

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** EPUB 目录严格路径匹配与图片缓存版本管理契约。 */
class EpubTocAndCacheTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `strict relative path resolves same filename in different directories`() {
        val spine = linkedMapOf(
            "OEBPS/Appendix/chapter1.xhtml" to 0,
            "OEBPS/Text/chapter1.xhtml" to 1,
        )
        // NCX 在 OEBPS/Misc/toc.ncx,href 用 ../Text/chapter1.xhtml
        assertEquals(1, EpubParser.resolveChapterSrc("../Text/chapter1.xhtml", "OEBPS/Misc", spine))
        // NCX 在 OEBPS/toc.ncx,href 用 Text/chapter1.xhtml
        assertEquals(1, EpubParser.resolveChapterSrc("Text/chapter1.xhtml", "OEBPS", spine))
        // 带 fragment
        assertEquals(0, EpubParser.resolveChapterSrc("../Appendix/chapter1.xhtml#s1", "OEBPS/Misc", spine))
        // 目录基准与 spine 不一致且无法严格匹配时,回退尾段匹配不崩
        assertEquals(0, EpubParser.resolveChapterSrc("chapter1.xhtml", "", spine))
    }

    @Test
    fun `image cache directory changes with source content and prunes old versions`() {
        val uri = "file:///sdcard/Books/book.epub"
        val d1 = EpubImageCache.dirName(uri, 1000L, 111L)
        val d2 = EpubImageCache.dirName(uri, 1000L, 222L)
        assertNotEquals(d1, d2)
        assertTrue(d1.startsWith(EpubImageCache.dirName(uri, 0L, 0L).substringBefore('_') + "_"))

        val root = tmp.root
        val old = File(root, d1).apply { mkdirs(); File(this, "img_000.jpg").writeText("old") }
        val cur = File(root, d2).apply { mkdirs(); File(this, "img_000.jpg").writeText("new") }
        val other = File(root, "otherbook_abc").apply { mkdirs() }

        EpubImageCache.pruneDirs(root, uri, d2)
        assertTrue(!old.exists())
        assertTrue(cur.exists())
        assertTrue(other.exists())

        EpubImageCache.deleteDirs(root, uri)
        assertTrue(!cur.exists())
        assertTrue(other.exists())
    }
}
