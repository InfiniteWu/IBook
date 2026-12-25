package io.github.johnwoo.starread.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.support.v4.media.session.MediaSessionCompat
import androidx.media.session.MediaButtonReceiver

/**
 * 耳机线控桥:阅读页打开时持有活跃 [MediaSessionCompat],
 * 系统 MediaButton 广播经 [StarReadMediaButtonReceiver] 转发到会话回调。
 * 原 iBook 的 MediaButtonReceiver 的现代替身(DEVELOPMENT_PLAN M4)。
 */
object MediaButtonHolder {
    @Volatile
    var session: MediaSessionCompat? = null
}

class StarReadMediaButtonReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        MediaButtonHolder.session?.let { MediaButtonReceiver.handleIntent(it, intent) }
    }
}