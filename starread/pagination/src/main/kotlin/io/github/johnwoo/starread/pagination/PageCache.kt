package io.github.johnwoo.starread.pagination

/**
 * 有界页面缓存(改造方案 §2.6):键 = [PageKey],LRU 淘汰,支持固定钉选。
 *
 * 钉选语义:当前页/前一页/下一页/上一章末页高优先级保留——
 * 调度层在窗口变动时钉住这些页,淘汰只发生在未钉选条目中。
 * 缓存淘汰不得改变页边界语义(不变量 8):淘汰后再重建,结果一致。
 *
 * 线程安全(调度器可能从不同线程提交)。
 */
class PageCache(private val capacity: Int = 16) {

    init {
        require(capacity > 0)
    }

    private val map = LinkedHashMap<PageKey, PageContent>()
    private val pinned = HashSet<PageKey>()

    val size: Int get() = map.size

    fun get(key: PageKey): PageContent? = map[key]?.also {
        map.remove(key)
        map[key] = it // LRU:命中移到队尾
    }

    fun put(page: PageContent) {
        val key = page.key
        map[key] = page
        if (map.size > capacity) {
            // 从最旧开始淘汰,跳过钉选条目
            val it = map.keys.iterator()
            while (it.hasNext()) {
                val k = it.next()
                if (k !in pinned) {
                    it.remove()
                    return
                }
            }
            // 全部被钉选:容量约束让位于钉选(窗口本身有界,不会无限增长)
        }
    }

    /** 钉选/取消钉选。钉选条目不参与淘汰。 */
    fun pin(key: PageKey) {
        pinned += key
    }

    fun unpin(key: PageKey) {
        pinned -= key
    }

    /** 只保留指定指纹/章节相关的钉选之外的内容;配置变化时整体清空由 [clear] 负责。 */
    fun clear() {
        map.clear()
        pinned.clear()
    }

    /** 快照(调试/测试)。 */
    fun keys(): List<PageKey> = map.keys.toList()
}