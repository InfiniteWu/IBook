package io.github.johnwoo.starread.data.backup

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * parseBackup:备份 JSON → 待插入数据(纯函数层)。
 * 重点覆盖第二批修复:addedAt/lastReadAt 恢复、越界字段钳制。
 */
class BackupManagerParseTest {

    private fun bookJson(block: JSONObject.() -> Unit): String {
        val root = JSONObject()
            .put("version", 1)
            .put("books", JSONArray().apply {
                put(JSONObject().apply {
                    put("title", "测试书")
                    put("format", "txt")
                    block()
                })
            })
        return root.toString()
    }

    @Test
    fun `addedAt and lastReadAt are restored`() {
        val json = bookJson {
            put("addedAt", 1700000000000L)
            put("lastReadAt", 1700000009999L)
            put("lastCharOffset", 123L)
            put("percent", 0.5)
        }
        val restored = parseBackup(json)
        assertEquals(1, restored.size)
        assertEquals(1700000000000L, restored[0].addedAt)
        assertEquals(1700000009999L, restored[0].lastReadAt)
        assertEquals(123L, restored[0].lastCharOffset)
        assertEquals(0.5f, restored[0].progressPercent, 1e-6f)
    }

    @Test
    fun `missing timestamps fall back to safe defaults`() {
        val restored = parseBackup(bookJson { })
        assertEquals(1, restored.size)
        // addedAt 缺省 = 当前时间(>0);lastReadAt 缺省 = null
        assertEquals(true, restored[0].addedAt > 0)
        assertNull(restored[0].lastReadAt)
    }

    @Test
    fun `out of range values are clamped`() {
        val json = bookJson {
            put("lastCharOffset", -500L)
            put("percent", 3.7)
        }
        val r = parseBackup(json)[0]
        assertEquals(0L, r.lastCharOffset)
        assertEquals(1f, r.progressPercent, 1e-6f)
    }

    @Test
    fun `future timestamp beyond now is rejected to now`() {
        val future = System.currentTimeMillis() + 86400_000L * 30
        val r = parseBackup(bookJson { put("addedAt", future) })[0]
        assertEquals(true, r.addedAt <= System.currentTimeMillis())
    }

    @Test
    fun `blank title becomes unnamed`() {
        val r = parseBackup(bookJson { put("title", "  ") })[0]
        assertEquals("未命名", r.title)
    }

    @Test
    fun `unsupported version is rejected`() {
        val json = JSONObject().put("version", 99).put("books", JSONArray()).toString()
        assertThrows(IllegalArgumentException::class.java) { parseBackup(json) }
    }

    @Test
    fun `toc and bookmarks round trip`() {
        val json = JSONObject()
            .put("version", 1)
            .put(
                "books", JSONArray().put(
                    JSONObject()
                        .put("title", "B")
                        .put("format", "epub")
                        .put(
                            "toc", JSONArray().put(
                                JSONObject()
                                    .put("title", "第一章")
                                    .put("charOffset", 10L)
                                    .put("ord", 0)
                                    .put("level", 1),
                            ),
                        )
                        .put(
                            "bookmarks", JSONArray().put(
                                JSONObject()
                                    .put("charOffset", 5L)
                                    .put("percent", 0.25)
                                    .put("label", "书签"),
                            ),
                        ),
                ),
            )
            .toString()
        val r = parseBackup(json)[0]
        assertEquals(1, r.toc.size)
        assertEquals("第一章", r.toc[0].title)
        assertEquals(10L, r.toc[0].charOffset)
        assertEquals(1, r.toc[0].level)
        assertEquals(1, r.bookmarks.size)
        assertEquals("书签", r.bookmarks[0].label)
        assertEquals(0.25f, r.bookmarks[0].percent, 1e-6f)
    }

    @Test
    fun `invalid format is rejected`() {
        val json = bookJson { put("format", "pdf") }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(json) }
    }

    @Test
    fun `toc ord is normalized and level and field lengths are clamped`() {
        val json = JSONObject()
            .put("version", 1)
            .put(
                "books", JSONArray().put(
                    JSONObject()
                        .put("title", "长".repeat(500))
                        .put("format", "TXT")
                        .put("lastCharOffset", Long.MAX_VALUE)
                        .put(
                            "toc", JSONArray()
                                .put(JSONObject().put("title", "A").put("ord", 7).put("level", 999))
                                .put(JSONObject().put("title", "B").put("ord", 7).put("level", -3)),
                        ),
                ),
            )
            .toString()
        val r = parseBackup(json)[0]
        assertEquals(300, r.title.length)
        assertEquals("txt", r.format)
        assertEquals(Int.MAX_VALUE.toLong(), r.lastCharOffset)
        assertEquals(listOf(0, 1), r.toc.map { it.ord })
        assertEquals(listOf(16, 0), r.toc.map { it.level })
    }

    @Test
    fun `excessive entry counts are rejected`() {
        val manyToc = JSONArray().apply {
            repeat(10_001) { put(JSONObject().put("title", "c").put("charOffset", 0)) }
        }
        val json = bookJson { put("toc", manyToc) }
        assertThrows(IllegalArgumentException::class.java) { parseBackup(json) }
    }
}