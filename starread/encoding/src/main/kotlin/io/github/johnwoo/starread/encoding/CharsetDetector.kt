package io.github.johnwoo.starread.encoding

/**
 * 编码探测规则链(docs/DEVELOPMENT_PLAN.md M1):
 *
 * 1. BOM:UTF-8 / UTF-16LE / UTF-16BE(最高置信)
 * 2. UTF-8 结构校验:对采样区UFFD严格解码;全通过且含非 ASCII → 高置信 UTF-8;纯 ASCII → UTF-8(无害)
 * 3. 采样试解码 GB18030:严格模式(REPORT)全通过 → GB18030
 * 4. 无 BOM UTF-16 启发式:采样区 null 字节呈规律间隔 → UTF-16LE(中文 TXT 场景 LE 远多于 BE)
 * 5. 兜底:替换模式解码不抛异常,结论 UTF-8(replacement)
 *
 * 纯 JVM:仅用 java.nio.charset,单测可直接断言字节流。
 */
object CharsetDetector {

    const val DEFAULT_SAMPLE_BYTES = 64 * 1024

    data class Result(
        val charset: Charset0,
        val confidence: Confidence,
        val decodedSample: String,
    )

    enum class Confidence { BOM, HIGH, MEDIUM, LOW }

    /** 与 java.nio.charset.Charset 解耦的轻量枚举,便于测试与 UI 展示。 */
    enum class Charset0 { UTF8, GB18030, UTF16LE, UTF16BE }

    /** 用探测结论解码全文(自动跳过 BOM);GB18030 用替换模式兜底生僻字。 */
    fun decodeFull(result: Result, bytes: ByteArray): String {
        val (cs, skip) = streamingCharset(result, bytes)
        // 偏移构造,免整份 copyOfRange(大文件省一份字节数组拷贝)
        return String(bytes, skip, bytes.size - skip, cs)
    }

    /**
     * 流式加载辅助:按探测结论给出应当使用的 java.nio Charset 与
     * 需要跳过的 BOM 字节数(调用方从解码源里跳过,禁止 U+FEFF 进入正文)。
     * 与 [decodeFull] 的取 Charset 逻辑同源。
     */
    fun streamingCharset(result: Result, head: ByteArray): Pair<java.nio.charset.Charset, Int> {
        val (name, skip) = when (result.charset) {
            Charset0.UTF8 -> "UTF-8" to if (hasUtf8Bom(head)) 3 else 0
            Charset0.GB18030 -> "GB18030" to 0
            Charset0.UTF16LE -> "UTF-16LE" to if (hasLeBom(head)) 2 else 0
            Charset0.UTF16BE -> "UTF-16BE" to if (hasBeBom(head)) 2 else 0
        }
        return java.nio.charset.Charset.forName(name) to skip
    }

    private fun hasUtf8Bom(b: ByteArray) =
        b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()

    private fun hasLeBom(b: ByteArray) =
        b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()

    private fun hasBeBom(b: ByteArray) =
        b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()

    fun detect(bytes: ByteArray, sampleSize: Int = DEFAULT_SAMPLE_BYTES): Result {
        val sample = if (bytes.size <= sampleSize) bytes else bytes.copyOfRange(0, sampleSize)

        // 1) BOM
        if (sample.size >= 3 && sample[0] == 0xEF.toByte() && sample[1] == 0xBB.toByte() && sample[2] == 0xBF.toByte()) {
            return Result(Charset0.UTF8, Confidence.BOM, decodeSample(sample, 3, "UTF-8"))
        }
        if (sample.size >= 2 && sample[0] == 0xFF.toByte() && sample[1] == 0xFE.toByte()) {
            return Result(Charset0.UTF16LE, Confidence.BOM, decodeSample(sample, 2, "UTF-16LE"))
        }
        if (sample.size >= 2 && sample[0] == 0xFE.toByte() && sample[1] == 0xFF.toByte()) {
            return Result(Charset0.UTF16BE, Confidence.BOM, decodeSample(sample, 2, "UTF-16BE"))
        }

        // 2) UTF-8 结构校验(严格模式;采样窗被截断时容忍尾部半个多字节字符;
        //    文件完整(< sampleSize)时尾部残缺即真损坏,不允许裁剪放行)
        val truncated = bytes.size > sampleSize
        val utf8 = tryDecodeTolerant(sample, "UTF-8", truncated)
        if (utf8 != null) {
            val hasNonAscii = utf8.any { it.code > 0x7F }
            return Result(
                Charset0.UTF8,
                if (hasNonAscii) Confidence.HIGH else Confidence.MEDIUM,
                utf8,
            )
        }

        // 3) 无 BOM UTF-16 试探(先于 GB18030:UTF-16 字节流常被 GB 误解码吞掉)
        tryUtf16(sample)?.let { cs ->
            return Result(cs, Confidence.LOW, "")
        }

        // 4) GB18030 严格试解码(同样容忍采样窗尾截断)
        val gb = tryDecodeTolerant(sample, "GB18030", truncated)
        if (gb != null) {
            return Result(Charset0.GB18030, Confidence.HIGH, gb)
        }

        // 5) 兜底
        return Result(Charset0.UTF8, Confidence.LOW, String(sample, java.nio.charset.Charset.forName("UTF-8")))
    }

    /**
     * 严格试解码;若采样窗口恰好多字节字符拦腰截断(尾部 1~3 个残缺字节),
     * 逐步裁掉尾部重试。只可能救"结尾截断",流中段的非法字节不受影响。
     * [truncated] = 采样窗确实是文件前缀(文件更长);整文件 ≤ 采样窗时
     * 结尾残缺说明文件本身损坏,不容忍。
     */
    private fun tryDecodeTolerant(bytes: ByteArray, charset: String, truncated: Boolean): String? {
        val maxTrim = if (truncated) 3 else 0
        for (trim in 0..maxTrim) {
            val len = bytes.size - trim
            if (len <= 0) break
            val r = tryDecode(bytes, len, charset)
            if (r != null) return r
        }
        return null
    }

    private fun tryDecode(bytes: ByteArray, len: Int, charset: String): String? {
        val cs = java.nio.charset.Charset.forName(charset)
        val decoder = cs.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
        return try {
            decoder.decode(java.nio.ByteBuffer.wrap(bytes, 0, len)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            null
        }
    }

    private fun decodeSample(bytes: ByteArray, skip: Int, charset: String): String {
        return String(bytes, skip, bytes.size - skip, java.nio.charset.Charset.forName(charset))
    }

    /**
     * 无 BOM UTF-16 试探:按 LE/BE 严格解码,若结果几乎全部落在
     * 「ASCII / 中文 / 中文标点 / 全角」区间则命中。置信度 LOW(UI 应允许手动纠正)。
     * 纯 ASCII 走不到这里(UTF-8 步骤已消化)。
     */
    private fun tryUtf16(sample: ByteArray): Charset0? {
        val even = if (sample.size % 2 == 0) sample else sample.copyOf(sample.size - 1)
        if (even.size < 32) return null
        for ((name, csName) in listOf(
            Charset0.UTF16LE to "UTF-16LE",
            Charset0.UTF16BE to "UTF-16BE",
        )) {
            val text = tryDecode(even, even.size, csName) ?: continue
            if (isPlausibleCjkText(text)) return name
        }
        return null
    }

    private fun isPlausibleCjkText(text: String): Boolean {
        if (text.isEmpty()) return false
        var plausible = 0
        for (ch in text) {
            val ok = ch.code < 0x100 || // ASCII / 拉丁
                ch.code in 0x3000..0x303F || // 中文标点
                ch.code in 0x4E00..0x9FFF || // CJK 基本区
                ch.code in 0xFF00..0xFFEF || // 全角
                ch.code in 0x2000..0x206F // 通用标点
            if (ok) plausible++
        }
        return plausible * 100 / text.length >= 98
    }
}