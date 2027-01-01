package io.github.johnwoo.starread.pagination

/**
 * BlockLayout 缓存(改造方案 §2.6):键 = (bookRevision, blockId, textLayoutFingerprint)。
 *
 * 重放定位的性能关键:章首重放只做页面填充分配,段落行断点一律走缓存;
 * 只有块布局缺失或宽度/字体变化(textLayoutFingerprint 不匹配)才重新测量。
 *
 * 有界:容量满时按插入序淘汰最旧条目(调用方保证同章节连续访问的局部性;
 * 当前章优先策略由调度层负责,见改造方案 §4)。线程安全。
 */
class BlockLayoutCache(private val capacity: Int = 512) {

    init {
        require(capacity > 0)
    }

    private data class Key(val bookRevision: String, val blockId: BlockId, val textFingerprint: String)

    private val map = LinkedHashMap<Key, BlockLayout>()

    val size: Int get() = map.size

    /** 命中(且指纹一致)返回缓存布局;否则测量并写入。 */
    fun getOrMeasure(
        bookRevision: String,
        block: TextBlock,
        textConfig: TextLayoutConfig,
        measurer: LayoutMeasurer,
    ): BlockLayout {
        val key = Key(bookRevision, block.id, textConfig.fingerprint)
        map[key]?.let {
            // LRU:命中即移到队尾
            map.remove(key)
            map[key] = it
            return it
        }
        val layout = measurer.measureText(block, textConfig)
        require(layout.textLayoutFingerprint == textConfig.fingerprint) {
            "measurer returned stale fingerprint for ${block.id}"
        }
        map[key] = layout
        if (map.size > capacity) {
            val it = map.keys.iterator()
            val oldest = it.next()
            it.remove()
        }
        return layout
    }

    /** 清空(书籍关闭/内容版本变化)。 */
    fun clear() = map.clear()
}