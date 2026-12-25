package io.github.johnwoo.starread.ui.reader

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 行内位图尺寸上限(px):够窄屏 1:1,再大只浪费解码内存。 */
private const val MAX_DECODE_PX = 1440

/**
 * EPUB 行内插图:后台采样解码 → Compose Image;
 * 路径缺失/解码失败退化为占位文字。
 */
@Composable
fun EpubImage(path: String, modifier: Modifier = Modifier) {
    var bitmap by remember(path) { mutableStateOf<android.graphics.Bitmap?>(null) }
    val missing = path.startsWith("missing:")

    LaunchedEffect(path) {
        bitmap = null
        if (missing) return@LaunchedEffect
        bitmap = withContext(Dispatchers.IO) {
            // 先探尺寸再采样,避免巨图 OOM
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > MAX_DECODE_PX) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            runCatching { BitmapFactory.decodeFile(path, opts) }.getOrNull()
        }
    }

    val bmp = bitmap
    when {
        bmp != null -> Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = null,
            modifier = modifier.fillMaxWidth(),
            contentScale = ContentScale.Fit,
        )
        missing -> Text(
            "〔插图缺失〕",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.outline,
            modifier = modifier.fillMaxWidth(),
        )
        else -> Spacer(Modifier.height(24.dp)) // 解码中,占位防跳页
    }
}