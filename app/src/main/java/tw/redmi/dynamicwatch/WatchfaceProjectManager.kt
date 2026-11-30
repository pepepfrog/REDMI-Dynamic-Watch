
package tw.redmi.dynamicwatch

import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * REDMI Dynamic Watch
 *
 * 錶盤專案管理器
 *
 * 支援：
 * 1. 建立專案
 * 2. 匯入一般專案 ZIP
 * 3. 匯入 RDW RGB565 資源 ZIP 並自動轉換
 * 4. 驗證專案
 * 5. 列出、讀取及刪除專案
 * 6. 統計儲存空間
 *
 * 注意：
 * 專案 ZIP 並非手錶可直接安裝的錶盤檔案。
 */
class WatchfaceProjectManager(
    private val rootDirectory: File
) {

    companion object {
        private const val PROJECT_DIRECTORY = "projects"
        private const val MAX_IMPORT_SIZE = 100L * 1024L * 1024L
    }

    data class ManagedProject(
        val file: File,
        val name: String,
        val author: String,
        val description: String,
        val deviceName: String,
        val width: Int,
        val height: Int,
        val frameCount: Int,
        val frameRate: Int,
        val loop: Boolean,
        val compiled: Boolean,
        val fileSize: Long,
        val lastModified: Long
    )

    data class ManagerResult(
        val success: Boolean,
        val project: ManagedProject?,
        val message: String
    )

    private val projectDirectory: File
        get() = File(rootDirectory, PROJECT_DIRECTORY)

    private val generator = WatchfaceProjectGenerator()
    private val validator = WatchfaceProjectValidator()
    private val rdwConverter = RDWAssetProjectConverter()

    fun initialize(): Boolean {
        return try {
            if (!rootDirectory.exists()) {
                rootDirectory.mkdirs()
            }

            if (!rootDirectory.isDirectory) {
                return false
            }

            if (!projectDirectory.exists()) {
                projectDirectory.mkdirs()
            }

            projectDirectory.exists() &&
                projectDirectory.isDirectory

        } catch (_: Exception) {
            false
        }
    }

    /**
     * 建立新錶盤專案。
     */
    fun createProject(
        framesDirectory: File,
        config: WatchfaceProjectGenerator.ProjectConfig
    ): ManagerResult {

        if (!initialize()) {
            return failure("無法建立專案儲存資料夾。")
        }

        if (config.name.isBlank()) {
            return failure("錶盤名稱不可空白。")
        }

        val outputFile = createUniqueFile(config.name)

        val generated = generator.generate(
            framesDirectory = framesDirectory,
            outputFile = outputFile,
            config = config
        )

        if (!generated.success) {
            outputFile.delete()
            return failure(generated.message)
        }

        val validation = validator.validate(outputFile)

        if (!validation.valid) {
            outputFile.delete()

            return failure(
                "專案建立後驗證失敗：" +
                    validation.errors.joinToString("；")
            )
        }

        val managed = buildManagedProject(outputFile)
            ?: run {
                outputFile.delete()
                return failure("無法讀取新建立的專案資訊。")
            }

        return ManagerResult(
            success = true,
            project = managed,
            message = "專案建立成功，共 ${managed.frameCount} 個影格。"
        )
    }

    /**
     * 匯入一般專案 ZIP 或 RDW RGB565 資源 ZIP。
     */
    fun importProject(
        sourceFile: File
    ): ManagerResult {

        if (!initialize()) {
            return failure("無法建立專案儲存資料夾。")
        }

        if (!sourceFile.exists() || !sourceFile.isFile) {
            return failure("找不到要匯入的檔案。")
        }

        if (!sourceFile.extension.equals("zip", true)) {
            return failure("目前只支援 ZIP 檔案。")
        }

        if (sourceFile.length() <= 0L) {
            return failure("匯入檔案是空的。")
        }

        if (sourceFile.length() > MAX_IMPORT_SIZE) {
            return failure("匯入檔案超過 100 MB 限制。")
        }

        val importType = detectImportType(sourceFile)
            ?: return failure(
                "無法辨識 ZIP 格式。請確認檔案包含有效的專案資料，" +
                    "或是 REDMI Dynamic Watch 匯出的 RGB565 資源。"
            )

        val temporaryFile = try {
            File.createTempFile(
                "import_",
                ".zip",
                projectDirectory
            )
        } catch (e: Exception) {
            return failure(
                "無法建立匯入暫存檔：" +
                    (e.message ?: "未知錯誤")
            )
        }

        var destination: File? = null

        try {

            when (importType) {

                ImportType.PROJECT -> {
                    FileInputStream(sourceFile).use { input ->
                        FileOutputStream(temporaryFile).use { output ->
                            input.copyTo(output)
                            output.fd.sync()
                        }
                    }
                }

                ImportType.RDW_ASSETS -> {
                    val conversion = rdwConverter.convert(
                        sourceZip = sourceFile,
                        outputZip = temporaryFile
                    )

                    if (!conversion.success) {
                        return failure(conversion.message)
                    }

                    if (!temporaryFile.exists() ||
                        temporaryFile.length() <= 0L
                    ) {
                        return failure("RDW 轉換沒有產生有效專案檔。")
                    }
                }
            }

            if (!temporaryFile.exists() ||
                temporaryFile.length() <= 0L
            ) {
                return failure("匯入暫存檔是空的。")
            }

            // 驗證轉換後或複製後的專案 ZIP。
            val validation = validator.validate(temporaryFile)

            if (!validation.valid) {
                return failure(
                    "專案驗證失敗：" +
                        validation.errors.joinToString("；")
                )
            }

            val projectName = validation.projectName.ifBlank {
                sourceFile.nameWithoutExtension
            }

            destination = createUniqueFile(projectName)

            // 優先重新命名，失敗時使用複製。
            if (!temporaryFile.renameTo(destination)) {

                FileInputStream(temporaryFile).use { input ->
                    FileOutputStream(destination).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }

                temporaryFile.delete()
            }

            // 確認正式儲存的檔案可正常讀取。
            val managed = buildManagedProject(destination)
                ?: return failure("匯入後無法讀取專案資訊。")

            val message = when (importType) {
                ImportType.PROJECT ->
                    "專案匯入成功。"

                ImportType.RDW_ASSETS ->
                    "RDW 資源轉換及匯入成功，共 ${managed.frameCount} 個影格。"
            }

            return ManagerResult(
                success = true,
                project = managed,
                message = message
            )

        } catch (e: Exception) {

            return failure(
                "匯入失敗：" +
                    (e.message ?: "未知錯誤")
            )

        } finally {

            if (temporaryFile.exists()) {
                temporaryFile.delete()
            }

            // 只清理無效的正式檔案。
            val savedFile = destination

            if (savedFile != null &&
                savedFile.exists() &&
                buildManagedProject(savedFile) == null
            ) {
                savedFile.delete()
            }
        }
    }

    /**
     * 判斷 ZIP 類型。
     */
    private fun detectImportType(
        sourceFile: File
    ): ImportType? {

        return try {
            ZipFile(sourceFile).use { zip ->

                val projectEntry = zip.getEntry("project.json")
                val manifestEntry = zip.getEntry("manifest.json")

                if (manifestEntry == null) {
                    return null
                }

                // 一般專案 ZIP。
                if (projectEntry != null) {
                    return ImportType.PROJECT
                }

                // RDW RGB565 中間資源 ZIP。
                val manifest = zip.getInputStream(
                    manifestEntry
                ).bufferedReader(Charsets.UTF_8).use {
                    JSONObject(it.readText())
                }

                val pixelFormat = manifest.optString("pixelFormat")
                val model = manifest.optString("model")

                if (pixelFormat == "RGB565_LE_RAW" &&
                    model == "M2565W1"
                ) {
                    ImportType.RDW_ASSETS
                } else {
                    null
                }
            }

        } catch (_: Exception) {
            null
        }
    }

    private enum class ImportType {
        PROJECT,
        RDW_ASSETS
    }

    /**
     * 驗證指定專案。
     */
    fun validateProject(
        projectFile: File
    ): WatchfaceProjectValidator.ValidationResult {
        return validator.validate(projectFile)
    }

    /**
     * 依檔名取得專案。
     */
    fun getProject(
        fileName: String
    ): ManagedProject? {

        if (!initialize()) {
            return null
        }

        val safeName = File(fileName).name

        if (safeName != fileName) {
            return null
        }

        val file = File(projectDirectory, safeName)

        if (!file.exists() || !file.isFile) {
            return null
        }

        return buildManagedProject(file)
    }

    /**
     * 列出所有有效專案。
     */
    fun listProjects(): List<ManagedProject> {

        if (!initialize()) {
            return emptyList()
        }

        return projectDirectory
            .listFiles()
            ?.filter {
                it.isFile &&
                    it.extension.equals("zip", true)
            }
            ?.mapNotNull {
                buildManagedProject(it)
            }
            ?.sortedByDescending {
                it.lastModified
            }
            ?: emptyList()
    }

    /**
     * 刪除專案。
     */
    fun deleteProject(
        fileName: String
    ): Boolean {

        if (!initialize()) {
            return false
        }

        val safeName = File(fileName).name

        if (safeName != fileName) {
            return false
        }

        val file = File(projectDirectory, safeName)

        if (!file.exists() || !file.isFile) {
            return false
        }

        return file.delete()
    }

    /**
     * 取得有效專案數量。
     */
    fun getProjectCount(): Int {
        return listProjects().size
    }

    /**
     * 取得專案資料夾總容量。
     */
    fun getTotalStorageBytes(): Long {

        if (!initialize()) {
            return 0L
        }

        return projectDirectory
            .listFiles()
            ?.filter { it.isFile }
            ?.sumOf { it.length() }
            ?: 0L
    }

    /**
     * 將驗證通過的 ZIP 轉成管理資訊。
     */
    private fun buildManagedProject(
        file: File
    ): ManagedProject? {

        val validation = validator.validate(file)

        if (!validation.valid) {
            return null
        }

        val info = validator.readProjectInfo(file)
            ?: return null

        return ManagedProject(
            file = file,
            name = info.name,
            author = info.author,
            description = info.description,
            deviceName = info.deviceName,
            width = info.width,
            height = info.height,
            frameCount = info.frameCount,
            frameRate = info.frameRate,
            loop = info.loop,
            compiled = info.compiled,
            fileSize = file.length(),
            lastModified = file.lastModified()
        )
    }

    /**
     * 建立不重複的 ZIP 檔名。
     */
    private fun createUniqueFile(
        projectName: String
    ): File {

        val safeName = projectName
            .trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .take(60)
            .ifBlank { "Watchface" }

        var candidate = File(
            projectDirectory,
            "$safeName.zip"
        )

        var index = 1

        while (candidate.exists()) {
            candidate = File(
                projectDirectory,
                "${safeName}_$index.zip"
            )
            index++
        }

        return candidate
    }

    private fun failure(
        message: String
    ) = ManagerResult(
        success = false,
        project = null,
        message = message
    )
}
  while (candidate.exists()) {
            candidate = File(
                projectDirectory,
                "${safeName}_$index.zip"
            )
            index++
        }

        return candidate
    }

    private fun failure(
        message: String
    ) = ManagerResult(
        success = false,
        project = null,
        message = message
    )
}
