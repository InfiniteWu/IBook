package io.github.johnwoo.starread.ui

/** 单次阅读时长格式化:"1 小时 3 分" / "3 分 12 秒" / "18 秒"。 */
fun formatSessionDuration(sec: Long): String {
    val h = sec / 3600
    val m = (sec % 3600) / 60
    val s = sec % 60
    return when {
        h > 0 -> "$h 小时 $m 分"
        m > 0 -> "$m 分 $s 秒"
        else -> "$s 秒"
    }
}
