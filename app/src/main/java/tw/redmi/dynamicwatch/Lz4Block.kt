package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 標準 LZ4 block 格式（不含 frame 標頭）的壓縮與解壓縮。
 *
 * 壓縮採用簡單的雜湊表貪婪比對，輸出任何相容的 LZ4 解碼器都能還原。
 * 遵守 LZ4 block 規則：最後 5 bytes 一定是字面量，最後一個比對
 * 必須在資料結尾前 12 bytes 以前開始。
 */
internal object Lz4Block {

    private const val MIN_MATCH = 4
    private const val LAST_LITERALS = 5
    private const val MF_LIMIT = 12
    private const val MAX_OFFSET = 65535
    private const val HASH_BITS = 16

    fun compress(src: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(src.size / 2 + 16)
        val n = src.size

        if (n < MF_LIMIT + 1) {
            writeSequence(out, src, 0, n, 0, 0)
            return out.toByteArray()
        }

        val table = IntArray(1 shl HASH_BITS) { -1 }
        val matchLimit = n - LAST_LITERALS
        val searchLimit = n - MF_LIMIT
        var anchor = 0
        var i = 0

        while (i < searchLimit) {
            val h = hash(read32(src, i))
            val candidate = table[h]
            table[h] = i

            if (
                candidate >= 0 &&
                i - candidate <= MAX_OFFSET &&
                read32(src, candidate) == read32(src, i)
            ) {
                var matchLen = MIN_MATCH
                while (
                    i + matchLen < matchLimit &&
                    src[candidate + matchLen] == src[i + matchLen]
                ) {
                    matchLen++
                }

                writeSequence(
                    out, src, anchor, i - anchor,
                    i - candidate, matchLen
                )

                // 讓比對中間的位置也進雜湊表，提高之後的命中率。
                val end = i + matchLen
                var p = i + 1
                while (p < end && p < searchLimit) {
                    table[hash(read32(src, p))] = p
                    p += 2
                }

                i = end
                anchor = i
            } else {
                i++
            }
        }

        writeSequence(out, src, anchor, n - anchor, 0, 0)
        return out.toByteArray()
    }

    fun decompress(src: ByteArray, expectedSize: Int): ByteArray {
        val dst = ByteArray(expectedSize)
        var ip = 0
        var op = 0

        while (ip < src.size) {
            val token = src[ip++].toInt() and 0xFF

            var literalLen = token ushr 4
            if (literalLen == 15) {
                while (true) {
                    if (ip >= src.size) throw IOException("LZ4 字面量長度不完整")
                    val b = src[ip++].toInt() and 0xFF
                    literalLen += b
                    if (b != 255) break
                }
            }

            if (ip + literalLen > src.size || op + literalLen > dst.size) {
                throw IOException("LZ4 字面量超出範圍")
            }
            System.arraycopy(src, ip, dst, op, literalLen)
            ip += literalLen
            op += literalLen

            if (ip >= src.size) break

            if (ip + 2 > src.size) throw IOException("LZ4 offset 不完整")
            val offset = (src[ip].toInt() and 0xFF) or
                ((src[ip + 1].toInt() and 0xFF) shl 8)
            ip += 2
            if (offset == 0 || offset > op) throw IOException("LZ4 offset 錯誤")

            var matchLen = (token and 0x0F) + MIN_MATCH
            if ((token and 0x0F) == 15) {
                while (true) {
                    if (ip >= src.size) throw IOException("LZ4 比對長度不完整")
                    val b = src[ip++].toInt() and 0xFF
                    matchLen += b
                    if (b != 255) break
                }
            }

            if (op + matchLen > dst.size) throw IOException("LZ4 比對超出範圍")
            var from = op - offset
            repeat(matchLen) {
                dst[op++] = dst[from++]
            }
        }

        if (op != expectedSize) {
            throw IOException("LZ4 解壓長度 $op，預期 $expectedSize")
        }
        return dst
    }

    private fun writeSequence(
        out: ByteArrayOutputStream,
        src: ByteArray,
        literalStart: Int,
        literalLen: Int,
        offset: Int,
        matchLen: Int
    ) {
        val litToken = minOf(literalLen, 15)
        val matchCode = if (matchLen == 0) 0 else matchLen - MIN_MATCH
        val matchToken = minOf(matchCode, 15)

        out.write((litToken shl 4) or matchToken)
        if (literalLen >= 15) writeLength(out, literalLen - 15)
        out.write(src, literalStart, literalLen)

        if (matchLen == 0) return

        out.write(offset and 0xFF)
        out.write((offset ushr 8) and 0xFF)
        if (matchCode >= 15) writeLength(out, matchCode - 15)
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        var remaining = length
        while (remaining >= 255) {
            out.write(255)
            remaining -= 255
        }
        out.write(remaining)
    }

    private fun read32(data: ByteArray, i: Int): Int =
        (data[i].toInt() and 0xFF) or
            ((data[i + 1].toInt() and 0xFF) shl 8) or
            ((data[i + 2].toInt() and 0xFF) shl 16) or
            ((data[i + 3].toInt() and 0xFF) shl 24)

    private fun hash(value: Int): Int =
        (value * -1640531535) ushr (32 - HASH_BITS)
}
