package io.github.johnwoo.starread.encoding

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * 流式解码 + 换行归一化:onChar 收到归一化后的字符(输出流只含 \n,
 * \r\n 与孤立 \r 一律归一为 \n)。
 *
 * 用途:[TextLoader] 单遍加载——解码/归一化一条流水线,不产生整份中间副本。
 *
 * 实现契约(评审钉死 + 实测定坑,改动前务必读完):
 * - **CharsetDecoder.decode(in,out,eof) 每次调用都会 reset() 内部状态**,
 *   跨调用不保留半截多字节字符;残缺序列表现为「输入未被消费」,
 *   必须由调用方把未消费尾巴(carry)搬到下一块头部拼接后再次 decode。
 *   (InputStreamReader 之所以没这问题,是因为它走内部的 decodeLoop 而非公开 decode。)
 * - **REPLACE 模式对齐旧实现**:`String(bytes, charset)` 对非法字节以 U+FFFD
 *   替换而不抛;流式版必须同样 onMalformedInput/onUnmappableCharacter(REPLACE),
 *   否则同一文件新旧实现行为分叉。EOF 处的残缺序列由 decoder 以替换符收尾。
 * - charBuf 与 byteBuf 等容:UTF-8 下 chars ≤ bytes、UTF-16 下 = bytes/2,
 *   decode 永不 OVERFLOW;保留防御断言,不写恢复分支。
 * - read() 直接写底层数组,**ByteBuffer 的 position 必须手动推进**;
 *   SAF 流不保证单次填满,按「读满或 EOF」循环。
 * - 跨块 \r\n 状态(lastWasCR)在循环间持有,块边界劈开的 \r\n 不丢字符。
 * - BOM 不在本层处理(调用方用 CharsetDetector 结论跳过字节)。
 */
object StreamingTextDecoder {

    /** 块大小:32KB 是 syscall 与缓冲的甜点区。 */
    const val BLOCK_SIZE = 32 * 1024

    /** carry 上限:最大字符编码 4 字节 → 残缺尾巴至多 3 字节,留 8 富余。 */
    private const val MAX_CARRY = 8

    fun readNormalized(
        input: InputStream,
        charset: Charset,
        onChar: (Char) -> Unit,
    ) {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        val byteBuf = ByteBuffer.allocate(BLOCK_SIZE)
        val charBuf = CharBuffer.allocate(BLOCK_SIZE)
        var carryLen = 0 // 上一块未消费的残缺尾巴,已置于数组头部
        var eof = false
        var lastWasCR = false
        while (true) {
            byteBuf.clear()
            if (carryLen > 0) byteBuf.position(carryLen)
            // 填块:读满或 EOF
            while (byteBuf.hasRemaining()) {
                val n = input.read(byteBuf.array(), byteBuf.position(), byteBuf.remaining())
                when {
                    n < 0 -> { eof = true; break }
                    n > 0 -> byteBuf.position(byteBuf.position() + n)
                    else -> break // len>0 时规范上不应返回 0;防御性跳出
                }
            }
            val dataLen = byteBuf.position()
            if (dataLen == 0 && carryLen == 0) break // 空流
            byteBuf.limit(dataLen)
            byteBuf.position(0)
            // 解码:消费到「输入耗尽」或「遇残缺尾巴/输出满」为止
            while (byteBuf.hasRemaining()) {
                val r = decoder.decode(byteBuf, charBuf, eof)
                charBuf.flip()
                while (charBuf.hasRemaining()) {
                    val c = charBuf.get()
                    if (lastWasCR) {
                        lastWasCR = false
                        if (c == '\n') continue // 吞掉 \r\n 的 \n
                    }
                    if (c == '\r') {
                        lastWasCR = true
                        onChar('\n')
                    } else {
                        onChar(c)
                    }
                }
                charBuf.clear()
                check(!r.isOverflow) { "charBuf 容量不足:违反与 byteBuf 等容不变量" }
                if (r.isError) r.throwException()
                if (r.isUnderflow && !byteBuf.hasRemaining()) break
                if (r.isUnderflow) break // 残缺尾巴:留给 carry(EOF 时 decoder 已代flush为替换符,理论上不会到这)
            }
            // 未消费尾巴前移,作为下一轮的 carry
            carryLen = byteBuf.limit() - byteBuf.position()
            if (carryLen > 0) {
                check(carryLen <= MAX_CARRY) { "异常:残缺尾巴 $carryLen 字节超过编码上限" }
                System.arraycopy(byteBuf.array(), byteBuf.position(), byteBuf.array(), 0, carryLen)
            }
            if (eof) break
        }
    }

    /** 便捷形态:解码并累积为完整 String(调用方自负内存账)。 */
    fun decodeToString(input: InputStream, charset: Charset): String {
        val sb = StringBuilder()
        readNormalized(input, charset) { sb.append(it) }
        return sb.toString()
    }
}