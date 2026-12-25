package io.github.johnwoo.starread.data.text

import io.github.johnwoo.starread.toc.TocEntryBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 生成出的目录条目(title + 全局字符偏移)。 */
data class GeneratedChapter(val title: String, val charOffset: Long)

/**
 * 智能目录生成:逐行喂 [TocEntryBuilder](规则都在 :toc 纯 JVM 模块),
 * 这里只做行切分与偏移记账。工作线程执行;进度按行采样回调。
 */
class TocGenerator @Inject constructor() {

    suspend fun generate(
        text: String,
        onProgress: ((Float) -> Unit)? = null,
    ): List<GeneratedChapter> = withContext(Dispatchers.IO) {
        val builder = TocEntryBuilder()
        var lineStart = 0
        var lineNo = 0
        val total = text.length
        while (lineStart <= total) {
            val nl = text.indexOf('\n', lineStart)
            val lineEnd = if (nl == -1) total else nl
            val line = text.substring(lineStart, lineEnd)
            builder.feed(line, lineStart.toLong())
            lineStart = lineEnd + 1
            lineNo++
            if (lineNo % 4096 == 0 && total > 0) {
                onProgress?.invoke(lineStart.toFloat() / total)
            }
            if (lineStart > total) break
        }
        onProgress?.invoke(1f)
        builder.entries.map { GeneratedChapter(it.title, it.charOffset) }
    }
}