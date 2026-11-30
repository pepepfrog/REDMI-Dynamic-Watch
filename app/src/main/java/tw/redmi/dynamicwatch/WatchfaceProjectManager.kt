
package tw.redmi.dynamicwatch

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipFile

/**
 * REDMI Dynamic Watch
 *
 * 錶盤專案管理器
 *
 * 負責：
 * 1. 建立專案
 * 2. 匯入 ZIP 專案
 * 3. 驗證專案
 * 4. 列出專案
 * 5. 讀取專案資訊
 * 6. 刪除專案
 * 7. 統計儲存空間
 *
 * 注意：
 * 這裡管理的是專案 ZIP，
 * 並非手錶可直接安裝的錶盤檔案。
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

    /**
     * 初始化專案儲存資料夾。
     */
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
     * 匯入 ZIP 專案。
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
            return failure("目前只支援 ZIP 專案檔。")
        }

        if (sourceFile.length() <= 0L) {
            return failure("匯入檔案是空的。")
        }

        if (sourceFile.length() > MAX_IMPORT_SIZE) {
            return failure("匯入檔案超過 100 MB 限制。")
        }

        // 確認來源確實是有效 ZIP，且包含必要檔案。
        try {
            ZipFile(sourceFile).use { zip ->
                if (zip.getEntry("project.json") == null ||
                    zip.getEntry("manifest.json") == null
                ) {
                    return failure("ZIP 缺少專案必要檔案。")
                }
            }
        } catch (_: Exception) {
            return failure("匯入檔案不是有效的 ZIP。")
        }

        // 建立唯一暫存檔，副檔名必須是 .zip。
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
            // 複製來源檔案。
            FileInputStream(sourceFile).use { input ->
                FileOutputStream(temporaryFile).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }

            // 再次檢查暫存檔大小。
            if (temporaryFile.length() <= 0L ||
                temporaryFile.length() > MAX_IMPORT_SIZE
            ) {
                return failure("暫存檔大小不正確。")
            }

            // 驗證專案內容。
            val validation = validator.validate(temporaryFile)

            if (!validation.valid) {
                return failure(
                    "專案驗證失敗：" +
                        validation.errors.joinToString("；")
                )
            }

            // 產生正式專案檔名。
            val projectName = validation.projectName.ifBlank {
                sourceFile.nameWithoutExtension
            }

            destination = createUniqueFile(projectName)

            // 優先使用重新命名，失敗時改用複製。
            if (!temporaryFile.renameTo(destination)) {
                FileInputStream(temporaryFile).use { input ->
                    FileOutputStream(destination).use { output ->
                        input.copyTo(output)
                        output.fd.sync()
                    }
                }

                temporaryFile.delete()
            }

            // 驗證正式儲存的專案。
            val managed = buildManagedProject(destination)
                ?: return failure("匯入後無法讀取專案資訊。")

            return ManagerResult(
                success = true,
                project = managed,
                message = "專案匯入成功。"
            )

        } catch (e: Exception) {
            return failure(
                "匯入失敗：" +
                    (e.message ?: "未知錯誤")
            )

        } finally {
            // 清理暫存檔。
            if (temporaryFile.exists()) {
                temporaryFile.delete()
            }

            // 如果正式檔案建立失敗或驗證失敗，清理殘留檔案。
            if (destination != null &&
                destination.exists() &&
                buildManagedProject(destination) == null
            ) {
                destination.delete()
            }
        }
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
