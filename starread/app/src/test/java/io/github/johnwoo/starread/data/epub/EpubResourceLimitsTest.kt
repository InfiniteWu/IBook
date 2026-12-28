package io.github.johnwoo.starread.data.epub

import io.github.johnwoo.starread.data.ResourceLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** EPUB 解压资源硬上限:实际读流计数,单章/全书文本、图片数量、单图字节、XML 深度均受限。 */
class EpubResourceLimitsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun writeEpub(
        name: String = "book.epub",
        chapterBody: String = "<html><body><p>正文</p></body></html>",
        imageData: ByteArray? = null,
        imageCount: Int = 0,
        chapterImage: ByteArray? = null,
    ): File {
        val file = File(tmp.root, name)
        ZipOutputStream(file.outputStream()).use { z ->
            fun put(path: String, data: ByteArray) {
                z.putNextEntry(ZipEntry(path))
                z.write(data)
                z.closeEntry()
            }
            put(
                "META-INF/container.xml",
                """<?xml version="1.0"?><container version="1.0"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""".toByteArray(),
            )
            val imgs = (0 until imageCount).joinToString("") { """<img src="p$it.jpg"/>""" }
            val body = chapterBody.replace("<!--IMGS-->", imgs)
            put("OEBPS/Text/ch1.xhtml", body.toByteArray())
            val coverMeta = if (imageData != null) """<meta name="cover" content="cov"/>""" else ""
            val coverItem = if (imageData != null) """<item id="cov" href="cover.jpg" media-type="image/jpeg"/>""" else ""
            put(
                "OEBPS/content.opf",
                """<?xml version="1.0"?><package version="2.0"><metadata><dc:title>Test</dc:title>$coverMeta</metadata><manifest><item id="c1" href="Text/ch1.xhtml" media-type="application/xhtml+xml"/>$coverItem</manifest><spine><itemref idref="c1"/></spine></package>""".toByteArray(),
            )
            if (imageData != null) put("OEBPS/cover.jpg", imageData)
            if (chapterImage != null) put("OEBPS/Text/p0.jpg", chapterImage)
            if (imageCount > 0) {
                repeat(imageCount) { put("OEBPS/Text/p$it.jpg", ByteArray(64) { 66 }) }
            }
        }
        return file
    }

    private fun expectIOException(block: () -> Unit) {
        try {
            block()
            fail("expected IOException")
        } catch (_: IOException) {
            // expected
        }
    }

    @Test
    fun `total xhtml text budget is enforced`() {
        val epub = writeEpub(chapterBody = "<html><body><p>${"甲".repeat(200)}</p></body></html>")
        expectIOException {
            EpubParser.parse(epub, null, ResourceLimits.Config(maxEpubTextChars = 100))
        }
    }

    @Test
    fun `single xhtml budget is enforced independently`() {
        val epub = writeEpub(chapterBody = "<html><body><p>${"甲".repeat(120)}</p></body></html>")
        expectIOException {
            EpubParser.parse(
                epub,
                null,
                ResourceLimits.Config(maxSingleXhtmlChars = 50, maxEpubTextChars = 1000),
            )
        }
    }

    @Test
    fun `image count budget is enforced`() {
        val epub = writeEpub(chapterBody = "<html><body><!--IMGS--></body></html>", imageCount = 4)
        expectIOException {
            EpubParser.parse(epub, null, ResourceLimits.Config(maxImageCount = 2))
        }
    }

    @Test
    fun `image byte budget uses actual stream not zip header`() {
        val imagesDir = File(tmp.root, "img")
        // 单图实际解压流 200 字节 > 限额 10 字节:必须按实际流拦截并删除半截文件
        val epub = writeEpub(
            chapterBody = """<html><body><img src="p0.jpg"/></body></html>""",
            chapterImage = ByteArray(200) { 67 },
        )
        val result = EpubParser.parse(epub, imagesDir, ResourceLimits.Config(maxImageBytes = 10))
        assertTrue(result.imageCount >= 1)
        assertFalse(imagesDir.listFiles()?.any { it.name.startsWith("img_000.") } == true)
    }

    @Test
    fun `xml depth budget is enforced`() {
        val deep = "<div>".repeat(20) + "文字" + "</div>".repeat(20)
        val epub = writeEpub(chapterBody = "<html><body>$deep</body></html>")
        expectIOException {
            EpubParser.parse(epub, null, ResourceLimits.Config(maxXmlDepth = 8))
        }
    }

    @Test
    fun `extractFromZip enforces cover image stream limit`() {
        val epub = writeEpub(imageData = ByteArray(200) { 68 })
        val covers = File(tmp.root, "covers")
        val limits = ResourceLimits.Config(maxImageBytes = 10)
        val result = runCatching {
            EpubCoverExtractor.extractFromZip(epub, covers, 7L, limits)
        }
        // cover.jpg 的真实字节流超限 → 返回 null 且不留下封面文件
        assertTrue(result.isSuccess)
        assertEquals(null, result.getOrNull())
        assertEquals(false, covers.listFiles()?.any { it.name.startsWith("7.") } == true)
    }
}
