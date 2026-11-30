
package tw.redmi.dynamicwatch

import android.app.AlertDialog
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

class WatchfaceProjectActivity : ComponentActivity() {

    companion object {
        private const val MAX_IMPORT_SIZE = 100L * 1024L * 1024L
    }

    private lateinit var statusText: TextView
    private lateinit var projectList: LinearLayout
    private lateinit var importButton: Button

    private val manager by lazy {
        WatchfaceProjectManager(File(filesDir, "watchface_projects"))
    }

    private val openProject =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) importProject(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        refreshProjects()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }

        val title = TextView(this).apply {
            text = "錶盤專案管理"
            textSize = 24f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }

        val subtitle = TextView(this).apply {
            text = "REDMI Dynamic Watch · Redmi Watch 6 Lite"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        }

        importButton = Button(this).apply {
            text = "匯入錶盤專案 ZIP"
            setOnClickListener {
                openProject.launch(
                    arrayOf(
                        "application/zip",
                        "application/octet-stream",
                        "*/*"
                    )
                )
            }
        }

        val refreshButton = Button(this).apply {
            text = "重新整理專案列表"
            setOnClickListener { refreshProjects() }
        }

        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(14), 0, dp(12))
            setTextIsSelectable(true)
        }

        projectList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        val note = TextView(this).apply {
            text = "注意：目前管理的是本 App 專案 ZIP，並非可直接安裝到手錶的 .face、.bin 或其他安裝檔。匯入時會檢查裝置型號、解析度、影格清單及 PNG 標頭。"
            textSize = 13f
            setPadding(0, dp(18), 0, dp(12))
            setTextIsSelectable(true)
        }

        val backButton = Button(this).apply {
            text = "返回主畫面"
            setOnClickListener { finish() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(importButton)
        root.addView(refreshButton)
        root.addView(statusText)
        root.addView(projectList)
        root.addView(note)
        root.addView(backButton)

        setContentView(ScrollView(this).apply {
            addView(root)
        })
    }

    private fun importProject(uri: Uri) {
        importButton.isEnabled = false
        statusText.text = "正在匯入並驗證專案……"

        Thread {
            var tempFile: File? = null

            val resultText = try {
                val temp = File(
                    cacheDir,
                    "incoming_watchface_project.zip"
                )
                tempFile = temp

                val input = contentResolver.openInputStream(uri)
                    ?: throw IOException("無法讀取所選檔案。")

                input.use { source ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(32 * 1024)
                        var total = 0L

                        while (true) {
                            val count = source.read(buffer)
                            if (count < 0) break
                            if (count == 0) continue

                            total += count

                            if (total > MAX_IMPORT_SIZE) {
                                throw IOException("檔案超過 100 MB 上限。")
                            }

                            output.write(buffer, 0, count)
                        }
                    }
                }

                manager.importProject(temp).message

            } catch (e: Exception) {
                "匯入失敗：" + (e.message ?: "未知錯誤")

            } finally {
                tempFile?.delete()
            }

            runOnUiThread {
                importButton.isEnabled = true
                statusText.text = resultText
                refreshProjects()
            }
        }.start()
    }

    private fun refreshProjects() {
        projectList.removeAllViews()

        if (!manager.initialize()) {
            statusText.text = "無法初始化專案資料夾。"
            return
        }

        val projects = manager.listProjects()
        val totalBytes = manager.getTotalStorageBytes()

        statusText.text =
            "有效專案：" + projects.size +
            " 個\n佔用空間：" + formatBytes(totalBytes)

        if (projects.isEmpty()) {
            projectList.addView(TextView(this).apply {
                text = "目前沒有專案。請使用上方按鈕匯入 ZIP。"
                textSize = 14f
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }

        projects.forEachIndexed { index, project ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setBackgroundColor(0xFFF1F1F1.toInt())
            }

            val name = TextView(this).apply {
                text = (index + 1).toString() + ". " + project.name
                textSize = 17f
                setTextColor(0xFF111111.toInt())
            }

            val compiledText = if (project.compiled) {
                "已標記編譯"
            } else {
                "尚未編譯"
            }

            val details = TextView(this).apply {
                text = project.deviceName +
                    "\n解析度：" + project.width + " × " + project.height +
                    "\n影格：" + project.frameCount +
                    " · " + project.frameRate + " FPS" +
                    "\n大小：" + formatBytes(project.fileSize) +
                    "\n編譯狀態：" + compiledText
                textSize = 13f
                setTextColor(0xFF444444.toInt())
                setPadding(0, dp(6), 0, dp(6))
            }

            val detailButton = Button(this).apply {
                text = "查看 / 管理"
                setOnClickListener {
                    showProjectDetails(project.file.name)
                }
            }

            card.addView(name)
            card.addView(details)
            card.addView(detailButton)

            projectList.addView(
                card,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(10)
                }
            )
        }
    }

    private fun showProjectDetails(fileName: String) {
        val project = manager.getProject(fileName)

        if (project == null) {
            statusText.text = "無法讀取這個專案，請重新整理列表。"
            refreshProjects()
            return
        }

        val validation = manager.validateProject(project.file)

        val message = buildString {
            appendLine("名稱：" + project.name)
            appendLine("作者：" + project.author)
            appendLine("裝置：" + project.deviceName)
            appendLine("解析度：" + project.width + " × " + project.height)
            appendLine("影格數：" + project.frameCount)
            appendLine("幀率：" + project.frameRate + " FPS")
            appendLine("循環播放：" + if (project.loop) "是" else "否")
            appendLine("檔案大小：" + formatBytes(project.fileSize))
            appendLine()
            appendLine("驗證結果：" + validation.message)

            if (validation.warnings.isNotEmpty()) {
                appendLine()
                appendLine("注意事項：")
                validation.warnings.forEach {
                    appendLine("• " + it)
                }
            }

            if (validation.errors.isNotEmpty()) {
                appendLine()
                appendLine("錯誤：")
                validation.errors.forEach {
                    appendLine("• " + it)
                }
            }

            appendLine()
            append("檔案：" + project.file.name)
        }

        AlertDialog.Builder(this)
            .setTitle(project.name)
            .setMessage(message)
            .setPositiveButton("刪除專案") { _, _ ->
                confirmDelete(fileName)
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    private fun confirmDelete(fileName: String) {
        AlertDialog.Builder(this)
            .setTitle("刪除專案")
            .setMessage("確定要刪除這個專案 ZIP 嗎？此操作無法復原。")
            .setPositiveButton("刪除") { _, _ ->
                val deleted = manager.deleteProject(fileName)

                statusText.text = if (deleted) {
                    "專案已刪除。"
                } else {
                    "刪除失敗。"
                }

                refreshProjects()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.2f MB", mb)
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
