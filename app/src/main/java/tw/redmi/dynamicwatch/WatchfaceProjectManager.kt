
package tw.redmi.dynamicwatch

import java.io.File
import java.io.IOException

/**
 * REDMI Dynamic Watch
 *
 * 錶盤專案管理器
 *
 * 整合：
 * - WatchfaceProjectGenerator
 * - WatchfaceProjectValidator
 *
 * 負責專案建立、匯入、驗證、查詢及刪除。
 *
 * 注意：
 * 專案 ZIP 不等於手錶可安裝的錶盤檔案。
 */
class WatchfaceProjectManager(
    private val rootDirectory: File
) {

    companion object {
        private const val PROJECT_DIRECTORY = "projects"
        private const val PROJECT_EXTENSION = ".rdwproj"
        private const val MAX_IMPORT_SIZE = 100L * 1024L * 1024L
    }

    private val generator = WatchfaceProjectGenerator()
    private val validator = WatchfaceProjectValidator()

    data class ManagedProject(
        val id: String,
        val name: String,
        val file: File,
        val fileSize: Long,
        val frameCount: Int,
        val frameRate: Int,
        val valid: Boolean
    )

    data class ManagerResult(
        val success: Boolean,
        val project: ManagedProject? = null,
        val validation: WatchfaceProjectValidator.ValidationResult? = null,
        val message: String
    )

    /**
     * 專案儲存資料夾。
     */
    private val projectDirectory: File
        get() = File(rootDirectory, PROJECT_DIRECTORY)

    /**
     * 初始化專案儲存環境。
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
     * 建立新專案。
     *
     * framesDirectory 必須包含 410×502 PNG。
     */
    fun createProject(
        framesDirectory: File,
        config: WatchfaceProjectGenerator.ProjectConfig
    ): ManagerResult {

        if (!initialize()) {
            return ManagerResult(
                success = false,
                message = "無法建立專案儲存資料夾。"
            )
        }

        val safeName = sanitizeName(config.name)

        if (safeName.isBlank()) {
            return ManagerResult(
                success = false,
                message = "專案名稱不合法。"
            )
        }

        val outputFile = createUniqueFile(safeName)

        val generatorResult = generator.generate(
            framesDirectory = framesDirectory,
            outputFile = outputFile,
            config = config
        )

        if (!generatorResult.success) {
            return ManagerResult(
                success = false,
                message = generatorResult.message
            )
        }

        val validation = validator.validate(outputFile)

        if (!validation.valid) {
            outputFile.delete()

            return ManagerResult(
                success = false,
                validation = validation,
                message = "專案建立後驗證失敗。"
            )
        }

        val managed = buildManagedProject(outputFile)

        return ManagerResult(
            success = managed != null,
            project = managed,
            validation = validation,
            message = if (managed != null) {
                "錶盤專案建立成功。"
            } else {
                "專案已建立，但讀取專案資訊失敗。"
            }
        )
    }

    /**
     * 匯入外部專案 ZIP。
     *
     * 匯入前會先檢查檔案大小，
     * 再複製到 App 專屬資料夾並驗證。
     */
    fun importProject(
        sourceFile: File
    ): ManagerResult {

        if (!initialize()) {
            return ManagerResult(
                success = false,
                message = "無法建立專案儲存資料夾。"
            )
        }

        if (!sourceFile.exists() || !sourceFile.isFile) {
            return ManagerResult(
                success = false,
                message = "找不到要匯入的檔案。"
            )
        }

        if (!sourceFile.extension.equals("zip", true) &&
            !sourceFile.extension.equals("rdwproj", true)
        ) {
            return ManagerResult(
                success = false,
                message = "只支援 ZIP 錶盤專案。"
            )
        }

        if (sourceFile.length() <= 0L) {
            return ManagerResult(
                success = false,
                message = "匯入檔案是空的。"
            )
        }

        if (sourceFile.length() > MAX_IMPORT_SIZE) {
            return ManagerResult(
                success = false,
                message = "專案超過 100 MB，拒絕匯入。"
            )
        }

        val temporaryFile = File(
            projectDirectory,
            "import_${System.currentTimeMillis()}.tmp"
        )

        try {
            sourceFile.inputStream().use { input ->
                temporaryFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            if (temporaryFile.length() <= 0L) {
                temporaryFile.delete()

                return ManagerResult(
                    success = false,
                    message = "檔案複製失敗。"
                )
            }

            val validation = validator.validate(temporaryFile)

            if (!validation.valid) {
                temporaryFile.delete()

                return ManagerResult(
                    success = false,
                    validation = validation,
                    message = validation.message
                )
            }

            val safeName = sanitizeName(
                validation.projectName.ifBlank {
                    sourceFile.nameWithoutExtension
                }
            )

            val destination = createUniqueFile(safeName)

            if (!temporaryFile.renameTo(destination)) {
                temporaryFile.copyTo(
                    destination,
                    overwrite = false
                )
                temporaryFile.delete()
            }

            val managed = buildManagedProject(destination)

            return ManagerResult(
                success = managed != null,
                project = managed,
                validation = validation,
                message = if (managed != null) {
                    "錶盤專案匯入成功。"
                } else {
                    "專案已匯入，但讀取資訊失敗。"
                }
            )

        } catch (e: Exception) {
            temporaryFile.delete()

            return ManagerResult(
                success = false,
                message = "匯入失敗：${e.message ?: "未知錯誤"}"
            )
        }
    }

    /**
     * 驗證指定專案。
     */
    fun validateProject(
        projectId: String
    ): ManagerResult {

        val file = findProjectFile(projectId)
            ?: return ManagerResult(
                success = false,
                message = "找不到指定專案。"
            )

        val validation = validator.validate(file)

        return ManagerResult(
            success = validation.valid,
            project = buildManagedProject(file),
            validation = validation,
            message = validation.message
        )
    }

    /**
     * 取得專案資訊。
     */
    fun getProject(
        projectId: String
    ): ManagedProject? {

        val file = findProjectFile(projectId) ?: return null

        return buildManagedProject(file)
    }

    /**
     * 列出所有專案。
     *
     * 只列出能通過驗證的專案。
     */
    fun listProjects(): List<ManagedProject> {

        if (!initialize()) {
            return emptyList()
        }

        val files = projectDirectory.listFiles()
            ?.filter {
                it.isFile &&
                    (
                        it.extension.equals("zip", true) ||
                            it.extension.equals("rdwproj", true)
                        )
            }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()

        return files.mapNotNull { file ->
            buildManagedProject(file)
        }
    }

    /**
     * 刪除指定專案。
     */
    fun deleteProject(
        projectId: String
    ): ManagerResult {

        val file = findProjectFile(projectId)
            ?: return ManagerResult(
                success = false,
                message = "找不到指定專案。"
            )

        return try {
            val deleted = file.delete()

            ManagerResult(
                success = deleted,
                message = if (deleted) {
                    "專案已刪除。"
                } else {
                    "無法刪除專案。"
                }
            )
        } catch (e: Exception) {
            ManagerResult(
                success = false,
                message = "刪除失敗：${e.message}"
            )
        }
    }

    /**
     * 取得專案數量。
     */
    fun getProjectCount(): Int {
        return listProjects().size
    }

    /**
     * 取得專案總儲存空間。
     */
    fun getTotalStorageBytes(): Long {
        return listProjects().sumOf { it.fileSize }
    }

    /**
     * 建立專案資料物件。
     */
    private fun buildManagedProject(
        file: File
    ): ManagedProject? {

        val info = validator.readProjectInfo(file)
            ?: return null

        return ManagedProject(
            id = file.nameWithoutExtension,
            name = info.name,
            file = file,
            fileSize = file.length(),
            frameCount = info.frameCount,
            frameRate = info.frameRate,
            valid = true
        )
    }

    /**
     * 使用安全的專案 ID 查找檔案。
     */
    private fun findProjectFile(
        projectId: String
    ): File? {

        if (projectId.isBlank()) {
            return null
        }

        if (
            projectId.contains("/") ||
            projectId.contains("\\") ||
            projectId == "." ||
            projectId == ".."
        ) {
            return null
        }

        if (!initialize()) {
            return null
        }

        val candidates = listOf(
            File(projectDirectory, "$projectId$PROJECT_EXTENSION"),
            File(projectDirectory, "$projectId.zip")
        )

        return candidates.firstOrNull {
            it.exists() && it.isFile &&
                it.canonicalFile.parentFile ==
                projectDirectory.canonicalFile
        }
    }

    /**
     * 產生不重複的專案檔名。
     */
    private fun createUniqueFile(
        name: String
    ): File {

        val baseName = sanitizeName(name)
            .ifBlank { "watchface" }

        var candidate = File(
            projectDirectory,
            "$baseName$PROJECT_EXTENSION"
        )

        var index = 1

        while (candidate.exists()) {
            candidate = File(
                projectDirectory,
                "${baseName}_$index$PROJECT_EXTENSION"
            )
            index++
        }

        return candidate
    }

    /**
     * 清理檔名，避免路徑注入及特殊字元。
     */
    private fun sanitizeName(
        name: String
    ): String {

        return name.trim()
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .replace(Regex("\\s+"), "_")
            .take(60)
            .trim('_')
    }
}
