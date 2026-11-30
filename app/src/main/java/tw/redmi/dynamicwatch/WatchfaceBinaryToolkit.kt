
package tw.redmi.dynamicwatch

import java.util.Locale

/**
 * Redmi Watch BIN 結構掃描核心。
 *
 * 只讀取資料，不會修改 BIN，也不會向手錶傳送資料。
 * 未經實際樣本驗證的欄位一律標示為候選。
 */
internal object WatchfaceBinaryToolkit {

    private const val MAX_FILE_SIZE = 64 * 1024 * 1024
    private const val RAW_WIDTH = 410
    private const val RAW_HEIGHT = 502
    private const val RAW_BYTES = RAW_WIDTH * RAW_HEIGHT * 2

    private data class Signature(
        val name: String,
        val bytes: ByteArray
    )

    private data class DataRun(
        val value: Int,
        val start: Int,
        val length: Int
    )

    private val signatures = listOf(
        Signature(
            "Xiaomi V2",
            byteArrayOf(0x5A, 0xA5.toByte())
        ),
        Signature(
            "Xiaomi V3",
            byteArrayOf(
                0x00, 0x00, 0x06, 0x07,
                0x00, 0x02, 0x00, 0x01
            )
        ),
        Signature(
            "PNG",
            byteArrayOf(
                0x89.toByte(), 0x50, 0x4E, 0x47,
                0x0D, 0x0A, 0x1A, 0x0A
            )
        ),
        Signature(
            "JPEG",
            byteArrayOf(
                0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()
            )
        ),
        Signature("GIF87a", "GIF87a".toByteArray()),
        Signature("GIF89a", "GIF89a".toByteArray()),
        Signature(
            "ZIP",
            byteArrayOf(0x50, 0x4B, 0x03, 0x04)
        )
    )

    fun analyze(data: ByteArray): String {
        if (data.isEmpty()) {
            return "BIN 結構分析失敗：檔案是空的。"
        }

        if (data.size > MAX_FILE_SIZE) {
            return "BIN 結構分析失敗：檔案超過 64 MB。"
        }

        val markers = findSignatures(data)
        val webpMarkers = findWebp(data)
        val runs = findLongRuns(data)
        val strings = findAsciiStrings(data)

        return buildString {
            appendLine("REDMI Watch BIN 結構分析")
            appendLine("════════════════════════")
            appendLine("檔案大小：${data.size} Bytes")
            appendLine(
                "檔案大小：${
                    String.format(
                        Locale.US,
                        "%.2f KB",
                        data.size / 1024.0
                    )
                }"
            )

            appendLine()
            appendLine("【一、格式標記掃描】")

            val allMarkers = (markers + webpMarkers)
                .sortedBy { it.second }

            if (allMarkers.isEmpty()) {
                appendLine("沒有找到已知格式標記。")
            } else {
                allMarkers.take(200).forEach {
                    appendLine("${it.first}：0x${hex(it.second)}")
                }
            }

            appendLine()
            appendLine("【二、容器標記】")

            val v2 = startsWith(
                data,
                signatures[0].bytes
            )

            val v3 = startsWith(
                data,
                signatures[1].bytes
            )

            appendLine(
                "檔案起始 V2 標記：${if (v2) "符合" else "不符合"}"
            )
            appendLine(
                "檔案起始 V3 標記：${if (v3) "符合" else "不符合"}"
            )

            if (!v2 && !v3) {
                appendLine("目前不能確認為已知 V2／V3 容器。")
            }

            appendLine()
            appendLine("【三、預覽區塊偏移候選】")

            val preview = findPreviewCandidates(data)

            if (preview.isEmpty()) {
                appendLine("沒有符合目前候選條件的預覽位置。")
            } else {
                preview.forEach { appendLine(it) }
            }

            appendLine(
                "注意：候選欄位尚未經完整 BIN 樣本驗證。"
            )

            appendLine()
            appendLine("【四、內嵌圖片與壓縮格式】")

            val embedded = allMarkers.filter {
                it.first in listOf(
                    "PNG",
                    "JPEG",
                    "GIF87a",
                    "GIF89a",
                    "ZIP",
                    "WEBP"
                )
            }

            if (embedded.isEmpty()) {
                appendLine("沒有找到已知內嵌格式。")
            } else {
                embedded.forEach {
                    appendLine("${it.first}：0x${hex(it.second)}")
                }
            }

            appendLine()
            appendLine("【五、RGB565 影像檢查】")
            appendLine("目標尺寸：${RAW_WIDTH} × $RAW_HEIGHT")
            appendLine("目標資料大小：$RAW_BYTES Bytes")

            when {
                data.size == RAW_BYTES -> {
                    appendLine("檔案大小符合完整 RGB565 原始影像候選。")
                    appendLine("候選起始位置：0x00000000")
                    appendLine("仍需透過 Little／Big Endian 預覽確認。")
                }

                data.size > RAW_BYTES -> {
                    appendLine(
                        "檔案大於單張原始影像，可能包含容器或其他資料。"
                    )
                    appendLine(
                        "本版本不使用平滑度猜測影像偏移，避免誤判。"
                    )
                }

                else -> {
                    appendLine("檔案小於完整 RGB565 影像所需大小。")
                }
            }

            appendLine()
            appendLine("【六、可讀文字】")

            if (strings.isEmpty()) {
                appendLine("沒有找到連續可讀 ASCII 字串。")
            } else {
                strings.forEach {
                    appendLine("0x${hex(it.first)}：${it.second}")
                }
            }

            appendLine()
            appendLine("【七、連續 00／FF 區域】")

            if (runs.isEmpty()) {
                appendLine("沒有找到長度達 8 Bytes 的區域。")
            } else {
                runs.forEach {
                    val label = if (it.value == 0) "00" else "FF"
                    appendLine(
                        "$label：0x${hex(it.start)}，${it.length} Bytes"
                    )
                }
            }

            appendLine()
            appendLine("【八、分析結論】")
            appendLine("本次為唯讀位元組結構掃描。")
            appendLine("已知標記不代表完整容器格式已經破解。")
            appendLine("尚未確認資源索引、壓縮方式及版面配置。")
            appendLine("本工具不會產生或修改可安裝的錶盤 BIN。")
        }
    }

    private fun findSignatures(
        data: ByteArray
    ): List<Pair<String, Int>> {
        val results = mutableListOf<Pair<String, Int>>()

        for (signature in signatures) {
            var offset = 0

            while (offset <= data.size - signature.bytes.size) {
                val found = indexOf(
                    data,
                    signature.bytes,
                    offset
                )

                if (found < 0) break

                results.add(signature.name to found)
                offset = found + signature.bytes.size

                if (results.size >= 200) return results
            }
        }

        return results.sortedBy { it.second }
    }

    /**
     * WEBP 必須同時符合：
     * RIFF + 4 Bytes 長度欄位 + WEBP。
     */
    private fun findWebp(
        data: ByteArray
    ): List<Pair<String, Int>> {
        val result = mutableListOf<Pair<String, Int>>()

        var offset = 0

        while (offset <= data.size - 12) {
            val riff = data[offset] == 0x52.toByte() &&
                data[offset + 1] == 0x49.toByte() &&
                data[offset + 2] == 0x46.toByte() &&
                data[offset + 3] == 0x46.toByte()

            val webp = data[offset + 8] == 0x57.toByte() &&
                data[offset + 9] == 0x45.toByte() &&
                data[offset + 10] == 0x42.toByte() &&
                data[offset + 11] == 0x50.toByte()

            if (riff && webp) {
                result.add("WEBP" to offset)
                if (result.size >= 50) break
            }

            offset++
        }

        return result
    }

    private fun findPreviewCandidates(
        data: ByteArray
    ): List<String> {
        val result = mutableListOf<String>()

        if (
            startsWith(data, signatures[0].bytes) &&
            data.size >= 0x24
        ) {
            val offset = readU32(data, 0x20)

            result.add(
                "V2 欄位 0x20 候選值：0x${hexLong(offset)}"
            )

            if (offset in 0x80L until data.size.toLong()) {
                result.add("V2 候選值落在檔案範圍內。")
            } else {
                result.add("V2 候選值超出合理檔案範圍。")
            }
        }

        if (
            startsWith(data, signatures[1].bytes) &&
            data.size >= 93
        ) {
            val offset = readU32(data, 89)

            result.add(
                "V3 欄位 0x59 候選值：0x${hexLong(offset)}"
            )

            if (offset in 0L until data.size.toLong()) {
                result.add("V3 候選值落在檔案範圍內。")
            } else {
                result.add("V3 候選值超出合理檔案範圍。")
            }
        }

        return result
    }

    private fun findAsciiStrings(
        data: ByteArray
    ): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        var start = -1

        for (i in data.indices) {
            val value = data[i].toInt() and 0xFF

            if (value in 32..126) {
                if (start < 0) start = i
            } else if (start >= 0) {
                if (i - start >= 4) {
                    result.add(
                        start to String(
                            data,
                            start,
                            minOf(i - start, 100),
                            Charsets.US_ASCII
                        )
                    )
                }

                start = -1
                if (result.size >= 100) break
            }
        }

        if (start >= 0 && result.size < 100) {
            val length = data.size - start

            if (length >= 4) {
                result.add(
                    start to String(
                        data,
                        start,
                        minOf(length, 100),
                        Charsets.US_ASCII
                    )
                )
            }
        }

        return result
    }

    private fun findLongRuns(
        data: ByteArray
    ): List<DataRun> {
        val result = mutableListOf<DataRun>()
        var index = 0

        while (index < data.size) {
            val value = data[index].toInt() and 0xFF

            if (value != 0x00 && value != 0xFF) {
                index++
                continue
            }

            val start = index

            while (
                index < data.size &&
                (data[index].toInt() and 0xFF) == value
            ) {
                index++
            }

            val length = index - start

            if (length >= 8) {
                result.add(DataRun(value, start, length))
            }

            if (result.size >= 100) break
        }

        return result
    }

    private fun readU32(
        data: ByteArray,
        offset: Int
    ): Long {
        if (offset < 0 || offset + 4 > data.size) {
            return -1L
        }

        return (data[offset].toLong() and 0xFF) or
            ((data[offset + 1].toLong() and 0xFF) shl 8) or
            ((data[offset + 2].toLong() and 0xFF) shl 16) or
            ((data[offset + 3].toLong() and 0xFF) shl 24)
    }

    private fun startsWith(
        data: ByteArray,
        target: ByteArray
    ): Boolean {
        if (data.size < target.size) return false

        return target.indices.all {
            data[it] == target[it]
        }
    }

    private fun indexOf(
        data: ByteArray,
        target: ByteArray,
        from: Int
    ): Int {
        if (target.isEmpty() || from < 0) return -1
        if (target.size > data.size) return -1

        val last = data.size - target.size

        for (i in from..last) {
            var match = true

            for (j in target.indices) {
                if (data[i + j] != target[j]) {
                    match = false
                    break
                }
            }

            if (match) return i
        }

        return -1
    }

    private fun hex(value: Int): String {
        return value.toString(16)
            .uppercase(Locale.US)
            .padStart(8, '0')
    }

    private fun hexLong(value: Long): String {
        if (value < 0L) return "INVALID"

        return value.toString(16)
            .uppercase(Locale.US)
            .padStart(8, '0')
    }
}
