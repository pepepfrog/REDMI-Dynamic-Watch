
package tw.redmi.dynamicwatch

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.IOException

class WatchfaceAnalyzerActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var statusText: TextView
    private lateinit var importButton: Button

    private val maxFileSize = 64L * 1024L * 1024L

    private val openBin =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? ->
            if (uri != null) analyzeFile(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(24))
        }

        val title = TextView(this).apply {
            text = "錶盤 BIN 分析器"
            textSize = 23f
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "REDMI Watch 6 Lite · M2565W1"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(20))
        }

        importButton = Button(this).apply {
            text = "選擇錶盤 BIN 檔案"
            setOnClickListener {
                openBin.launch(arrayOf("*/*"))
            }
        }

        val assetButton = Button(this).apply {
            text = "GIF 錶盤資源準備"
            setOnClickListener {
                startActivity(
                    Intent(
                        this@WatchfaceAnalyzerActivity,
                        WatchfaceAssetPreparationActivity::class.java
                    )
                )
            }
        }

        statusText = TextView(this).apply {
            text = "等待匯入檔案"
            textSize = 15f
            setPadding(0, dp(18), 0, dp(10))
        }

        resultText = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(8))
            text = """
                分析功能：
                • V2 / V3 標頭辨識
                • 錶盤 ID 與名稱
                • 預覽尺寸與資源區塊位置
                • 410 × 502 尺寸比例檢查
                • 原始檔案 HEX / ASCII 診斷

                GIF 資源準備：
                • GIF 影格抽取
                • 410 × 502 尺寸轉換
                • RGB565 little-endian 輸出
                • ZIP 資源中間包

                注意：
                格式辨識成功不代表已確認能安裝至手錶。
                本工具目前不會向手錶傳送資料。
            """.trimIndent()
        }

        val backButton = Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(importButton)
        root.addView(assetButton)
        root.addView(statusText)
        root.addView(resultText)
        root.addView(backButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun analyzeFile(uri: Uri) {
        importButton.isEnabled = false
        statusText.text = "正在讀取錶盤檔案……"
        resultText.text = ""

        Thread {
            try {
                val bytes = readLimited(uri)
                val report = WatchfaceFileAnalyzer.analyze(bytes)

                runOnUiThread {
                    statusText.text = if (report.recognized) {
                        "檔案分析完成：已辨識容器格式"
                    } else {
                        "檔案分析完成：無法辨識"
                    }

                    resultText.text = formatReport(report)
                    importButton.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "讀取失敗"
                    resultText.text =
                        "無法分析檔案：${e.message ?: "未知錯誤"}"
                    importButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun readLimited(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: throw IOException("無法開啟檔案。")

        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0L

            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) continue

                total += count

                if (total > maxFileSize) {
                    throw IOException("檔案超過 64 MB 上限。")
                }

                output.write(buffer, 0, count)
            }

            if (total == 0L) {
                throw IOException("檔案是空的。")
            }

            return output.toByteArray()
        }
    }

    private fun formatReport(
        report: WatchfaceFileAnalyzer.Report
    ): String {
        val preview = if (
            report.previewWidth != null &&
            report.previewHeight != null
        ) {
            "${report.previewWidth} × ${report.previewHeight}"
        } else {
            "未取得"
        }

        val offset = report.previewOffset?.toString() ?: "未取得"
        val dataSize = report.previewDataSize?.let {
            if (it > 0L) "$it bytes" else "未取得"
        } ?: "未取得"

        return buildString {
            appendLine("分析結果")
            appendLine("────────────────────")
            appendLine("容器格式：${report.format}")
            appendLine("標頭辨識：${if (report.recognized) "成功" else "失敗"}")
            appendLine("檔案大小：${formatBytes(report.fileSize)}")
            appendLine("錶盤名稱：${report.name ?: "未取得"}")
            appendLine("錶盤 ID：${report.watchfaceId ?: "未取得"}")
            appendLine("預覽尺寸：$preview")
            appendLine("預覽區塊偏移：$offset")
            appendLine("預覽資料大小：$dataSize")
            appendLine()

            appendLine("Lite 尺寸檢查")
            appendLine("目標尺寸：410 × 502")
            appendLine(report.compatibility)
            appendLine()

            appendLine("檢查備註")

            if (report.notes.isEmpty()) {
                appendLine("沒有額外備註。")
            } else {
                report.notes.forEachIndexed { index, note ->
                    appendLine("${index + 1}. $note")
                }
            }

            appendLine()
            appendLine("原始檔案診斷")
            appendLine("────────────────────")
            appendLine("檔案前 128 Bytes HEX：")
            appendLine(report.headerHex)
            appendLine()

            appendLine("檔案前 128 Bytes ASCII：")
            appendLine(report.headerAscii)
            appendLine()

            appendLine("檔案最後 64 Bytes HEX：")
            appendLine(report.tailHex)
            appendLine()

            appendLine("安裝狀態：尚未測試")
            appendLine("本工具沒有向手錶傳送任何資料。")
        }
    }

    private fun formatBytes(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(
            java.util.Locale.US,
            "%.2f MB (%d bytes)",
            mb,
            bytes
        )
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
