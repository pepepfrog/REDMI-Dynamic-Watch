
package tw.redmi.dynamicwatch

import org.json.JSONObject
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * REDMI Dynamic Watch
 *
 * 專案 ZIP 驗證器
 *
 * 驗證項目：
 * 1. ZIP 是否能正常讀取
 * 2. project.json / manifest.json 是否存在
 * 3. 專案格式及版本
 * 4. 裝置型號及螢幕解析度
 * 5. 動畫設定
 * 6. PNG 影格是否完整
 * 7. 影格索引及檔案路徑
 *
 * 注意：
 * 驗證通過不代表已經編譯成手錶可安裝的檔案。
 */
class WatchfaceProjectValidator {

    companion object {
        private const val EXPECTED_FORMAT =
            "REDMI_DYNAMIC_WATCH_PROJECT"

        private const val EXPECTED_VERSION = 1

        private const val DEVICE_TYPE = 66593

        private const val SCREEN_WIDTH = 410
        private const val SCREEN_HEIGHT = 502

        private const val PROJECT_FILE = "project.json"
        private const val MANIFEST_FILE = "manifest.json"
    }

    data class ValidationResult(
        val valid: Boolean,
        val projectName: String,
        val deviceName: String,
        val frameCount: Int,
        val frameRate: Int,
        val totalImageBytes: Long,
        val errors: List<String>,
        val warnings: List<String>,
        val message: String
    )

    data class ProjectInfo(
        val name: String,
        val author: String,
        val description: String,
        val deviceName: String,
        val width: Int,
        val height: Int,
        val frameCount: Int,
        val frameRate: Int,
        val loop: Boolean,
        val compiled: Boolean
    )

    /**
     * 驗證專案 ZIP。
     */
    fun validate(projectFile: File): ValidationResult {

        if (!projectFile.exists()) {
            return failure("找不到專案檔案。")
        }

        if (!projectFile.isFile) {
            return failure("指定路徑不是檔案。")
        }

        if (projectFile.length() <= 0L) {
            return failure("專案檔案是空的。")
        }

        if (!projectFile.extension.equals("zip", true)) {
            return failure("檔案格式錯誤，必須是 ZIP。")
        }

        return try {
            ZipFile(projectFile).use { zip ->

                validateZip(zip)
            }
        } catch (e: Exception) {
            failure(
                "無法讀取專案 ZIP：${e.message ?: "未知錯誤"}"
            )
        }
    }

    /**
     * 從有效專案讀取基本資訊。
     */
    fun readProjectInfo(
        projectFile: File
    ): ProjectInfo? {

        val result = validate(projectFile)

        if (!result.valid) {
            return null
        }

        return try {
            ZipFile(projectFile).use { zip ->

                val projectJson = readJson(
                    zip,
                    PROJECT_FILE
                ) ?: return null

                val device = projectJson.optJSONObject("device")
                    ?: return null

                val watchface =
                    projectJson.optJSONObject("watchface")
                        ?: return null

                val animation =
                    projectJson.optJSONObject("animation")
                        ?: return null

                val manifest = readJson(
                    zip,
                    MANIFEST_FILE
                ) ?: return null

                ProjectInfo(
                    name = watchface.optString("name"),
                    author = watchface.optString("author"),
                    description = watchface.optString("description"),
                    deviceName = device.optString("name"),
                    width = device.optInt("width"),
                    height = device.optInt("height"),
                    frameCount = animation.optInt("frameCount"),
                    frameRate = animation.optInt("frameRate"),
                    loop = animation.optBoolean("loop"),
                    compiled = manifest.optString(
                        "compilerStatus"
                    ) == "COMPILED"
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun validateZip(
        zip: ZipFile
    ): ValidationResult {

        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        val entries = mutableMapOf<String, java.util.zip.ZipEntry>()

        val enumeration = zip.entries()

        while (enumeration.hasMoreElements()) {
            val entry = enumeration.nextElement()

            if (entries.containsKey(entry.name)) {
                errors.add(
                    "ZIP 中存在重複檔案：${entry.name}"
                )
            } else {
                entries[entry.name] = entry
            }

            if (entry.name.contains('\\')) {
                errors.add(
                    "檔案路徑包含不合法字元：${entry.name}"
                )
            }

            if (entry.name.split("/").any { it == ".." }) {
                errors.add(
                    "檔案路徑包含不安全的目錄：${entry.name}"
                )
            }
        }

        if (errors.isNotEmpty()) {
            return result(
                false,
                errors,
                warnings
            )
        }

        if (!entries.containsKey(PROJECT_FILE)) {
            errors.add("缺少 project.json。")
        }

        if (!entries.containsKey(MANIFEST_FILE)) {
            errors.add("缺少 manifest.json。")
        }

        if (errors.isNotEmpty()) {
            return result(
                false,
                errors,
                warnings
            )
        }

        val projectJson = readJson(zip, PROJECT_FILE)

        if (projectJson == null) {
            errors.add("project.json 格式錯誤或無法讀取。")

            return result(
                false,
                errors,
                warnings
            )
        }

        val manifestJson = readJson(zip, MANIFEST_FILE)

        if (manifestJson == null) {
            errors.add("manifest.json 格式錯誤或無法讀取。")

            return result(
                false,
                errors,
                warnings
            )
        }

        // 檢查專案格式

        val format = projectJson.optString("format")

        if (format != EXPECTED_FORMAT) {
            errors.add("不支援的專案格式：$format")
        }

        val version = projectJson.optInt("version", -1)

        if (version != EXPECTED_VERSION) {
            errors.add(
                "不支援的專案版本：$version"
            )
        }

        // 檢查裝置

        val deviceType = projectJson.optInt(
            "deviceType",
            -1
        )

        if (deviceType != DEVICE_TYPE) {
            errors.add(
                "裝置類型錯誤，預期 $DEVICE_TYPE，實際 $deviceType。"
            )
        }

        val device = projectJson.optJSONObject("device")

        if (device == null) {
            errors.add("缺少 device 設定。")
        } else {

            val deviceName = device.optString("name")

            if (deviceName != "Redmi Watch 6 Lite") {
                errors.add(
                    "不支援的裝置名稱：$deviceName"
                )
            }

            val width = device.optInt("width", -1)
            val height = device.optInt("height", -1)

            if (
                width != SCREEN_WIDTH ||
                height != SCREEN_HEIGHT
            ) {
                errors.add(
                    "螢幕解析度錯誤，預期 " +
                        "${SCREEN_WIDTH}×${SCREEN_HEIGHT}，" +
                        "實際 ${width}×${height}。"
                )
            }
        }

        // 檢查錶盤資訊

        val watchface = projectJson.optJSONObject("watchface")

        if (watchface == null) {
            errors.add("缺少 watchface 設定。")
        } else {
            if (watchface.optString("name").isBlank()) {
                errors.add("錶盤名稱不可空白。")
            }
        }

        // 檢查動畫資訊

        val animation = projectJson.optJSONObject("animation")

        var frameRate = 0
        var declaredFrameCount = 0

        if (animation == null) {
            errors.add("缺少 animation 設定。")
        } else {

            frameRate = animation.optInt(
                "frameRate",
                -1
            )

            declaredFrameCount = animation.optInt(
                "frameCount",
                -1
            )

            if (frameRate !in 1..60) {
                errors.add(
                    "FPS 不合法：$frameRate"
                )
            }

            if (declaredFrameCount <= 0) {
                errors.add("影格數量必須大於零。")
            }

            val frameDuration = animation.optInt(
                "frameDurationMs",
                -1
            )

            if (frameDuration <= 0) {
                errors.add("影格播放時間不合法。")
            }

            val enabled = animation.optBoolean(
                "enabled",
                false
            )

            if (enabled != (declaredFrameCount > 1)) {
                warnings.add(
                    "動畫 enabled 設定與影格數量不一致。"
                )
            }
        }

        // 檢查影格清單

        val frames = projectJson.optJSONArray("frames")

        if (frames == null) {
            errors.add("缺少 frames 影格清單。")

            return result(
                false,
                errors,
                warnings
            )
        }

        if (frames.length() != declaredFrameCount) {
            errors.add(
                "影格數量不一致：JSON 宣告 " +
                    "$declaredFrameCount，實際清單 ${frames.length()}。"
            )
        }

        val usedPaths = mutableSetOf<String>()

        var totalImageBytes = 0L

        for (index in 0 until frames.length()) {

            val frame = frames.optJSONObject(index)

            if (frame == null) {
                errors.add(
                    "第 ${index + 1} 個影格資料格式錯誤。"
                )
                continue
            }

            val frameIndex = frame.optInt(
                "index",
                -1
            )

            if (frameIndex != index) {
                errors.add(
                    "影格索引錯誤：預期 $index，實際 $frameIndex。"
                )
            }

            val path = frame.optString("file")

            if (
                !path.startsWith("frames/") ||
                path.contains('\\') ||
                path.split("/").any { it == ".." }
            ) {
                errors.add(
                    "影格路徑不合法：$path"
                )
                continue
            }

            if (!usedPaths.add(path)) {
                errors.add(
                    "影格清單中有重複路徑：$path"
                )
                continue
            }

            val entry = entries[path]

            if (entry == null || entry.isDirectory) {
                errors.add(
                    "找不到影格檔案：$path"
                )
                continue
            }

            val dimensions = zip.getInputStream(entry).use {
                readPngDimensions(it)
            }

            if (dimensions == null) {
                errors.add(
                    "PNG 檔案損壞或格式錯誤：$path"
                )
                continue
            }

            val (width, height) = dimensions

            if (
                width != SCREEN_WIDTH ||
                height != SCREEN_HEIGHT
            ) {
                errors.add(
                    "$path 尺寸錯誤：${width}×${height}。"
                )
            }

            val declaredWidth = frame.optInt("width", -1)
            val declaredHeight = frame.optInt("height", -1)

            if (
                declaredWidth != width ||
                declaredHeight != height
            ) {
                errors.add(
                    "$path 的 JSON 尺寸資訊與實際圖片不一致。"
                )
            }

            val declaredSize = frame.optLong("size", -1)

            if (
                declaredSize >= 0 &&
                entry.size >= 0 &&
                declaredSize != entry.size
            ) {
                warnings.add(
                    "$path 的檔案大小資訊與 ZIP 實際大小不同。"
                )
            }

            if (entry.size > 0) {
                totalImageBytes += entry.size
            }
        }

        // 檢查 Manifest

        val manifestDeviceType = manifestJson.optInt(
            "deviceType",
            -1
        )

        if (manifestDeviceType != DEVICE_TYPE) {
            errors.add(
                "Manifest 裝置類型與專案不一致。"
            )
        }

        val manifestResolution = manifestJson.optString(
            "resolution"
        )

        if (manifestResolution != "410x502") {
            errors.add(
                "Manifest 解析度資訊錯誤。"
            )
        }

        val compilerStatus = manifestJson.optString(
            "compilerStatus"
        )

        if (compilerStatus != "COMPILED") {
            warnings.add(
                "目前只有專案 ZIP，尚未編譯成手錶可安裝的錶盤檔案。"
            )
        }

        val valid = errors.isEmpty()

        return ValidationResult(
            valid = valid,
            projectName = watchface?.optString("name") ?: "",
            deviceName = device?.optString("name") ?: "",
            frameCount = frames.length(),
            frameRate = frameRate,
            totalImageBytes = totalImageBytes,
            errors = errors,
            warnings = warnings,
            message = if (valid) {
                "專案驗證通過。"
            } else {
                "專案驗證失敗，發現 ${errors.size} 個問題。"
            }
        )
    }

    private fun readJson(
        zip: ZipFile,
        name: String
    ): JSONObject? {

        return try {
            val entry = zip.getEntry(name) ?: return null

            zip.getInputStream(entry).bufferedReader(
                Charsets.UTF_8
            ).use { reader ->

                JSONObject(reader.readText())
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 讀取 PNG 的實際尺寸。
     */
    private fun readPngDimensions(
        input: InputStream
    ): Pair<Int, Int>? {

        return try {
            val header = ByteArray(24)

            DataInputStream(input).readFully(header)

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

            val ihdr = String(
                header,
                12,
                4,
                Charsets.US_ASCII
            )

            if (ihdr != "IHDR") {
                return null
            }

            val width = readBigEndianInt(header, 16)
            val height = readBigEndianInt(header, 20)

            if (width <= 0 || height <= 0) {
                null
            } else {
                Pair(width, height)
            }

        } catch (_: Exception) {
            null
        }
    }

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

    private fun result(
        valid: Boolean,
        errors: List<String>,
        warnings: List<String>
    ): ValidationResult {

        return ValidationResult(
            valid = valid,
            projectName = "",
            deviceName = "Redmi Watch 6 Lite",
            frameCount = 0,
            frameRate = 0,
            totalImageBytes = 0L,
            errors = errors,
            warnings = warnings,
            message = if (valid) {
                "專案驗證通過。"
            } else {
                "專案驗證失敗。"
            }
        )
    }

    private fun failure(
        message: String
    ): ValidationResult {

        return ValidationResult(
            valid = false,
            projectName = "",
            deviceName = "Redmi Watch 6 Lite",
            frameCount = 0,
            frameRate = 0,
            totalImageBytes = 0L,
            errors = listOf(message),
            warnings = emptyList(),
            message = message
        )
    }
}
