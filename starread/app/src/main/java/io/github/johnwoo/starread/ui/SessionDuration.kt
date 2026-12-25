package io.github.johnwoo.starread.ui

/**
 * 阅读时长展示格式化:只精确到分,不足一分钟按一分钟算(向上取整)。
 * 超过一小时进位为「N 时 M 分」。
 */
fun formatSessionDuration(sec: Long): String {
    val totalMin = ((sec + 59) / 60).coerceAtLeast(1)
    val h = totalMin / 60
    val m = totalMin % 60
    return when {
        h > 0 && m > 0 -> "$h 时 $m 分"
        h > 0 -> "$h 时"
        else -> "$m 分"
    }
}