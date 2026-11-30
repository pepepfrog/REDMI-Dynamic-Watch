
package tw.redmi.dynamicwatch

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest

class WatchfaceBinDiffActivity : ComponentActivity() {

    private data class BinFile(
        val name: String,
        val data: ByteArray
    )

    private data class DiffRange(
        val start: Int,
        val end: Int
    )

    private var fileA: BinFile? = null
    private var fileB: BinFile? = null

    private lateinit var statusText: TextView
    private lateinit var fileAText: TextView
    private lateinit var fileBText: TextView
    private lateinit var resultText: TextView
    private lateinit var buttonA: Button
    private lateinit var buttonB: Button

    private val maxFileSize = 64L * 1024L * 1024L

    private val openA =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? ->
            if (uri != null) loadFile(uri, true)
        }

    private val openB =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? ->
            if (uri != null) loadFile(uri, false)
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
            text = "BIN 差異分析器"
            textSize = 24f
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "REDMI Watch 6 Lite · Binary Diff"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(18))
        }

        buttonA = Button(this).apply {
            text = "選擇第一個 BIN（基準檔 A）"
            setOnClickListener {
                openA.launch(arrayOf("*/*"))
            }
        }

        fileAText = TextView(this).apply {
            text = "A：尚未選擇"
            textSize = 14f
            setPadding(0, dp(4), 0, dp(12))
        }

        buttonB = Button(this).apply {
            text = "選擇第二個 BIN（比較檔 B）"
            setOnClickListener {
                openB.launch(arrayOf("*/*"))
            }
        }

        fileBText = TextView(this).apply {
            text = "B：尚未選擇"
            textSize = 14f
            setPadding(0, dp(4), 0, dp(12))
        }

        val compareButton = Button(this).apply {
            text = "開始比較兩個 BIN"
            setOnClickListener {
                compareFiles()
            }
        }

        statusText = TextView(this).apply {
            text = "請依序選擇兩個 BIN 檔案"
            textSize = 15f
            setPadding(0, dp(12), 0, dp(8))
        }

        resultText = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(12))
        }

        val backButton = Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(buttonA)
        root.addView(fileAText)
        root.addView(buttonB)
        root.addView(fileBText)
        root.addView(compareButton)
        root.addView(statusText)
        root.addView(resultText)
        root.addView(backButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun loadFile(uri: Uri, isA: Boolean) {
        statusText.text = "正在讀取檔案……"
        buttonA.isEnabled = false
        buttonB.isEnabled = false

        Thread {
            try {
                val name = getFileName(uri)
                val data = readLimited(uri)
                val loaded = BinFile(name, data)

                runOnUiThread {
                    if (isA) {
                        fileA = loaded
                        fileAText.text =
                            "A：${loaded.name}\n大小：${loaded.data.size} Bytes"
                    } else {
                        fileB = loaded
                        fileBText.text =
                            "B：${loaded.name}\n大小：${loaded.data.size} Bytes"
                    }

                    statusText.text = "檔案讀取完成"
                    resultText.text = "兩個檔案都選好後，按下「開始比較兩個 BIN」。"
                    buttonA.isEnabled = true
                    buttonB.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text =
                        "讀取失敗：${e.message ?: "未知錯誤"}"
                    buttonA.isEnabled = true
                    buttonB.isEnabled = true
                }
            }
        }.start()
    }

    private fun compareFiles() {
        val a = fileA
        val b = fileB

        if (a == null || b == null) {
            statusText.text = "請先選擇 A 和 B 兩個檔案。"
            return
        }

        statusText.text = "正在逐位元組比較……"
        resultText.text = ""

        Thread {
            val report = buildDiffReport(a, b)

            runOnUiThread {
                statusText.text = "比較完成"
                resultText.text = report
            }
        }.start()
    }

    private fun buildDiffReport(a: BinFile, b: BinFile): String {
        val dataA = a.data
        val dataB = b.data

        val commonSize = minOf(dataA.size, dataB.size)
        val ranges = mutableListOf<DiffRange>()

        var changedBytes = 0
        var rangeStart = -1

        for (i in 0 until commonSize) {
            if (dataA[i] != dataB[i]) {
                changedBytes++

                if (rangeStart < 0) {
                    rangeStart = i
                }
            } else if (rangeStart >= 0) {
                ranges.add(DiffRange(rangeStart, i))
                rangeStart = -1
            }
        }

        if (rangeStart >= 0) {
            ranges.add(DiffRange(rangeStart, commonSize))
        }

        val extraBytes = kotlin.math.abs(dataA.size - dataB.size)
        changedBytes += extraBytes

        if (extraBytes > 0) {
            ranges.add(
                DiffRange(commonSize, maxOf(dataA.size, dataB.size))
            )
        }

        val maxSize = maxOf(dataA.size, dataB.size)
        val percentage = if (maxSize > 0) {
            changedBytes * 100.0 / maxSize
        } else {
            0.0
        }

        val shaA = sha256(dataA)
        val shaB = sha256(dataB)

        return buildString {
            appendLine("BIN 差異分析報告")
            appendLine("════════════════════════")
            appendLine("基準檔 A：${a.name}")
            appendLine("比較檔 B：${b.name}")
            appendLine()

            appendLine("【檔案資訊】")
            appendLine("A 大小：${dataA.size} Bytes")
            appendLine("B 大小：${dataB.size} Bytes")
            appendLine("大小是否相同：${if (dataA.size == dataB.size) "是" else "否"}")
            appendLine()

            appendLine("【差異統計】")
            appendLine("不同 Bytes 數量：$changedBytes")
            appendLine("差異比例：${"%.4f".format(java.util.Locale.US, percentage)}%")
            appendLine("差異區塊數量：${ranges.size}")
            appendLine("SHA-256 A：$shaA")
            appendLine("SHA-256 B：$shaB")
            appendLine()

            if (changedBytes == 0) {
                appendLine("兩個檔案完全相同。")
            } else {
                appendLine("【差異區塊】")
                appendLine("以下偏移位置以十六進位表示。")
                appendLine()

                ranges.take(100).forEachIndexed { index, range ->
                    val start = range.start
                    val end = range.end

                    appendLine("區塊 ${index + 1}")
                    appendLine(
                        "位置：0x${start.toString(16).uppercase()} " +
                            "至 0x${(end - 1).coerceAtLeast(start).toString(16).uppercase()}"
                    )
                    appendLine("長度：${end - start} Bytes")

                    val sampleEnd = minOf(end, start + 32)

                    appendLine("A：${hexRange(dataA, start, sampleEnd)}")
                    appendLine("B：${hexRange(dataB, start, sampleEnd)}")
                    appendLine()
                }

                if (ranges.size > 100) {
                    appendLine("其餘 ${ranges.size - 100} 個區塊未顯示。")
                }
            }

            appendLine("【重要注意】")
            if (dataA.size != dataB.size) {
                appendLine(
                    "兩個檔案大小不同。本版先以相同偏移位置比較，" +
                        "若中間有插入或刪除資料，後續位移可能造成大量連鎖差異。"
                )
            } else {
                appendLine(
                    "本版使用相同偏移位置逐位元組比較，" +
                        "尚未進行區塊搬移或壓縮資料辨識。"
                )
            }

            appendLine("本工具只讀取檔案，不會修改原始 BIN。")
        }
    }

    private fun hexRange(
        data: ByteArray,
        start: Int,
        end: Int
    ): String {
        if (start >= data.size || start >= end) return "(無資料)"

        return (start until minOf(end, data.size)).joinToString(" ") {
            "%02X".format(data[it].toInt() and 0xFF)
        }
    }

    private fun sha256(data: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        return digest.joinToString("") {
            "%02x".format(it.toInt() and 0xFF)
        }
    }

    private fun getFileName(uri: Uri): String {
        var name = "unknown.bin"

        contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(
                    OpenableColumns.DISPLAY_NAME
                )
                if (index >= 0) {
                    name = cursor.getString(index) ?: name
                }
            }
        }

        return name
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

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
