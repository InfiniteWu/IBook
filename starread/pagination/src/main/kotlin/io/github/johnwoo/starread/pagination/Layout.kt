package io.github.johnwoo.starread.pagination

/**
 * 排版测量抽象(依赖倒置):`:pagination` 定义接口与规则,
 * App 提供 Compose 实现。分页核心禁止依赖 Android 字体 API。
 *
 * 指纹拆分(强制,见改造方案 §11.1):
 * - [TextLayoutConfig.fingerprint]:决定**换行位置**的参数(宽度/字体/字号/字重/字距/行高倍率/fontScale)。
 *   段落 BlockLayout 缓存以其为键的一部分;变化即换行断点失效。
 * - [PageLayoutConfig.fingerprint]:决定**页面分配**的参数(可用高度/边距/段间距/底部安全边距/算法版本)。
 *   仅高度变化时 BlockLayout 可复用,只重算页面分配。
 */

/** 文本排版配置(与渲染引擎无关的语义描述)。 */
data class TextLayoutConfig(
    /** 可用文本宽度(px)。 */
    val widthPx: Float,
    /** 正文字号(sp;渲染与测量共用 ReaderTextStyle.body 换算)。 */
    val fontSizeSp: Float,
    /** 行距倍率。 */
    val lineHeightMultiplier: Float,
    /** textLayoutFingerprint:决定换行位置的全部参数指纹。 */
    val fingerprint: String,
)

/** 页面排版配置。 */
data class PageLayoutConfig(
    /** 可用页面宽度(px,与 text.widthPx 同源)。 */
    val widthPx: Float,
    /** 可用页面高度预算(px)。 */
    val heightPx: Float,
    /** textLayoutFingerprint 同源副本(便于整包传递)。 */
    val text: TextLayoutConfig,
    /** pageLayoutFingerprint:决定页面分配的参数指纹。 */
    val fingerprint: String,
    /** 段落间距(px,同页相邻块之间;0 = 间距全部来自文本自身换行)。 */
    val paragraphSpacingPx: Float = 0f,
    /** 底部安全边距(px):行底必须 ≤ heightPx - bottomGuardPx 才收进本页(防压线截行,沿用 PageCut.BOTTOM_GUARD_PX=4f)。 */
    val bottomGuardPx: Float = 4f,
    /** 图片上下留白(px,每侧):分页预留与渲染 padding 必须同值,保证几何一致。 */
    val imagePaddingPx: Float = 0f,
) {
    /** 单页行底上限:行底坐标必须 ≤ 该值。 */
    val lineLimit: Float get() = heightPx - bottomGuardPx

    init {
        require(widthPx > 0f) { "widthPx must be > 0" }
        require(heightPx > 0f) { "heightPx must be > 0" }
    }
}

/**
 * 一行几何。偏移为**块内** UTF-16 偏移;top/bottom 相对块顶(px)。
 *
 * 行区间 [startOffset, endOffset) 恰好平铺块文本(相邻行首尾相接,末行止于文本末尾),
 * 分页按行切分时内容不丢不重;渲染侧对页内文本切片重排时,
 * 因切片起点必为行边界,贪心重排结果与测量逐行一致。
 */
data class LineLayout(
    val startOffset: Int,
    val endOffset: Int,
    val top: Float,
    val bottom: Float,
)

/**
 * 段落预排版结果:只依赖块文本 + [TextLayoutConfig](宽度/字体),与页高无关,
 * 可跨页、跨重放复用。重放定位必须走缓存,不得重复测量(改造方案 §11.2)。
 */
data class BlockLayout(
    val blockId: BlockId,
    val textLayoutFingerprint: String,
    val lines: List<LineLayout>,
    val totalHeight: Float,
)

/** 图片显示矩形(px)。几何在分页前确定,像素异步到达不得改变它。 */
data class ImageRect(val widthPx: Float, val heightPx: Float)

/**
 * 布局测量器。实现必须:
 * - 确定性:同 (块文本, 配置) 多次测量结果一致;
 * - 有界、可取消:长文本测量不得无限期阻塞(调用方在后台线程执行);
 * - 几何权威:行几何以排版引擎的 TextLayoutResult 为准,不得用「行数 × 配置行高」折算。
 */
interface LayoutMeasurer {

    /** 测量一个文本块在给定宽度/字体配置下的全部行几何。 */
    fun measureText(block: TextBlock, config: TextLayoutConfig): BlockLayout

    /**
     * 计算图片显示尺寸(只用元数据/固有尺寸,不解码像素)。
     * 规则(实现约定,分页与渲染共用):
     * - 固有尺寸已知:按可用宽度等比缩放;高度超出整页可用高度时等比缩放到整页内;
     * - 固有尺寸未知:确定性回退(宽 = 可用宽度,高 = 宽 × 3/4);
     * - 返回的矩形不含 [PageLayoutConfig.imagePaddingPx](留白由分页器另行预留)。
     */
    fun measureImage(block: ImageBlock, config: PageLayoutConfig): ImageRect
}