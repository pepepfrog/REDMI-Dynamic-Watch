
package tw.redmi.dynamicwatch

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.IOException

class WatchfaceAnalyzerActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var statusText: TextView
    private lateinit var importButton: Button
    private lateinit var fileManagerButton: Button
    private lateinit var copyButton: Button
    private lateinit var previewContainer: LinearLayout

    private var lastFullReport: String = ""

    private val maxFileSize = 64L * 1024L * 1024L

    private val openBin =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? ->
            if (uri != null) analyzeFile(uri)
        }

    private val openExternalFile =
        registerForActivityResult(
            ActivityResultContracts.StartActivityForResult()
        ) { result ->
            if (result.resultCode == RESULT_OK) {
                val uri = result.data?.data
                if (uri != null) analyzeFile(uri)
            }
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
            text = "使用系統選檔器"
            setOnClickListener {
                openBin.launch(arrayOf("*/*"))
            }
        }

        fileManagerButton = Button(this).apply {
            text = "使用第三方檔案管理器"
            setOnClickListener {
                openThirdPartyFileManager()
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

        val diffButton = Button(this).apply {
            text = "BIN 差異分析器"
            setOnClickListener {
                startActivity(
                    Intent(
                        this@WatchfaceAnalyzerActivity,
                        WatchfaceBinDiffActivity::class.java
                    )
                )
            }
        }

        copyButton = Button(this).apply {
            text = "複製完整分析報告"
            isEnabled = false
            setOnClickListener {
                copyFullReport()
            }
        }

        statusText = TextView(this).apply {
            text = "等待匯入檔案"
            textSize = 15f
            setPadding(0, dp(18), 0, dp(10))
        }

        previewContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(12))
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
                • 410 × 502 RGB565 原始影像候選辨識
                • RGB565 Little / Big Endian 圖片預覽
                • 原始檔案 HEX / ASCII 診斷

                BIN 深度結構掃描：
                • V2 / V3 標記搜尋
                • PNG / JPEG / GIF / ZIP / WEBP 標記
                • ASCII 可讀文字提取
                • 連續 00 / FF 區域
                • RGB565 原始影像尺寸檢查
                • 預覽區塊偏移候選分析

                BIN 差異分析：
                • 比較兩個 BIN 檔案
                • 逐位元組 HEX 比較
                • 找出不同資料區塊
                • 統計差異 Bytes 和比例
                • SHA-256 雜湊比對

                GIF 資源準備：
                • GIF 影格抽取
                • 410 × 502 尺寸轉換
                • RGB565 little-endian 輸出
                • ZIP 資源中間包

                注意：
                候選偏移不代表已確認的容器規格。
                RGB565 尺寸吻合不代表格式已完全證實。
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
        root.addView(fileManagerButton)
        root.addView(assetButton)
        root.addView(diffButton)
        root.addView(copyButton)
        root.addView(statusText)
        root.addView(previewContainer)
        root.addView(resultText)
        root.addView(backButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun openThirdPartyFileManager() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }

        val chooser = Intent.createChooser(
            intent,
            "選擇檔案管理器"
        )

        openExternalFile.launch(chooser)
    }

    private fun setImportButtonsEnabled(enabled: Boolean) {
        importButton.isEnabled = enabled
        fileManagerButton.isEnabled = enabled
    }

    private fun analyzeFile(uri: Uri) {
        setImportButtonsEnabled(false)
        copyButton.isEnabled = false

        statusText.text = "正在讀取錶盤檔案……"
        resultText.text = ""
        lastFullReport = ""
        previewContainer.removeAllViews()

        Thread {
            try {
                val bytes = readLimited(uri)

                // 原有錶盤格式分析
                val report = WatchfaceFileAnalyzer.analyze(bytes)

                // 新增 BIN 深度結構掃描
                val binaryReport =
                    WatchfaceBinaryToolkit.analyze(bytes)

                // 原有 RGB565 預覽
                val littleBitmap =
                    if (report.format == "疑似 RGB565 原始影像") {
                        WatchfaceFileAnalyzer.decodeRaw565(
                            bytes,
                            littleEndian = true
                        )
                    } else {
                        null
                    }

                val bigBitmap =
                    if (report.format == "疑似 RGB565 原始影像") {
                        WatchfaceFileAnalyzer.decodeRaw565(
                            bytes,
                            littleEndian = false
                        )
                    } else {
                        null
                    }

                val fullReport = buildString {
                    appendLine(formatReport(report))
                    appendLine()
                    appendLine()
                    appendLine(binaryReport)
                }

                runOnUiThread {
                    lastFullReport = fullReport

                    statusText.text = if (report.recognized) {
                        "檔案分析完成：${report.format}"
                    } else {
                        "檔案分析完成：未辨識格式，已完成深度掃描"
                    }

                    resultText.text = fullReport

                    if (littleBitmap != null && bigBitmap != null) {
                        addPreview(
                            "RGB565 Little Endian（低位元組在前）",
                            littleBitmap
                        )

                        addPreview(
                            "RGB565 Big Endian（高位元組在前）",
                            bigBitmap
                        )
                    }

                    copyButton.isEnabled = true
                    setImportButtonsEnabled(true)
                }

            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text = "讀取失敗"

                    resultText.text =
                        "無法分析檔案：${e.message ?: "未知錯誤"}"

                    lastFullReport = resultText.text.toString()

                    copyButton.isEnabled = true
                    setImportButtonsEnabled(true)
                }
            }
        }.start()
    }

    private fun copyFullReport() {
        if (lastFullReport.isBlank()) {
            Toast.makeText(
                this,
                "目前沒有分析報告",
                Toast.LENGTH_SHORT
            ).show()
            return
        }

        val clipboard = getSystemService(
            CLIPBOARD_SERVICE
        ) as ClipboardManager

        clipboard.setPrimaryClip(
            ClipData.newPlainText(
                "REDMI Watch BIN Analysis",
                lastFullReport
            )
        )

        Toast.makeText(
            this,
            "完整分析報告已複製",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun addPreview(label: String, bitmap: Bitmap) {
        val title = TextView(this).apply {
            text = label
            textSize = 16f
            setPadding(0, dp(12), 0, dp(8))
        }

        val image = ImageView(this).apply {
            setImageBitmap(bitmap)
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = label
        }

        previewContainer.addView(title)

        previewContainer.addView(
            image,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(430)
            )
        )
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

        val offset =
            report.previewOffset?.toString() ?: "未取得"

        val dataSize = report.previewDataSize?.let {
            if (it > 0L) "$it bytes" else "未取得"
        } ?: "未取得"

        return buildString {
            appendLine("錶盤格式分析結果")
            appendLine("────────────────────")
            appendLine("容器格式：${report.format}")
            appendLine(
                "標頭辨識：${
                    if (report.recognized) "成功／候選格式"
                    else "失敗"
                }"
            )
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
        return (
            value * resources.displayMetrics.density
        ).toInt()
    }
}
