package io.github.johnwoo.starread.data.text

/**
 * 书本正文 content 的统一门面。
 *
 * 现状只有一个退化实现([SingleChunkTextContent],整份 String);接口存在的意义
 * 是为未来「分片加载」预留演进位——届时调用方无需感知,只见 CharSequence。
 *
 * 坐标契约(钉死):TOC/书签/进度/分页全链路使用**全局 char offset**(Int),
 * 不因分片改变;[locate] 仅为分片实现内部换算预留,当前无人消费。
 * 分片设计按「永不真做」心态维护:接口不展开、不实现第二态。
 */
interface TextContent : CharSequence {

    val chunkCount: Int

    fun chunk(i: Int): CharSequence

    /** 全局 offset → (chunk, chunk 内 offset)。分片实现内部用。 */
    fun locate(offset: Int): Pair<Int, Int>
}

/** 整份 String 的退化实现:chunkCount=1,locate 恒 (0, offset)。 */
class SingleChunkTextContent(private val text: String) : TextContent {

    override val length: Int get() = text.length

    override fun get(index: Int): Char = text[index]

    override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
        text.subSequence(startIndex, endIndex)

    override fun toString(): String = text

    override val chunkCount: Int get() = 1

    override fun chunk(i: Int): CharSequence {
        require(i == 0) { "chunkCount=1,只存在 chunk 0" }
        return text
    }

    override fun locate(offset: Int): Pair<Int, Int> = 0 to offset
}