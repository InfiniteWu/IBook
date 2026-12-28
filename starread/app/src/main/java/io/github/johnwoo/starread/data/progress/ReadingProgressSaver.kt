package io.github.johnwoo.starread.data.progress

import io.github.johnwoo.starread.data.db.BookDao
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 阅读进度落库协调器(Application 级所有权,替代 ViewModel 的独立 cleanupScope)。
 *
 * 契约:
 * - 连续翻页按 [THROTTLE_MS] 节流;目录/书签跳转、退到后台、离页强制立即保存;
 * - 同一本书只保留最新待写位置,由 Mutex 串行落库,杜绝旧偏移覆盖新偏移;
 * - 生命周期长于 ReaderViewModel,onCleared() 后的最终保存也能执行完毕。
 */
@Singleton
class ReadingProgressSaver @Inject constructor(
    private val bookDao: BookDao,
) {
    private data class Position(val charOffset: Long, val percent: Float)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val writeLock = Mutex()
    private val pending = ConcurrentHashMap<Long, Position>()
    private var lastAcceptedAt = 0L

    /** [force] = true 时忽略节流,用于跳转/后台/退出等关键操作。 */
    fun save(bookId: Long, charOffset: Int, percent: Float, force: Boolean = false) {
        if (bookId <= 0) return
        val now = System.currentTimeMillis()
        if (!force && now - lastAcceptedAt < THROTTLE_MS) return
        lastAcceptedAt = now
        pending[bookId] = Position(charOffset.toLong(), percent)
        scope.launch {
            writeLock.withLock {
                val p = pending.remove(bookId) ?: return@withLock
                runCatching { bookDao.updateProgress(bookId, p.charOffset, p.percent) }
            }
        }
    }

    internal companion object {
        const val THROTTLE_MS = 1_500L
    }
}
