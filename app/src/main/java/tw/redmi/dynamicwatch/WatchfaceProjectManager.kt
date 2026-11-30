
package tw.redmi.dynamicwatch

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * REDMI Dynamic Watch
 * Redmi Watch 6 Lite 專用錶盤專案產生器
 *
 * Device:
 *   Type       = 66593
 *   Width      = 410
 *   Height     = 502
 *
 * 注意：
 * 本類別產生的是專案描述與素材封裝，
 * 並非已驗證可直接安裝的 .face / .bin。
 */
class WatchfaceProjectGenerator {

    companion object {
        const val DEVICE_TYPE = 66593
        const val SCREEN_WIDTH = 410
        const val SCREEN_HEIGHT = 502
        const val PROJECT_VERSION = 1

        private const val PROJECT_FILE = "project.json"
        private const val MANIFEST_FILE = "manifest.json"
    }

    data class ProjectConfig(
        val name: String,
        val author: String = "REDMI Dynamic Watch",
        val description: String = "Custom watchface for Redmi Watch 6 Lite",
        val frameRate: Int = 15,
        val loop: Boolean = true
    )

    data class FrameInfo(
        val fileName: String,
        val index: Int,
        val width: Int,
        val height: Int,
        val size: Long
    )

    data class ProjectResult(
        val success: Boolean,
        val outputFile: File?,
        val frameCount: Int,
        val totalSize: Long,
        val message: String
    )

    fun generate(
        framesDirectory: File,
        outputFile: File,
        config: ProjectConfig
    ): ProjectResult {

        if (!framesDirectory.exists() ||
            !framesDirectory.isDirectory
        ) {
            return failure("找不到影格資料夾。")
        }

        if (config.name.isBlank()) {
            return failure("錶盤名稱不可空白。")
        }

        if (config.frameRate !in 1..60) {
            return failure("FPS 必須介於 1 至 60。")
        }

        val files = framesDirectory
            .listFiles()
            ?.filter {
                it.isFile &&
                    it.extension.equals("png", true)
            }
            ?.sortedBy { naturalSortKey(it.name) }
            ?: emptyList()

        if (files.isEmpty()) {
            return failure("沒有找到 PNG 影格。")
        }

        val frameInfos = mutableListOf<FrameInfo>()

        for ((index, file) in files.withIndex()) {
            val dimensions = readPngDimensions(file)
                ?: return failure(
                    "PNG 格式錯誤或無法讀取：${file.name}"
                )

            val (width, height) = dimensions

            if (
                width != SCREEN_WIDTH ||
                height != SCREEN_HEIGHT
            ) {
                return failure(
                    "${file.name} 尺寸為 ${width}×${height}，" +
                        "必須是 ${SCREEN_WIDTH}×${SCREEN_HEIGHT}。"
                )
            }

            frameInfos.add(
                FrameInfo(
                    fileName = file.name,
                    index = index,
                    width = width,
                    height = height,
                    size = file.length()
                )
            )
        }

        val totalSize = frameInfos.sumOf { it.size }

        val projectJson = buildProjectJson(
            config,
            frameInfos
        )

        val manifestJson = buildManifestJson(
            config,
            frameInfos,
            totalSize
        )

        try {
            outputFile.parentFile?.mkdirs()

            ZipOutputStream(
                FileOutputStream(outputFile)
            ).use { zip ->

                addTextEntry(
                    zip,
                    PROJECT_FILE,
                    projectJson
                )

                addTextEntry(
                    zip,
                    MANIFEST_FILE,
                    manifestJson
                )

                for (frame in frameInfos) {
                    val file = File(
                        framesDirectory,
                        frame.fileName
                    )

                    zip.putNextEntry(
                        ZipEntry("frames/${frame.fileName}")
                    )

                    file.inputStream().use { input ->
                        input.copyTo(zip)
                    }

                    zip.closeEntry()
                }
            }

            return ProjectResult(
                success = true,
                outputFile = outputFile,
                frameCount = frameInfos.size,
                totalSize = totalSize,
                message = "錶盤專案建立成功。"
            )

        } catch (e: Exception) {
            outputFile.delete()

            return failure(
                "建立專案失敗：${e.message}"
            )
        }
    }

    private fun buildProjectJson(
        config: ProjectConfig,
        frames: List<FrameInfo>
    ): String {

        val json = JSONObject()

        json.put("format", "REDMI_DYNAMIC_WATCH_PROJECT")
        json.put("version", PROJECT_VERSION)
        json.put("deviceType", DEVICE_TYPE)

        json.put(
            "device",
            JSONObject().apply {
                put("name", "Redmi Watch 6 Lite")
                put("width", SCREEN_WIDTH)
                put("height", SCREEN_HEIGHT)
            }
        )

        json.put(
            "watchface",
            JSONObject().apply {
                put("name", config.name)
                put("author", config.author)
                put("description", config.description)
            }
        )

        json.put(
            "animation",
            JSONObject().apply {
                put("enabled", frames.size > 1)
                put("frameRate", config.frameRate)
                put("loop", config.loop)
                put("frameCount", frames.size)
                put(
                    "frameDurationMs",
                    1000 / config.frameRate
                )
            }
        )

        val frameArray = JSONArray()

        frames.forEach { frame ->
            frameArray.put(
                JSONObject().apply {
                    put("index", frame.index)
                    put("file", "frames/${frame.fileName}")
                    put("width", frame.width)
                    put("height", frame.height)
                    put("size", frame.size)
                }
            )
        }

        json.put("frames", frameArray)

        return json.toString(2)
    }

    private fun buildManifestJson(
        config: ProjectConfig,
        frames: List<FrameInfo>,
        totalSize: Long
    ): String {

        return JSONObject().apply {
            put("application", "REDMI Dynamic Watch")
            put("projectVersion", PROJECT_VERSION)
            put("deviceType", DEVICE_TYPE)
            put("deviceName", "Redmi Watch 6 Lite")
            put("resolution", "${SCREEN_WIDTH}x${SCREEN_HEIGHT}")
            put("watchfaceName", config.name)
            put("frameCount", frames.size)
            put("frameRate", config.frameRate)
            put("totalImageBytes", totalSize)
            put("generatedAt", System.currentTimeMillis())
            put("compilerStatus", "NOT_COMPILED")
        }.toString(2)
    }

    private fun addTextEntry(
        zip: ZipOutputStream,
        name: String,
        content: String
    ) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(content.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    /**
     * 讀取 PNG 標頭並取得圖片尺寸。
     * 同時檢查 PNG signature 與 IHDR chunk。
     */
    private fun readPngDimensions(
        file: File
    ): Pair<Int, Int>? {

        return try {
            DataInputStream(file.inputStream()).use { input ->

                val header = ByteArray(24)
                input.readFully(header)

                val signature = byteArrayOf(
                    0x89.toByte(),
                    0x50,
                    0x4E,
                    0x47,
                    0x0D,
                    0x0A,
                    0x1A,
                    0x0A
                )

                if (
                    !header.copyOfRange(0, 8)
                        .contentEquals(signature)
                ) {
                    return null
                }

                val chunkType = String(
                    header.copyOfRange(12, 16),
                    Charsets.US_ASCII
                )

                if (chunkType != "IHDR") {
                    return null
                }

                val width = readBigEndianInt(
                    header,
                    16
                )

                val height = readBigEndianInt(
                    header,
                    20
                )

                if (width <= 0 || height <= 0) {
                    null
                } else {
                    Pair(width, height)
                }
            }

        } catch (_: Exception) {
            null
        }
    }

    /**
     * 正確讀取 PNG 的 Big Endian 32-bit 數值。
     */
    private fun readBigEndianInt(
        bytes: ByteArray,
        offset: Int
    ): Int {

        return (
            ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
            )
    }

    private fun naturalSortKey(
        name: String
    ): String {

        return name.lowercase()
            .replace(Regex("\\d+")) { match ->
                match.value.padStart(12, '0')
            }
    }

    private fun failure(
        message: String
    ) = ProjectResult(
        success = false,
        outputFile = null,
        frameCount = 0,
        totalSize = 0,
        message = message
    )
}
