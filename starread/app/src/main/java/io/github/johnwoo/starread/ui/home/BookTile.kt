package io.github.johnwoo.starread.ui.home

import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.johnwoo.starread.data.entity.Book
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max

/** 海报墙中封面的宽高比(宽:高),接近实体书封面比例 */
const val POSTER_RATIO = 0.70f

/**
 * 海报书架上的一本"书":圆角封面海报 + 书名。
 * - 封面占满整格(有封面用封面,无则占位图),小幅投影
 * - 左上格式角(黑底半透明.),右上状态勾(多选✓/失效!)
 * - 底部细进度线;书名一行收在海报下方
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun BookTile(
    book: Book,
    selected: Boolean,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val cover = rememberCover(book)
    val shape = RoundedCornerShape(12.dp)

    Column(
        modifier = Modifier.combinedClickable(onClick = onClick, onLongClick = onLongClick),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(POSTER_RATIO)
                .shadow(2.dp, shape, clip = true)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
                .then(
                    if (selected) {
                        Modifier.border(3.dp, MaterialTheme.colorScheme.primary, shape)
                    } else Modifier,
                ),
        ) {
            if (cover != null) {
                Image(
                    bitmap = cover,
                    contentDescription = book.title,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                // 无封面:按书 id 取色的首字海报占位
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(placeholderColor(book.id)),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = book.title.trim().firstOrNull { it.isLetterOrDigit() }?.toString() ?: "📖",
                        color = Color.White.copy(alpha = 0.92f),
                        fontSize = 40.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // 左上:格式角(TXT/EPUB)
            Text(
                text = book.format.uppercase(),
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50))
                    .padding(horizontal = 7.dp, vertical = 2.dp),
            )

            // 右上:状态角(多选 ✓ / 文件失效 !)
            when {
                selected -> StateDot("✓", MaterialTheme.colorScheme.primary)
                !book.uriValid -> StateDot("!", MaterialTheme.colorScheme.error)
            }

            // 底部:阅读进度细线
            if (book.progressPercent > 0f) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(Color.Black.copy(alpha = 0.25f)),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(book.progressPercent.coerceIn(0f, 1f))
                            .height(3.dp)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
        }

        // 书名
        Text(
            text = book.title,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 5.dp),
        )
    }
}

/** 封面右上角小圆点(状态标记)。 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.StateDot(
    text: String,
    background: Color,
) {
    Box(
        modifier = Modifier
            .align(Alignment.TopEnd)
            .padding(6.dp)
            .size(20.dp)
            .background(background, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
    }
}

/** 封面位图:磁盘路径 → 降采样(长边 ≤480px)解码;路径为空返回 null。 */
@Composable
internal fun rememberCover(book: Book): ImageBitmap? {
    val path = book.coverPath
    val state = produceState<ImageBitmap?>(initialValue = null, key1 = path) {
        value = path?.let { p ->
            withContext(Dispatchers.IO) {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(p, bounds)
                var sample = 1
                while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 480) sample *= 2
                BitmapFactory.decodeFile(p, BitmapFactory.Options().apply { inSampleSize = sample })
                    ?.asImageBitmap()
            }
        }
    }
    return state.value
}

/** 无封面占位海报底色:按 id 确定性取色(低饱和、深浅主题通用)。 */
private val placeholderPalette = listOf(
    Color(0xFF64748B), // 蓝灰
    Color(0xFF7C6BAF), // 紫
    Color(0xFF4F7CAC), // 青蓝
    Color(0xFF8A9A5B), // 橄榄
    Color(0xFFB0713A), // 赭
    Color(0xFFA0526B), // 玫
)

internal fun placeholderColor(id: Long): Color =
    placeholderPalette[((id % placeholderPalette.size) + placeholderPalette.size).toInt() % placeholderPalette.size]

/** 封面位图:磁盘路径 → 降采样(长边 ≤480px)解码;路径为空返回 null。 */