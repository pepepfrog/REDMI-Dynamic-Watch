
package tw.redmi.dynamicwatch

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

class WatchfaceBinDiffActivity : ComponentActivity() {

    companion object {
        private const val IMAGE_WIDTH = 410
        private const val IMAGE_HEIGHT = 502
        private const val BYTES_PER_PIXEL = 2
        private const val EXPECTED_SIZE =
            IMAGE_WIDTH * IMAGE_HEIGHT * BYTES_PER_PIXEL
    }

    private data class BinFile(
        val name: String,
        val data: ByteArray
    )

    private data class DiffRange(
        val start: Int,
        val end: Int
    )

    private data class PixelResult(
        val bitmap: Bitmap,
        val report: String
    )

    private var fileA: BinFile? = null
    private var fileB: BinFile? = null

    private lateinit var statusText: TextView
    private lateinit var fileAText: TextView
    private lateinit var fileBText: TextView
    private lateinit var resultText: TextView
    private lateinit var diffImage: ImageView
    private lateinit var buttonA: Button
    private lateinit var buttonB: Button

    private val maxFileSize = 64L * 1024L * 1024L

    private val openA =
        registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
            if (uri != null) loadFile(uri, true)
        }

    private val openB =
        registerForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri: Uri? ->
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
            text = "BIN 像素差異分析器"
            textSize = 24f
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "RGB565 Little Endian · 410 × 502"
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
            text = "開始比較 BIN Bytes"
            setOnClickListener {
                compareFiles()
            }
        }

        val pixelButton = Button(this).apply {
            text = "開始 RGB565 像素分析"
            setOnClickListener {
                analyzePixels()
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

        val imageTitle = TextView(this).apply {
            text = "【像素差異熱度圖】"
            textSize = 17f
            setPadding(0, dp(12), 0, dp(8))
        }

        diffImage = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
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
        root.addView(pixelButton)
        root.addView(statusText)
        root.addView(resultText)
        root.addView(imageTitle)

        root.addView(
            diffImage,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(360)
            )
        )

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

                    diffImage.setImageBitmap(null)
                    statusText.text = "檔案讀取完成"
                    resultText.text =
                        "兩個檔案都選好後，可以開始 Bytes 比較或 RGB565 像素分析。"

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
                statusText.text = "Bytes 比較完成"
                resultText.text = report
            }
        }.start()
    }

    private fun analyzePixels() {
        val a = fileA
        val b = fileB

        if (a == null || b == null) {
            statusText.text = "請先選擇 A 和 B 兩個檔案。"
            return
        }

        if (a.data.size != EXPECTED_SIZE ||
            b.data.size != EXPECTED_SIZE
        ) {
            statusText.text = "影像尺寸檢查失敗"

            resultText.text = buildString {
                appendLine("RGB565 分析暫停")
                appendLine("預期檔案大小：$EXPECTED_SIZE Bytes")
                appendLine("A 實際大小：${a.data.size} Bytes")
                appendLine("B 實際大小：${b.data.size} Bytes")
                appendLine()
                appendLine("目前分析器要求兩個檔案都是 410 × 502 RGB565。")
            }
            return
        }

        statusText.text = "正在解碼並分析 RGB565 像素……"
        resultText.text = ""
        diffImage.setImageBitmap(null)

        Thread {
            try {
                val result = buildPixelDiff(a.data, b.data)

                runOnUiThread {
                    diffImage.setImageBitmap(result.bitmap)
                    resultText.text = result.report
                    statusText.text = "RGB565 像素分析完成"
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text =
                        "像素分析失敗：${e.message ?: "未知錯誤"}"
                }
            }
        }.start()
    }

    private fun buildPixelDiff(
        dataA: ByteArray,
        dataB: ByteArray
    ): PixelResult {

        val bitmap = Bitmap.createBitmap(
            IMAGE_WIDTH,
            IMAGE_HEIGHT,
            Bitmap.Config.ARGB_8888
        )

        val pixels = IntArray(IMAGE_WIDTH * IMAGE_HEIGHT)

        var changedPixels = 0
        var maxDifference = 0

        var minX = IMAGE_WIDTH
        var minY = IMAGE_HEIGHT
        var maxX = -1
        var maxY = -1

        val rowChanges = IntArray(IMAGE_HEIGHT)
        val samples = mutableListOf<String>()

        var totalRedDifference = 0L
        var totalGreenDifference = 0L
        var totalBlueDifference = 0L

        for (y in 0 until IMAGE_HEIGHT) {
            for (x in 0 until IMAGE_WIDTH) {

                val index = y * IMAGE_WIDTH + x
                val offset = index * BYTES_PER_PIXEL

                val valueA = read565(dataA, offset)
                val valueB = read565(dataB, offset)

                if (valueA == valueB) {
                    pixels[index] = Color.BLACK
                    continue
                }

                val colorA = decode565(valueA)
                val colorB = decode565(valueB)

                val dr = abs(
                    Color.red(colorA) - Color.red(colorB)
                )
                val dg = abs(
                    Color.green(colorA) - Color.green(colorB)
                )
                val db = abs(
                    Color.blue(colorA) - Color.blue(colorB)
                )

                val difference = max(dr, max(dg, db))

                totalRedDifference += dr
                totalGreenDifference += dg
                totalBlueDifference += db

                changedPixels++
                rowChanges[y]++

                maxDifference = max(maxDifference, difference)

                minX = minOf(minX, x)
                minY = minOf(minY, y)
                maxX = maxOf(maxX, x)
                maxY = maxOf(maxY, y)

                val intensity = max(40, difference)

                pixels[index] = Color.rgb(
                    intensity,
                    0,
                    0
                )

                if (samples.size < 30) {
                    samples.add(
                        "X=$x, Y=$y | " +
                            "A=0x${valueA.toString(16).uppercase().padStart(4, '0')} | " +
                            "B=0x${valueB.toString(16).uppercase().padStart(4, '0')} | " +
                            "RGB差異=$difference"
                    )
                }
            }
        }

        bitmap.setPixels(
            pixels,
            0,
            IMAGE_WIDTH,
            0,
            0,
            IMAGE_WIDTH,
            IMAGE_HEIGHT
        )

        val totalPixels = IMAGE_WIDTH * IMAGE_HEIGHT
        val samePixels = totalPixels - changedPixels

        val percentage =
            changedPixels * 100.0 / totalPixels

        val topRows = rowChanges
            .mapIndexed { index, count -> index to count }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(10)

        val report = buildString {
            appendLine("RGB565 像素差異分析報告")
            appendLine("════════════════════════")
            appendLine("影像尺寸：${IMAGE_WIDTH} × $IMAGE_HEIGHT")
            appendLine("色彩格式：RGB565")
            appendLine("位元組順序：Little Endian")
            appendLine("影像起始偏移：0x0")
            appendLine()

            appendLine("【像素統計】")
            appendLine("總像素數量：$totalPixels")
            appendLine("相同像素：$samePixels")
            appendLine("不同像素：$changedPixels")
            appendLine(
                "差異比例：${"%.4f".format(Locale.US, percentage)}%"
            )
            appendLine("最大 RGB 通道差異：$maxDifference")
            appendLine()

            appendLine("【差異範圍】")

            if (changedPixels > 0) {
                appendLine("最左 X：$minX")
                appendLine("最右 X：$maxX")
                appendLine("最上 Y：$minY")
                appendLine("最下 Y：$maxY")
                appendLine(
                    "範圍大小：${maxX - minX + 1} × ${maxY - minY + 1}"
                )
            } else {
                appendLine("兩張影像完全相同。")
            }

            appendLine()
            appendLine("【RGB 通道總差異】")
            appendLine("紅色通道：$totalRedDifference")
            appendLine("綠色通道：$totalGreenDifference")
            appendLine("藍色通道：$totalBlueDifference")
            appendLine()

            appendLine("【差異最多的前 10 條掃描列】")

            topRows.forEach { (y, count) ->
                appendLine("Y=$y：$count 個不同像素")
            }

            appendLine()
            appendLine("【前 30 個差異座標】")

            if (samples.isEmpty()) {
                appendLine("沒有差異。")
            } else {
                samples.forEachIndexed { index, sample ->
                    appendLine("${index + 1}. $sample")
                }
            }

            appendLine()
            appendLine("【熱度圖說明】")
            appendLine("黑色：像素完全相同")
            appendLine("暗紅：像素差異較小")
            appendLine("亮紅：像素差異較大")
            appendLine()
            appendLine("【重要注意】")
            appendLine(
                "本分析假設影像從檔案 0x0 開始，" +
                    "使用 RGB565 Little Endian 解碼。"
            )
            appendLine(
                "若實際存在檔頭、資料偏移或其他格式，" +
                    "座標與熱度圖可能不正確。"
            )
        }

        return PixelResult(bitmap, report)
    }

    private fun read565(data: ByteArray, offset: Int): Int {
        val low = data[offset].toInt() and 0xFF
        val high = data[offset + 1].toInt() and 0xFF

        return low or (high shl 8)
    }

    private fun decode565(value: Int): Int {
        val r5 = (value shr 11) and 0x1F
        val g6 = (value shr 5) and 0x3F
        val b5 = value and 0x1F

        val r = (r5 * 255) / 31
        val g = (g6 * 255) / 63
        val b = (b5 * 255) / 31

        return Color.rgb(r, g, b)
    }

    private fun buildDiffReport(
        a: BinFile,
        b: BinFile
    ): String {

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

        val extraBytes = abs(dataA.size - dataB.size)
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
            appendLine(
                "差異比例：${"%.4f".format(Locale.US, percentage)}%"
            )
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
            appendLine(
                "本版使用相同偏移位置逐位元組比較，" +
                    "尚未進行區塊搬移或壓縮資料辨識。"
            )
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
            "%02X".format(it.let { index -> data[index].toInt() and 0xFF })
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
