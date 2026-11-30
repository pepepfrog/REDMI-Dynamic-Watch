
package tw.redmi.dynamicwatch

import android.graphics.Bitmap

internal object WatchfaceFileAnalyzer {

    private const val MAX_FILE_SIZE = 64L * 1024L * 1024L
    private const val V2_HEADER_SIZE = 0x80
    private const val PREVIEW_HEADER_SIZE = 12
    private const val RAW_HEADER_LENGTH = 128
    private const val RAW_TAIL_LENGTH = 64
    private const val RAW_MIDDLE_LENGTH = 64

    const val RAW_WIDTH = 410
    const val RAW_HEIGHT = 502
    private const val RAW_BYTES_PER_PIXEL = 2
    private const val RAW_RGB565_SIZE =
        RAW_WIDTH * RAW_HEIGHT * RAW_BYTES_PER_PIXEL

    data class Report(
        val recognized: Boolean,
        val format: String,
        val fileSize: Long,
        val watchfaceId: String?,
        val name: String?,
        val previewWidth: Int?,
        val previewHeight: Int?,
        val previewOffset: Long?,
        val previewDataSize: Long?,
        val compatibility: String,
        val notes: List<String>,
        val headerHex: String,
        val tailHex: String,
        val headerAscii: String
    )

    private data class PreviewInfo(
        val offset: Long,
        val width: Int,
        val height: Int,
        val dataSize: Long
    )

    fun analyze(data: ByteArray): Report {
        if (data.isEmpty()) return invalid(data, "檔案是空的。")
        if (data.size > MAX_FILE_SIZE) {
            return invalid(data, "檔案超過 64 MB 分析上限。")
        }
        if (data.size < 8) {
            return invalid(data, "檔案太小，沒有足夠的標頭資料。")
        }

        val base = when {
            isV2(data) -> analyzeV2(data)
            isV3(data) -> analyzeV3(data)
            data.size == RAW_RGB565_SIZE -> analyzeRaw565(data)
            else -> invalid(
                data,
                "未辨識的錶盤標頭。可能不是已知的 Xiaomi BIN 格式。"
            )
        }

        return base.copy(
            headerHex = toHex(data, 0, minOf(data.size, RAW_HEADER_LENGTH)),
            tailHex = toHex(
                data,
                maxOf(0, data.size - RAW_TAIL_LENGTH),
                data.size
            ),
            headerAscii = toAscii(data, minOf(data.size, RAW_HEADER_LENGTH))
        )
    }

    private fun analyzeRaw565(data: ByteArray): Report {
        return Report(
            recognized = true,
            format = "疑似 RGB565 原始影像",
            fileSize = data.size.toLong(),
            watchfaceId = null,
            name = "RAW 410 × 502",
            previewWidth = RAW_WIDTH,
            previewHeight = RAW_HEIGHT,
            previewOffset = 0L,
            previewDataSize = data.size.toLong(),
            compatibility = "資料大小符合 410 × 502 × 2 Bytes；像素格式仍待預覽確認。",
            notes = listOf(
                "檔案大小剛好符合 410 × 502、每像素 16-bit。",
                "已列為 RGB565 候選格式，尚未證實是手錶實際使用的色彩格式。",
                "請比較下方 Little Endian 與 Big Endian 預覽。",
                "原始檔案未被修改，也沒有向手錶傳送資料。"
            ),
            headerHex = "",
            tailHex = "",
            headerAscii = ""
        )
    }

    /**
     * 將 410 × 502 RGB565 原始資料解碼成 Bitmap。
     * littleEndian=true: 低位元組在前。
     * littleEndian=false: 高位元組在前。
     */
    fun decodeRaw565(
        data: ByteArray,
        littleEndian: Boolean
    ): Bitmap? {
        if (data.size != RAW_RGB565_SIZE) return null

        val pixels = IntArray(RAW_WIDTH * RAW_HEIGHT)

        var source = 0
        for (i in pixels.indices) {
            val first = data[source++].toInt() and 0xFF
            val second = data[source++].toInt() and 0xFF

            val value = if (littleEndian) {
                first or (second shl 8)
            } else {
                (first shl 8) or second
            }

            val r5 = (value shr 11) and 0x1F
            val g6 = (value shr 5) and 0x3F
            val b5 = value and 0x1F

            val r = (r5 shl 3) or (r5 shr 2)
            val g = (g6 shl 2) or (g6 shr 4)
            val b = (b5 shl 3) or (b5 shr 2)

            pixels[i] = (0xFF shl 24) or (r shl 16) or
                (g shl 8) or b
        }

        return Bitmap.createBitmap(
            pixels,
            RAW_WIDTH,
            RAW_HEIGHT,
            Bitmap.Config.ARGB_8888
        )
    }

    private fun analyzeV2(data: ByteArray): Report {
        val notes = mutableListOf<String>()

        if (data.size < V2_HEADER_SIZE) {
            return invalid(data, "偵測到 V2 標頭，但檔案長度不足。")
        }

        val id = readCString(data, 0x28, 0x68)
        val name = readCString(data, 0x68, data.size)

        if (id.isNullOrBlank() || !id.matches(Regex("[0-9]+"))) {
            notes += "錶盤 ID 欄位不存在或格式不符合預期。"
        }
        if (name.isNullOrBlank()) {
            notes += "錶盤名稱欄位不存在或為空。"
        }

        val previewOffset = readU32(data, 0x20)
        val preview = parseV2Preview(data, previewOffset)

        if (preview == null) {
            notes += "沒有找到可驗證的 V2 預覽區塊。"
        }

        return Report(
            recognized = true,
            format = "Xiaomi Watchface V2",
            fileSize = data.size.toLong(),
            watchfaceId = id,
            name = name,
            previewWidth = preview?.width,
            previewHeight = preview?.height,
            previewOffset = preview?.offset ?: validOffset(previewOffset),
            previewDataSize = preview?.dataSize,
            compatibility = evaluateCompatibility(
                preview?.width,
                preview?.height
            ),
            notes = notes,
            headerHex = "",
            tailHex = "",
            headerAscii = ""
        )
    }

    private fun analyzeV3(data: ByteArray): Report {
        val notes = mutableListOf<String>()

        if (data.size < 93) {
            return invalid(data, "偵測到 V3 標頭，但檔案長度不足。")
        }

        val nameLength = data[20].toInt() and 0xFF
        val safeNameLength = nameLength.coerceAtMost(
            (data.size - 21).coerceAtLeast(0)
        )

        val name = if (safeNameLength > 0) {
            String(data, 21, safeNameLength, Charsets.UTF_8)
                .trimEnd('\u0000')
        } else {
            null
        }

        val previewOffset = readU32(data, 89)
        val preview = parseV3Preview(data, previewOffset)

        if (name.isNullOrBlank()) notes += "V3 名稱欄位不存在或為空。"
        if (preview == null) notes += "沒有找到可驗證的 V3 預覽區塊。"

        notes += "V3 容器已辨識；完整資源結構尚未驗證。"

        return Report(
            recognized = true,
            format = "Xiaomi Watchface V3",
            fileSize = data.size.toLong(),
            watchfaceId = name,
            name = name,
            previewWidth = preview?.width,
            previewHeight = preview?.height,
            previewOffset = preview?.offset ?: validOffset(previewOffset),
            previewDataSize = preview?.dataSize,
            compatibility = evaluateCompatibility(
                preview?.width,
                preview?.height
            ),
            notes = notes,
            headerHex = "",
            tailHex = "",
            headerAscii = ""
        )
    }

    private fun parseV2Preview(
        data: ByteArray,
        offset: Long
    ): PreviewInfo? {
        if (offset <= 0L || offset > Int.MAX_VALUE) return null
        val start = offset.toInt()

        if (start < V2_HEADER_SIZE) return null
        if (start > data.size - PREVIEW_HEADER_SIZE) return null

        val width = readU16(data, start + 4)
        val height = readU16(data, start + 6)
        val dataSize = readU32(data, start + 8)

        if (!validDimensions(width, height) || dataSize <= 0L) return null

        val dataStart = start.toLong() + PREVIEW_HEADER_SIZE
        val dataEnd = dataStart + dataSize

        if (dataEnd < dataStart || dataEnd > data.size.toLong()) return null

        return PreviewInfo(offset, width, height, dataSize)
    }

    private fun parseV3Preview(
        data: ByteArray,
        offset: Long
    ): PreviewInfo? {
        if (offset <= 0L || offset > Int.MAX_VALUE) return null
        val start = offset.toInt()

        if (start > data.size - 9) return null
        if ((data[start].toInt() and 0xFF) != 1) return null

        val width = readU16(data, start + 5)
        val height = readU16(data, start + 7)

        if (!validDimensions(width, height)) return null

        return PreviewInfo(offset, width, height, 0L)
    }

    private fun evaluateCompatibility(width: Int?, height: Int?): String {
        if (width == null || height == null) return "未知：沒有可用的預覽尺寸。"
        if (width == 410 && height == 502) {
            return "尺寸吻合 410 × 502；資源相容性仍未經實機驗證。"
        }

        val sourceRatio = width.toDouble() / height
        val targetRatio = 410.0 / 502.0
        val difference = kotlin.math.abs(sourceRatio / targetRatio - 1.0)

        return if (difference <= 0.02) {
            "長寬比例接近 Lite 螢幕，但尺寸不同。"
        } else {
            "長寬比例與 Lite 螢幕差異較大。"
        }
    }

    private fun isV2(data: ByteArray): Boolean {
        return data.size >= 2 &&
            data[0] == 0x5A.toByte() &&
            data[1] == 0xA5.toByte()
    }

    private fun isV3(data: ByteArray): Boolean {
        val magic = byteArrayOf(
            0x00, 0x00, 0x06, 0x07,
            0x00, 0x02, 0x00, 0x01
        )
        return data.size >= magic.size &&
            magic.indices.all { data[it] == magic[it] }
    }

    private fun readCString(
        data: ByteArray,
        start: Int,
        limit: Int
    ): String? {
        if (start < 0 || start >= data.size) return null
        val endLimit = limit.coerceIn(start, data.size)
        var end = start

        while (end < endLimit && data[end] != 0.toByte()) end++
        if (end == start) return null

        return String(data, start, end - start, Charsets.UTF_8).trim()
    }

    private fun readU16(data: ByteArray, offset: Int): Int {
        if (offset < 0 || offset + 2 > data.size) return -1
        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32(data: ByteArray, offset: Int): Long {
        if (offset < 0 || offset + 4 > data.size) return -1L
        return (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun validDimensions(width: Int, height: Int): Boolean {
        return width in 1..2048 && height in 1..2048
    }

    private fun validOffset(offset: Long): Long? {
        return if (offset > 0L) offset else null
    }

    private fun toHex(data: ByteArray, start: Int, end: Int): String {
        if (start >= end) return "(無資料)"
        return (start until end).joinToString(" ") {
            "%02X".format(data[it].toInt() and 0xFF)
        }
    }

    private fun toAscii(data: ByteArray, length: Int): String {
        return (0 until length).joinToString("") { index ->
            val value = data[index].toInt() and 0xFF
            if (value in 32..126) value.toChar().toString() else "."
        }
    }

    private fun invalid(data: ByteArray, reason: String): Report {
        val headerLength = minOf(data.size, RAW_HEADER_LENGTH)
        val tailStart = maxOf(0, data.size - RAW_TAIL_LENGTH)
        val nonZeroCount = data.count { it != 0.toByte() }
        val firstNonZero = data.indexOfFirst { it != 0.toByte() }
        val middleStart = maxOf(0, data.size / 2 - RAW_MIDDLE_LENGTH / 2)
        val middleEnd = minOf(data.size, middleStart + RAW_MIDDLE_LENGTH)

        val notes = mutableListOf<String>()
        notes += reason
        notes += "全檔案非零位元組數：$nonZeroCount / ${data.size}"
        notes += if (firstNonZero >= 0) {
            "第一個非零位元組位置：0x${firstNonZero.toString(16).uppercase()}"
        } else {
            "整個檔案沒有任何非零位元組。"
        }
        notes += "檔案中段 HEX（位置 $middleStart）："
        notes += toHex(data, middleStart, middleEnd)

        return Report(
            recognized = false,
            format = "未知格式",
            fileSize = data.size.toLong(),
            watchfaceId = null,
            name = null,
            previewWidth = null,
            previewHeight = null,
            previewOffset = null,
            previewDataSize = null,
            compatibility = "無法判斷",
            notes = notes,
            headerHex = toHex(data, 0, headerLength),
            tailHex = toHex(data, tailStart, data.size),
            headerAscii = toAscii(data, headerLength)
        )
    }
}
