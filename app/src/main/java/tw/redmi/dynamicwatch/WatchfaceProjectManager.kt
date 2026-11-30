
package tw.redmi.dynamicwatch

import java.io.File

/**
 * REDMI Dynamic Watch
 *
 * 錶盤專案管理器
 *
 * 負責：
 * - 建立錶盤專案
 * - 匯入 ZIP / RDWPROJ 專案
 * - 驗證專案
 * - 列出專案
 * - 讀取專案資訊
 * - 刪除專案
 *
 * 所有儲存的專案統一使用 ZIP 格式，
 * 確保與 WatchfaceProjectValidator 相容。
 *
 * 注意：
 * 專案 ZIP 不等於手錶可安裝的錶盤檔案。
 */
class WatchfaceProjectManager(
    private val rootDirectory: File
) {

    companion object {
        private const val PROJECT_DIRECTORY = "projects"
        private const val PROJECT_EXTENSION = ".zip"
        private const val MAX_IMPORT_SIZE =
            100L * 1024L * 1024L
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
     * 建立新錶盤專案。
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

        val generated = generator.generate(
            framesDirectory = framesDirectory,
            outputFile = outputFile,
            config = config
        )

        if (!generated.success) {
            outputFile.delete()

            return ManagerResult(
                success = false,
                message = generated.message
            )
        }

        val validation = validator.validate(outputFile)

        if (!validation.valid) {
            outputFile.delete()

            return ManagerResult(
                success = false,
                validation = validation,
                message = "專案建立後驗證失敗：${validation.message}"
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
                outputFile.delete()
                "專案已建立，但讀取專案資訊失敗。"
            }
        )
    }

    /**
     * 匯入 ZIP 或 RDWPROJ 專案。
     *
     * 匯入後統一儲存為 ZIP，
     * 避免副檔名與驗證器不相容。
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

        val extension = sourceFile.extension.lowercase()

        if (extension != "zip" && extension != "rdwproj") {
            return ManagerResult(
                success = false,
                message = "只支援 ZIP / RDWPROJ 專案。"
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
            "import_${System.currentTimeMillis()}.zip"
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

            // 先驗證暫存 ZIP。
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
            ).ifBlank {
                "watchface"
            }

            val destination = createUniqueFile(safeName)

            // 將已驗證的暫存檔移至正式位置。
            val moved = temporaryFile.renameTo(destination)

            if (!moved) {
                temporaryFile.copyTo(
                    target = destination,
                    overwrite = false
                )

                temporaryFile.delete()
            }

            val managed = buildManagedProject(destination)

            if (managed == null) {
                destination.delete()

                return ManagerResult(
                    success = false,
                    validation = validation,
                    message = "匯入後無法讀取專案資訊。"
                )
            }

            return ManagerResult(
                success = true,
                project = managed,
                validation = validation,
                message = "錶盤專案匯入成功。"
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
            project = if (validation.valid) {
                buildManagedProject(file)
            } else {
                null
            },
            validation = validation,
            message = validation.message
        )
    }

    /**
     * 取得指定專案。
     */
    fun getProject(
        projectId: String
    ): ManagedProject? {

        val file = findProjectFile(projectId) ?: return null

        return buildManagedProject(file)
    }

    /**
     * 列出所有有效專案。
     */
    fun listProjects(): List<ManagedProject> {

        if (!initialize()) {
            return emptyList()
        }

        val files = projectDirectory.listFiles()
            ?.filter {
                it.isFile &&
                    it.extension.equals("zip", true)
            }
            ?.sortedByDescending {
                it.lastModified()
            }
            ?: emptyList()

        return files.mapNotNull {
            buildManagedProject(it)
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
                message = "刪除失敗：${e.message ?: "未知錯誤"}"
            )
        }
    }

    /**
     * 取得有效專案數量。
     */
    fun getProjectCount(): Int {
        return listProjects().size
    }

    /**
     * 取得有效專案總容量。
     */
    fun getTotalStorageBytes(): Long {
        return listProjects().sumOf {
            it.fileSize
        }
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
     * 安全查找專案。
     */
    private fun findProjectFile(
        projectId: String
    ): File? {

        if (
            projectId.isBlank() ||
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

        val candidate = File(
            projectDirectory,
            "$projectId$PROJECT_EXTENSION"
        )

        return try {
            if (
                candidate.exists() &&
                candidate.isFile &&
                candidate.canonicalFile.parentFile ==
                    projectDirectory.canonicalFile
            ) {
                candidate
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 建立不重複的 ZIP 檔案。
     */
    private fun createUniqueFile(
        name: String
    ): File {

        val baseName = sanitizeName(name)
            .ifBlank {
                "watchface"
            }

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
     * 清理專案名稱。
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
