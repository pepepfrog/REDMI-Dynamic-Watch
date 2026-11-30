
package tw.redmi.dynamicwatch

import android.graphics.Bitmap
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import java.util.zip.ZipEntry

/**
 * 將 REDMI Dynamic Watch RGB565 資源 ZIP
 * 轉換成專案管理器可讀取的 PNG 專案 ZIP。
 *
 * 支援：
 * - 410 x 502
 * - RGB565 little-endian
 * - manifest.json frames 清單
 *
 * 注意：輸出仍是專案 ZIP，不是手錶安裝檔。
 */
class RDWAssetProjectConverter {

    companion object {
        private const val WIDTH = 410
        private const val HEIGHT = 502
        private const val DEVICE_NAME = "Redmi Watch 6 Lite"
        private const val DEVICE_TYPE = 66593
        private const val MAX_FRAMES = 300
        private const val MAX_FRAME_BYTES = WIDTH * HEIGHT * 2
        private const val MAX_TOTAL_BYTES =
            100L * 1024L * 1024L
    }

    data class ConvertResult(
        val success: Boolean,
        val frameCount: Int,
        val message: String
    )

    fun convert(
        sourceZip: File,
        outputZip: File
    ): ConvertResult {

        if (!sourceZip.exists() || !sourceZip.isFile) {
            return failure("找不到 RDW ZIP。")
        }

        if (sourceZip.length() <= 0L) {
            return failure("RDW ZIP 是空的。")
        }

        return try {
            ZipFile(sourceZip).use { inputZip ->

                val manifestEntry =
                    inputZip.getEntry("manifest.json")
                        ?: return failure("RDW ZIP 缺少 manifest.json。")

                val manifest = inputZip.getInputStream(
                    manifestEntry
                ).bufferedReader(Charsets.UTF_8).use {
                    JSONObject(it.readText())
                }

                val device = manifest.optString("device")
                val model = manifest.optString("model")
                val width = manifest.optInt("width", -1)
                val height = manifest.optInt("height", -1)
                val pixelFormat = manifest.optString("pixelFormat")

                if (device != "REDMI Watch 6 Lite" &&
                    device != DEVICE_NAME
                ) {
                    return failure("不支援的裝置：$device")
                }

                if (model != "M2565W1") {
                    return failure("裝置型號不符：$model")
                }

                if (width != WIDTH || height != HEIGHT) {
                    return failure(
                        "解析度錯誤：${width}×${height}。"
                    )
                }

                if (pixelFormat != "RGB565_LE_RAW") {
                    return failure(
                        "不支援的像素格式：$pixelFormat"
                    )
                }

                val frames = manifest.optJSONArray("frames")
                    ?: return failure("manifest 缺少 frames 清單。")

                if (frames.length() <= 0 ||
                    frames.length() > MAX_FRAMES
                ) {
                    return failure(
                        "影格數量不合法：${frames.length()}。"
                    )
                }

                val declaredCount = manifest.optInt(
                    "frameCount",
                    frames.length()
                )

                if (declaredCount != frames.length()) {
                    return failure("Manifest 影格數量不一致。")
                }

                val frameData = mutableListOf<FrameData>()
                var totalRawBytes = 0L

                for (index in 0 until frames.length()) {
                    val item = frames.optJSONObject(index)
                        ?: return failure(
                            "第 ${index + 1} 個影格資料錯誤。"
                        )

                    val path = item.optString("file")

                    if (!path.startsWith("frames/") ||
                        path.contains('\\') ||
                        path.split("/").any { it == ".." }
                    ) {
                        return failure(
                            "影格路徑不合法：$path"
                        )
                    }

                    val entry = inputZip.getEntry(path)
                        ?: return failure(
                            "找不到影格：$path"
                        )

                    if (entry.isDirectory) {
                        return failure("影格不是檔案：$path")
                    }

                    if (entry.size != MAX_FRAME_BYTES.toLong()) {
                        return failure(
                            "$path 大小錯誤，預期 " +
                                "$MAX_FRAME_BYTES bytes，" +
                                "實際 ${entry.size} bytes。"
                        )
                    }

                    totalRawBytes += entry.size

                    if (totalRawBytes > MAX_TOTAL_BYTES) {
                        return failure("影格總容量超過 100 MB。")
                    }

                    val raw = inputZip.getInputStream(entry).use {
                        it.readBytes()
                    }

                    if (raw.size != MAX_FRAME_BYTES) {
                        return failure(
                            "$path 讀取長度不正確。"
                        )
                    }

                    val timeMs = item.optInt("timeMs", 0)
                    val durationMs = item.optInt(
                        "durationMs",
                        67
                    ).coerceIn(1, 10000)

                    frameData.add(
                        FrameData(
                            index = index,
                            raw = raw,
                            timeMs = timeMs.coerceAtLeast(0),
                            durationMs = durationMs
                        )
                    )
                }

                val fpsText = manifest.optString("fps", "15")
                val frameRate = parseFrameRate(
                    fpsText,
                    frameData
                )

                outputZip.parentFile?.mkdirs()

                ZipOutputStream(
                    FileOutputStream(outputZip)
                ).use { output ->

                    val frameJson = org.json.JSONArray()

                    for (frame in frameData) {
                        val png = convertFrame(frame.raw)
                            ?: throw IOException(
                                "第 ${frame.index + 1} 幀 PNG 轉換失敗。"
                            )

                        val framePath = String.format(
                            java.util.Locale.US,
                            "frames/frame_%04d.png",
                            frame.index + 1
                        )

                        output.putNextEntry(ZipEntry(framePath))
                        output.write(png)
                        output.closeEntry()

                        frameJson.put(
                            JSONObject().apply {
                                put("index", frame.index)
                                put("file", framePath)
                                put("width", WIDTH)
                                put("height", HEIGHT)
                                put("size", png.size)
                            }
                        )
                    }

                    val project = JSONObject().apply {
                        put(
                            "format",
                            "REDMI_DYNAMIC_WATCH_PROJECT"
                        )
                        put("version", 1)
                        put("deviceType", DEVICE_TYPE)

                        put(
                            "device",
                            JSONObject().apply {
                                put("name", DEVICE_NAME)
                                put("width", WIDTH)
                                put("height", HEIGHT)
                            }
                        )

                        put(
                            "watchface",
                            JSONObject().apply {
                                put(
                                    "name",
                                    sourceZip.nameWithoutExtension
                                        .take(60)
                                        .ifBlank { "RDW Watchface" }
                                )
                                put(
                                    "author",
                                    "REDMI Dynamic Watch"
                                )
                                put(
                                    "description",
                                    "Converted from RDW RGB565 assets"
                                )
                            }
                        )

                        put(
                            "animation",
                            JSONObject().apply {
                                put("enabled", frameData.size > 1)
                                put("frameRate", frameRate)
                                put("loop", true)
                                put("frameCount", frameData.size)
                                put(
                                    "frameDurationMs",
                                    (1000 / frameRate).coerceAtLeast(1)
                                )
                            }
                        )

                        put("frames", frameJson)
                    }

                    val projectManifest = JSONObject().apply {
                        put("application", "REDMI Dynamic Watch")
                        put("projectVersion", 1)
                        put("deviceType", DEVICE_TYPE)
                        put("deviceName", DEVICE_NAME)
                        put("resolution", "410x502")
                        put(
                            "watchfaceName",
                            sourceZip.nameWithoutExtension
                        )
                        put("frameCount", frameData.size)
                        put("frameRate", frameRate)
                        put("generatedAt", System.currentTimeMillis())
                        put("compilerStatus", "NOT_COMPILED")
                        put(
                            "sourceFormat",
                            "RGB565_LE_RAW"
                        )
                    }

                    addText(
                        output,
                        "project.json",
                        project.toString(2)
                    )

                    addText(
                        output,
                        "manifest.json",
                        projectManifest.toString(2)
                    )
                }

                ConvertResult(
                    success = true,
                    frameCount = frameData.size,
                    message = "RDW 資源轉換成功。"
                )
            }

        } catch (e: Exception) {
            outputZip.delete()
            failure(
                "RDW 轉換失敗：" +
                    (e.message ?: "未知錯誤")
            )
        }
    }

    private data class FrameData(
        val index: Int,
        val raw: ByteArray,
        val timeMs: Int,
        val durationMs: Int
    )

    private fun convertFrame(raw: ByteArray): ByteArray? {
        if (raw.size != MAX_FRAME_BYTES) return null

        val pixels = IntArray(WIDTH * HEIGHT)

        for (i in pixels.indices) {
            val low = raw[i * 2].toInt() and 0xFF
            val high = raw[i * 2 + 1].toInt() and 0xFF

            val value = low or (high shl 8)

            val r5 = (value shr 11) and 0x1F
            val g6 = (value shr 5) and 0x3F
            val b5 = value and 0x1F

            val red = (r5 * 255 + 15) / 31
            val green = (g6 * 255 + 31) / 63
            val blue = (b5 * 255 + 15) / 31

            pixels[i] =
                (0xFF shl 24) or
                (red shl 16) or
                (green shl 8) or
                blue
        }

        val bitmap = Bitmap.createBitmap(
            pixels,
            WIDTH,
            HEIGHT,
            Bitmap.Config.ARGB_8888
        )

        return try {
            ByteArrayOutputStream().use { output ->
                if (!bitmap.compress(
                        Bitmap.CompressFormat.PNG,
                        100,
                        output
                    )
                ) {
                    return null
                }

                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun parseFrameRate(
        value: String,
        frames: List<FrameData>
    ): Int {
        val parsed = value.toIntOrNull()

        if (parsed != null && parsed in 1..60) {
            return parsed
        }

        val average = frames
            .map { it.durationMs }
            .average()

        if (!average.isFinite() || average <= 0.0) {
            return 15
        }

        return (1000.0 / average)
            .toInt()
            .coerceIn(1, 60)
    }

    private fun addText(
        zip: ZipOutputStream,
        path: String,
        value: String
    ) {
        zip.putNextEntry(ZipEntry(path))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun failure(message: String) =
        ConvertResult(
            success = false,
            frameCount = 0,
            message = message
        )
}
