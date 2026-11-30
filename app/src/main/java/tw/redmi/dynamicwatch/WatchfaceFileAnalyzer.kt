
package tw.redmi.dynamicwatch

/**
 * Read-only analyzer for Xiaomi watchface binary containers.
 *
 * This class only inspects the file structure. It does not modify the file
 * and does not claim that a recognized container is installable on a watch.
 */
internal object WatchfaceFileAnalyzer {

    private const val MAX_FILE_SIZE = 64L * 1024L * 1024L
    private const val V2_HEADER_SIZE = 0x80
    private const val PREVIEW_HEADER_SIZE = 12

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
        val notes: List<String>
    )

    private data class PreviewInfo(
        val offset: Long,
        val width: Int,
        val height: Int,
        val dataSize: Long
    )

    fun analyze(data: ByteArray): Report {
        val size = data.size.toLong()

        if (data.isEmpty()) {
            return invalid(size, "檔案是空的。")
        }

        if (size > MAX_FILE_SIZE) {
            return invalid(size, "檔案超過 64 MB 分析上限。")
        }

        if (data.size < 8) {
            return invalid(size, "檔案太小，沒有足夠的標頭資料。")
        }

        return when {
            isV2(data) -> analyzeV2(data)
            isV3(data) -> analyzeV3(data)
            else -> invalid(
                size,
                "未辨識的錶盤標頭。這可能不是支援的 Xiaomi 錶盤 BIN 格式。"
            )
        }
    }

    private fun analyzeV2(data: ByteArray): Report {
        val notes = mutableListOf<String>()

        if (data.size < V2_HEADER_SIZE) {
            return invalid(
                data.size.toLong(),
                "偵測到 V2 標頭，但檔案長度不足。"
            )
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

        val compatibility = evaluateCompatibility(
            preview?.width,
            preview?.height
        )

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
            compatibility = compatibility,
            notes = notes
        )
    }

    private fun analyzeV3(data: ByteArray): Report {
        val notes = mutableListOf<String>()

        if (data.size < 93) {
            return invalid(
                data.size.toLong(),
                "偵測到 V3 標頭，但檔案長度不足。"
            )
        }

        val nameLength = data[20].toInt() and 0xFF
        val safeNameLength = nameLength.coerceAtMost(
            (data.size - 21).coerceAtLeast(0)
        )

        val name = if (safeNameLength > 0) {
            String(
                data,
                21,
                safeNameLength,
                Charsets.UTF_8
            ).trimEnd('\u0000')
        } else {
            null
        }

        val previewOffset = readU32(data, 89)
        val preview = parseV3Preview(data, previewOffset)

        if (name.isNullOrBlank()) {
            notes += "V3 名稱欄位不存在或為空。"
        }

        if (preview == null) {
            notes += "沒有找到可驗證的 V3 預覽區塊。"
        }

        notes += "V3 容器已辨識；此版本的完整資源結構尚未驗證。"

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
            notes = notes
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

        if (!validDimensions(width, height)) return null
        if (dataSize <= 0L) return null

        val dataStart = start.toLong() + PREVIEW_HEADER_SIZE
        val dataEnd = dataStart + dataSize

        if (dataEnd < dataStart || dataEnd > data.size.toLong()) {
            return null
        }

        return PreviewInfo(
            offset = offset,
            width = width,
            height = height,
            dataSize = dataSize
        )
    }

    private fun parseV3Preview(
        data: ByteArray,
        offset: Long
    ): PreviewInfo? {
        if (offset <= 0L || offset > Int.MAX_VALUE) return null

        val start = offset.toInt()

        if (start > data.size - 9) return null

        // The currently documented V3 preview block starts with type 1.
        if ((data[start].toInt() and 0xFF) != 1) return null

        val width = readU16(data, start + 5)
        val height = readU16(data, start + 7)

        if (!validDimensions(width, height)) return null

        return PreviewInfo(
            offset = offset,
            width = width,
            height = height,
            dataSize = 0L
        )
    }

    private fun evaluateCompatibility(
        width: Int?,
        height: Int?
    ): String {
        if (width == null || height == null) {
            return "未知：沒有可用的預覽尺寸，無法檢查。"
        }

        const val targetWidth = 410.0
        const val targetHeight = 502.0

        if (width == 410 && height == 502) {
            return "尺寸吻合 410 × 502；錶盤資源相容性仍未經實機驗證。"
        }

        val sourceRatio = width.toDouble() / height.toDouble()
        val targetRatio = targetWidth / targetHeight
        val difference = kotlin.math.abs(sourceRatio / targetRatio - 1.0)

        return when {
            difference <= 0.02 ->
                "長寬比例接近 Lite 螢幕；尺寸不同，仍需確認資源格式。"

            else ->
                "長寬比例與 Lite 螢幕差異較大；可能需要重新裁切或轉換。"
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

        if (data.size < magic.size) return false

        return magic.indices.all { index ->
            data[index] == magic[index]
        }
    }

    private fun readCString(
        data: ByteArray,
        start: Int,
        limit: Int
    ): String? {
        if (start < 0 || start >= data.size) return null

        val endLimit = limit.coerceIn(start, data.size)
        var end = start

        while (end < endLimit && data[end] != 0.toByte()) {
            end++
        }

        if (end == start) return null

        return String(
            data,
            start,
            end - start,
            Charsets.UTF_8
        ).trim()
    }

    private fun readU16(
        data: ByteArray,
        offset: Int
    ): Int {
        if (offset < 0 || offset + 2 > data.size) return -1

        return (data[offset].toInt() and 0xFF) or
            ((data[offset + 1].toInt() and 0xFF) shl 8)
    }

    private fun readU32(
        data: ByteArray,
        offset: Int
    ): Long {
        if (offset < 0 || offset + 4 > data.size) return -1L

        return (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun validDimensions(
        width: Int,
        height: Int
    ): Boolean {
        return width in 1..2048 && height in 1..2048
    }

    private fun validOffset(offset: Long): Long? {
        return if (offset > 0L) offset else null
    }

    private fun invalid(
        size: Long,
        reason: String
    ): Report {
        return Report(
            recognized = false,
            format = "未知格式",
            fileSize = size,
            watchfaceId = null,
            name = null,
            previewWidth = null,
            previewHeight = null,
            previewOffset = null,
            previewDataSize = null,
            compatibility = "無法判斷",
            notes = listOf(reason)
        )
    }
}
