package io.github.johnwoo.starread

import androidx.activity.ComponentActivity

/** 仅 debug 构建存在的 Compose 仪器测试宿主 Activity(打包在主 APK,供 androidTest 启动)。 */
class TestComposeActivity : ComponentActivity()
