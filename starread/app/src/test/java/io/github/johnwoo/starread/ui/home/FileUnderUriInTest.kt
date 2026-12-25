package io.github.johnwoo.starread.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 删书连带清理传书源文件的安全边界:只认「canonical 路径确在目标目录下」的 file:// URI,
 * 其余(目录外/穿越/非 file 协议/目录本身/不存在)一律拒绝。
 */
class FileUnderUriInTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `accepts file under dir`() {
        val f = File(tmp.root, "上传书.epub").apply { writeText("x") }
        assertEquals(f, fileUnderUriIn("file://" + f.absolutePath, tmp.root))
    }

    @Test
    fun `rejects file outside dir`() {
        val outside = File(tmp.root.parentFile, "outside-${System.nanoTime()}.txt").apply { writeText("x") }
        try {
            assertNull(fileUnderUriIn("file://" + outside.absolutePath, tmp.root))
        } finally {
            outside.delete()
        }
    }

    @Test
    fun `rejects traversal escaping dir`() {
        // /<tmp>/../<tmpsass>/secret.txt 规范化后落在 tmp 之外
        val sneaky = "${tmp.root.absolutePath}/../secret.txt"
        assertNull(fileUnderUriIn("file://$sneaky", tmp.root))
    }

    @Test
    fun `rejects non-file scheme missing and directories`() {
        assertNull(fileUnderUriIn("content://documents/document/1", tmp.root))
        assertNull(fileUnderUriIn("file:///definitely/not/here.txt", tmp.root))
        assertNull(fileUnderUriIn("file://" + tmp.root.absolutePath, tmp.root)) // 目录本身
    }
}
