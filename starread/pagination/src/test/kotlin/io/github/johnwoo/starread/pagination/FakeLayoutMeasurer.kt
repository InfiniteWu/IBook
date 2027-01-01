package io.github.johnwoo.starread.pagination

/**
 * 测试用假测量器(纯逻辑,无 Compose):
 * - 行按「宽度 charsPerLine 或 '\n'」切分,行区间恰好平铺块文本(与真实实现契约一致);
 * - 每行高度恒定 [lineHeightPx];
 * - 图片:已知固有尺寸按宽等比、超高缩放到页内;未知尺寸回退 宽×3/4。
 * 记录 measureCount 用于验证缓存复用(重放不得重复测量)。
 */
class FakeLayoutMeasurer(
    private val charsPerLine: Int = 10,
    private val lineHeightPx: Float = 20f,
) : LayoutMeasurer {

    var measureCount = 0
        private set

    init {
        require(charsPerLine > 0)
        require(lineHeightPx > 0f)
    }

    override fun measureText(block: TextBlock, config: TextLayoutConfig): BlockLayout {
        measureCount++
        require(config.widthPx > 0f)
        // 与 ComposeLayoutMeasurer 同口径:剔除块尾换行(段落分隔是虚拟占位,视觉空间由
        // paragraphSpacingPx 承担),BlockLayout 高度 = 片段实际渲染高度,避免幻影行过度预留。
        val text = block.text.trimEnd('\n')
        if (text.isEmpty()) {
            return BlockLayout(block.id, config.fingerprint, emptyList(), 0f)
        }
        val lines = mutableListOf<LineLayout>()
        var y = 0f
        var i = 0
        while (i < text.length) {
            // 行终止:遇 '\n'(含入本行)或行宽满
            var end = minOf(i + charsPerLine, text.length)
            val nl = text.indexOf('\n', i)
            if (nl in i until end) end = nl + 1
            lines += LineLayout(startOffset = i, endOffset = end, top = y, bottom = y + lineHeightPx)
            y += lineHeightPx
            i = end
        }
        return BlockLayout(
            blockId = block.id,
            textLayoutFingerprint = config.fingerprint,
            lines = lines,
            totalHeight = y,
        )
    }

    override fun measureImage(block: ImageBlock, config: PageLayoutConfig): ImageRect {
        val w = config.widthPx
        val maxH = (config.heightPx - 2f * config.imagePaddingPx).coerceAtLeast(1f)
        val iw = block.intrinsicWidth
        val ih = block.intrinsicHeight
        if (iw != null && ih != null && iw > 0 && ih > 0) {
            var h = w * ih.toFloat() / iw.toFloat()
            var width = w
            if (h > maxH) {
                h = maxH
                width = h * iw.toFloat() / ih.toFloat()
            }
            return ImageRect(width, h)
        }
        // 确定性回退:宽 × 3/4
        return ImageRect(w, (w * 0.75f).coerceAtMost(maxH))
    }
}