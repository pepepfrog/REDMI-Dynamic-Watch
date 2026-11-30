
package tw.redmi.dynamicwatch

import java.util.Locale

/**
 * Redmi Watch 6 Lite BIN 結構掃描核心。
 *
 * 本模組只讀取資料，不會修改 BIN，也不會向手錶傳送資料。
 *
 * 可以辨識：
 * - V2 / V3 已知標記
 * - PNG / JPEG / GIF / ZIP / WEBP 等內嵌格式
 * - 可讀 ASCII 字串
 * - 連續 00 / FF 區域
 * - V2 / V3 預覽位置候選
 * - RGB565 410 x 502 原始影像候選
 *
 * 所有尚未經實際樣本驗證的結構都會標示為候選。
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
        Signature("Xiaomi V2", byteArrayOf(0x5A, 0xA5.toByte())),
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
            byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        ),
        Signature("GIF87a", "GIF87a".toByteArray()),
        Signature("GIF89a", "GIF89a".toByteArray()),
        Signature("ZIP", byteArrayOf(0x50, 0x4B, 0x03, 0x04)),
        Signature(
            "WEBP",
            byteArrayOf(0x52, 0x49, 0x46, 0x46)
        )
    )

    fun analyze(data: ByteArray): String {
        if (data.isEmpty()) {
            return "BIN 結構分析失敗：檔案是空的。"
        }

        if (data.size > MAX_FILE_SIZE) {
            return "BIN 結構分析失敗：檔案超過 64 MB。"
        }

        return buildString {
            appendLine("REDMI Watch BIN 結構分析")
            appendLine("════════════════════════")
            appendLine("檔案大小：${data.size} Bytes")
            appendLine(
                "檔案大小：${"%.2f".format(
                    Locale.US,
                    data.size / 1024.0
                )} KB"
            )
            appendLine()

            appendLine("【一、格式標記掃描】")
            val markers = findSignatures(data)

            if (markers.isEmpty()) {
                appendLine("沒有找到已知格式標記。")
            } else {
                markers.forEach {
                    appendLine(
                        "${it.first}：0x${hex(it.second)}"
                    )
                }
            }

            appendLine()
            appendLine("【二、可能的容器資訊】")
            appendLine("V2 標記：${if (contains(data, signatures[0].bytes)) "找到" else "未找到"}")
            appendLine("V3 標記：${if (contains(data, signatures[1].bytes)) "找到" else "未找到"}")

            appendLine()
            appendLine("【三、可能的預覽區塊位置】")
            val previewCandidates = findPreviewCandidates(data)

            if (previewCandidates.isEmpty()) {
                appendLine("沒有找到符合目前候選條件的預覽區塊。")
            } else {
                previewCandidates.forEach {
                    appendLine(it)
                }
                appendLine(
                    "注意：候選區塊尚未證實為手錶實際預覽格式。"
                )
            }

            appendLine()
            appendLine("【四、內嵌圖片與壓縮格式】")
            val embedded = findSignatures(data).filter {
                it.first in listOf(
                    "PNG", "JPEG", "GIF87a", "GIF89a", "ZIP", "WEBP"
                )
            }

            if (embedded.isEmpty()) {
                appendLine("沒有找到已知圖片或 ZIP 標記。")
            } else {
                embedded.forEach {
                    appendLine(
                        "${it.first}：0x${hex(it.second)}"
                    )
                }
            }

            appendLine()
            appendLine("【五、RGB565 原始影像候選】")
            appendLine("目標尺寸：${RAW_WIDTH} × $RAW_HEIGHT")
            appendLine("目標資料大小：$RAW_BYTES Bytes")

            if (data.size == RAW_BYTES) {
                appendLine("候選位置：0x00000000")
                appendLine("檔案大小剛好符合完整 RGB565 影像。")
                appendLine("像素格式與起始位置仍需實際預覽驗證。")
            } else if (data.size > RAW_BYTES) {
                val candidates = findRawImageCandidates(data)

                if (candidates.isEmpty()) {
                    appendLine("前 64 KB 沒有找到可確認的完整影像資料窗口。")
                } else {
                    candidates.forEach {
                        appendLine(
                            "候選偏移：0x${hex(it.first)}，" +
                                "取樣平滑度：${it.second}"
                        )
                    }
                    appendLine(
                        "候選只供後續解碼比較，不代表已確認影像起點。"
                    )
                }
            } else {
                appendLine("檔案小於完整 410 × 502 RGB565 資料大小。")
            }

            appendLine()
            appendLine("【六、可讀文字掃描】")
            val strings = findAsciiStrings(data)

            if (strings.isEmpty()) {
                appendLine("沒有找到連續可讀 ASCII 字串。")
            } else {
                strings.forEach {
                    appendLine(
                        "0x${hex(it.first)}：${it.second}"
                    )
                }
            }

            appendLine()
            appendLine("【七、連續資料區域】")
            val runs = findLongRuns(data)

            if (runs.isEmpty()) {
                appendLine("沒有找到長度達 8 Bytes 的連續 00 / FF 區域。")
            } else {
                runs.forEach {
                    val label = if (it.value == 0) "00" else "FF"
                    appendLine(
                        "$label：0x${hex(it.start)}，" +
                            "${it.length} Bytes"
                    )
                }
            }

            appendLine()
            appendLine("【八、初步結論】")
            appendLine(
                "本次結果是位元組層級的結構掃描，" +
                    "尚未完成完整容器格式解析。"
            )
            appendLine(
                "不會因為找到 V2 / V3 標記，" +
                    "就直接認定所有欄位位置都已確認。"
            )
            appendLine(
                "目前不會產生或修改可安裝的手錶 BIN。"
            )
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
                offset = found + 1

                if (results.size >= 200) return results
            }
        }

        return results.sortedBy { it.second }
    }

    private fun findPreviewCandidates(
        data: ByteArray
    ): List<String> {
        val result = mutableListOf<String>()

        // V2：目前已知分析器使用 0x20 作為預覽偏移候選欄位。
        if (data.size >= 0x24 &&
            data[0] == 0x5A.toByte() &&
            data[1] == 0xA5.toByte()
        ) {
            val offset = readU32(data, 0x20)

            if (offset in 0x80 until data.size.toLong()) {
                result.add(
                    "V2 預覽偏移欄位 0x20 指向：0x${hex(offset.toInt())}"
                )
            } else {
                result.add(
                    "V2 預覽偏移欄位 0x20：$offset（不在有效檔案範圍）"
                )
            }
        }

        // V3：目前已知分析器使用 0x59 作為預覽偏移候選欄位。
        val v3 = signatures[1].bytes

        if (startsWith(data, v3) && data.size >= 93) {
            val offset = readU32(data, 89)

            if (offset in 0 until data.size.toLong()) {
                result.add(
                    "V3 預覽偏移欄位 0x59 指向：0x${hex(offset.toInt())}"
                )
            } else {
                result.add(
                    "V3 預覽偏移欄位 0x59：$offset（不在有效檔案範圍）"
                )
            }
        }

        return result
    }

    private fun findRawImageCandidates(
        data: ByteArray
    ): List<Pair<Int, Int>> {
        if (data.size < RAW_BYTES) return emptyList()

        val maxOffset = minOf(
            64 * 1024,
            data.size - RAW_BYTES
        )

        val results = mutableListOf<Pair<Int, Int>>()

        // 每 2 Bytes 掃描一次，避免將像素切在半個位元組上。
        var offset = 0

        while (offset <= maxOffset) {
            val score = calculate565Smoothness(data, offset)

            if (score >= 0) {
                results.add(offset to score)
            }

            offset += 2
        }

        return results
            .sortedByDescending { it.second }
            .take(10)
    }

    /**
     * 以固定取樣點檢查 RGB565 候選窗口。
     * 分數越高代表取樣點相鄰色彩變化越小。
     * 這不是格式證明，只用於排序候選位置。
     */
    private fun calculate565Smoothness(
        data: ByteArray,
        offset: Int
    ): Int {
        if (offset < 0 ||
            offset.toLong() + RAW_BYTES > data.size.toLong()
        ) {
            return -1
        }

        var totalDifference = 0L
        var samples = 0

        val positions = intArrayOf(
            0, 1, 2, 3,
            409, 410, 411,
            4090, 4091,
            20580, 20581,
            51200, 51201,
            102400, 102401,
            153600, 153601,
            204000, 204001
        )

        for (position in positions) {
            val current = read565(
                data,
                offset + position * 2
            )

            val next = read565(
                data,
                offset + (position + 1) * 2
            )

            totalDifference += colorDistance(current, next)
            samples++
        }

        if (samples == 0) return -1

        val average = totalDifference / samples
        return (1000L - average).coerceAtLeast(0).toInt()
    }

    private fun colorDistance(a: Int, b: Int): Int {
        val ar = (a shr 11) and 0x1F
        val ag = (a shr 5) and 0x3F
        val ab = a and 0x1F

        val br = (b shr 11) and 0x1F
        val bg = (b shr 5) and 0x3F
        val bb = b and 0x1F

        return kotlin.math.abs(ar - br) * 2 +
            kotlin.math.abs(ag - bg) +
            kotlin.math.abs(ab - bb) * 2
    }

    private fun findAsciiStrings(
        data: ByteArray
    ): List<Pair<Int, String>> {
        val result = mutableListOf<Pair<Int, String>>()
        var start = -1

        for (i in data.indices) {
            val value = data[i].toInt() and 0xFF
            val printable = value in 32..126

            if (printable) {
                if (start < 0) start = i
            } else if (start >= 0) {
                val length = i - start

                if (length >= 4) {
                    val text = String(
                        data,
                        start,
                        length,
                        Charsets.US_ASCII
                    )

                    result.add(start to text.take(100))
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
                        length,
                        Charsets.US_ASCII
                    ).take(100)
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

            while (index < data.size &&
                (data[index].toInt() and 0xFF) == value
            ) {
                index++
            }

            val length = index - start

            if (length >= 8) {
                result.add(
                    DataRun(value, start, length)
                )
            }

            if (result.size >= 100) break
        }

        return result
    }

    private fun read565(
        data: ByteArray,
        offset: Int
    ): Int {
        val low = data[offset].toInt() and 0xFF
        val high = data[offset + 1].toInt() and 0xFF
        return low or (high shl 8)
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

    private fun contains(
        data: ByteArray,
        target: ByteArray
    ): Boolean {
        return indexOf(data, target, 0) >= 0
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
}
