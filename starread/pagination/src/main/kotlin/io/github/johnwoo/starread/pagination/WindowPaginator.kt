package io.github.johnwoo.starread.pagination

/**
 * 固定测量窗口分页(无目录/超长章的回退路径,DEVELOPMENT_PLAN v2.1 M1)。
 *
 * 以 PageSpec.charsPerPage 惰性切块:第 n 页 = [n*charsPerPage, min((n+1)*charsPerPage, len))。
 * 不全文预测量、不驻留全部页面 —— 内存 O(1),进度条可直接换算页码。
 *
 * 章界存在时不用本类(走 ChapterPaginator);两者由 PgMode 选择器裁决。
 */
class WindowPaginator(
    private val textLength: Int,
    private val pageSpec: PageSpec,
) {
    init {
        require(pageSpec.charsPerPage > 0)
    }

    val pageCount: Int get() = (textLength + pageSpec.charsPerPage - 1) / pageSpec.charsPerPage

    fun pageRange(page: Int): IntRange {
        require(page in 0 until pageCount) { "page $page out of 0 until $pageCount" }
        val start = page * pageSpec.charsPerPage
        val end = minOf(start + pageSpec.charsPerPage, textLength)
        return start until end
    }

    fun pageOf(offset: Int): Int {
        // 越界钳制到最后一个字符,避免 textLength 整除时溢出到 pageCount
        val clamped = offset.coerceIn(0, (textLength - 1).coerceAtLeast(0))
        return clamped / pageSpec.charsPerPage
    }

    fun offsetOf(percent: Double): Int =
        (percent.coerceIn(0.0, 1.0) * textLength).toInt()
}