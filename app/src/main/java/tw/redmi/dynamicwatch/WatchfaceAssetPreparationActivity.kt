
package tw.redmi.dynamicwatch

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import pl.droidsonroids.gif.GifDrawable
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.ceil
import kotlin.math.max

class WatchfaceAssetPreparationActivity : ComponentActivity() {

    companion object {
        private const val MAX_GIF_SIZE = 64L * 1024L * 1024L
        private const val MAX_FRAMES = 300
        private const val TARGET_WIDTH = 410
        private const val TARGET_HEIGHT = 502
    }

    private lateinit var statusText: TextView
    private lateinit var infoText: TextView
    private lateinit var fpsSpinner: Spinner
    private lateinit var selectButton: Button
    private lateinit var exportButton: Button

    private var gifBytes: ByteArray? = null
    private var gifName = "animation"

    private val openGif =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? ->
            if (uri != null) loadGif(uri)
        }

    private val createZip =
        registerForActivityResult(
            ActivityResultContracts.CreateDocument("application/zip")
        ) { uri: Uri? ->
            if (uri != null) exportAssets(uri)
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
            text = "GIF 錶盤資源準備"
            textSize = 23f
            gravity = Gravity.CENTER
        }

        val subtitle = TextView(this).apply {
            text = "輸出尺寸：410 × 502 · RGB565"
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(18))
        }

        selectButton = Button(this).apply {
            text = "選擇 GIF"
            setOnClickListener {
                openGif.launch(arrayOf("image/gif", "image/*"))
            }
        }

        fpsSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@WatchfaceAssetPreparationActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf(
                    "原始幀率",
                    "15 FPS",
                    "24 FPS",
                    "30 FPS",
                    "60 FPS"
                )
            )
        }

        exportButton = Button(this).apply {
            text = "建立錶盤資源 ZIP"
            isEnabled = false
            setOnClickListener {
                val name = "RDW_Assets_${System.currentTimeMillis()}.zip"
                createZip.launch(name)
            }
        }

        statusText = TextView(this).apply {
            text = "等待匯入 GIF"
            textSize = 15f
            setPadding(0, dp(18), 0, dp(10))
        }

        infoText = TextView(this).apply {
            textSize = 14f
            setTextIsSelectable(true)
            text = """
                輸出內容：
                • 410 × 502 影格
                • RGB565 little-endian 原始像素
                • 第一幀 PNG 預覽
                • manifest.json 資源清單

                單次最多輸出 300 幀。

                注意：
                此 ZIP 是資源中間包，不是可直接安裝的錶盤 BIN。
                後續仍須依照 Watch 6 Lite 的實際格式封裝。
            """.trimIndent()
        }

        val backButton = Button(this).apply {
            text = "返回"
            setOnClickListener { finish() }
        }

        root.addView(title)
        root.addView(subtitle)
        root.addView(selectButton)
        root.addView(fpsSpinner)
        root.addView(exportButton)
        root.addView(statusText)
        root.addView(infoText)
        root.addView(backButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun loadGif(uri: Uri) {
        selectButton.isEnabled = false
        exportButton.isEnabled = false
        statusText.text = "正在讀取 GIF……"

        Thread {
            try {
                val bytes = readLimited(uri)
                val drawable = GifDrawable(bytes)

                val width = drawable.intrinsicWidth
                val height = drawable.intrinsicHeight
                val frames = drawable.numberOfFrames
                val duration = drawable.duration

                drawable.recycle()

                gifBytes = bytes
                gifName = "animation"

                runOnUiThread {
                    statusText.text = "GIF 載入成功"
                    infoText.text = """
                        原始尺寸：$width × $height
                        原始幀數：$frames
                        動畫長度：$duration ms

                        目標尺寸：410 × 502
                        資源格式：RGB565 little-endian

                        單次最多輸出 $MAX_FRAMES 幀。
                        ZIP 不會直接安裝到手錶。
                    """.trimIndent()

                    exportButton.isEnabled = true
                    selectButton.isEnabled = true
                }
            } catch (e: Exception) {
                runOnUiThread {
                    statusText.text =
                        "GIF 載入失敗：${e.message ?: "未知錯誤"}"
                    selectButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun readLimited(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: throw IOException("無法開啟 GIF。")

        input.use { stream ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(32 * 1024)
            var total = 0L

            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                if (count == 0) continue

                total += count

                if (total > MAX_GIF_SIZE) {
                    throw IOException("GIF 超過 64 MB 上限。")
                }

                output.write(buffer, 0, count)
            }

            if (total == 0L) {
                throw IOException("GIF 是空的。")
            }

            return output.toByteArray()
        }
    }

    private data class FrameSpec(
        val timeMs: Int,
        val delayMs: Int
    )

    private fun buildFrameSchedule(
        gif: GifDrawable,
        fpsIndex: Int
    ): Pair<Int, List<FrameSpec>> {
        val duration = gif.duration.coerceAtLeast(1)
        val sourceCount = gif.numberOfFrames

        val fps = when (fpsIndex) {
            1 -> 15
            2 -> 24
            3 -> 30
            4 -> 60
            else -> 0
        }

        val frames = ArrayList<FrameSpec>()

        if (fps == 0) {
            var time = 0

            for (i in 0 until sourceCount) {
                val delay = gif.getFrameDuration(i).coerceAtLeast(10)

                frames += FrameSpec(
                    timeMs = time.coerceAtMost(duration - 1),
                    delayMs = delay
                )

                time += delay
            }
        } else {
            val count = ceil(duration * fps / 1000.0)
                .toInt()
                .coerceAtLeast(1)

            for (i in 0 until count) {
                val time = (i * 1000L / fps)
                    .toInt()
                    .coerceAtMost(duration - 1)

                frames += FrameSpec(
                    timeMs = time,
                    delayMs = 1000 / fps
                )
            }
        }

        if (frames.isEmpty()) {
            throw IOException("GIF 沒有可輸出的影格。")
        }

        if (frames.size > MAX_FRAMES) {
            throw IOException(
                "預計輸出 ${frames.size} 幀，超過 $MAX_FRAMES 幀上限。" +
                    "請縮短 GIF 或降低幀率。"
            )
        }

        return Pair(fps, frames)
    }

    private fun exportAssets(destination: Uri) {
        val bytes = gifBytes ?: return

        selectButton.isEnabled = false
        exportButton.isEnabled = false
        fpsSpinner.isEnabled = false

        statusText.text = "正在建立資源 ZIP……"

        Thread {
            var success = false
            var errorMessage: String? = null

            try {
                val gif = GifDrawable(bytes)

                try {
                    val (fps, schedule) = buildFrameSchedule(
                        gif,
                        fpsSpinner.selectedItemPosition
                    )

                    val output = contentResolver.openOutputStream(
                        destination,
                        "w"
                    ) ?: throw IOException("無法建立 ZIP 輸出串流。")

                    output.use { raw ->
                        ZipOutputStream(raw).use { zip ->
                            val manifestFrames = StringBuilder()
                            var firstFrame = true

                            schedule.forEachIndexed { index, spec ->
                                val source = gif.seekToPositionAndGet(
                                    spec.timeMs
                                )

                                val rendered = renderFrame(source)

                                try {
                                    val frameName = String.format(
                                        Locale.US,
                                        "frames/frame_%04d.rgb565",
                                        index + 1
                                    )

                                    val rgb565 = toRgb565(rendered)

                                    zip.putNextEntry(
                                        ZipEntry(frameName)
                                    )
                                    zip.write(rgb565)
                                    zip.closeEntry()

                                    if (firstFrame) {
                                        zip.putNextEntry(
                                            ZipEntry("preview.png")
                                        )

                                        rendered.compress(
                                            Bitmap.CompressFormat.PNG,
                                            100,
                                            zip
                                        )

                                        zip.closeEntry()
                                        firstFrame = false
                                    }

                                    if (index > 0) {
                                        manifestFrames.append(",\n")
                                    }

                                    manifestFrames.append(
                                        """    {"file":"$frameName","timeMs":${spec.timeMs},"durationMs":${spec.delayMs}}"""
                                    )
                                } finally {
                                    rendered.recycle()
                                }

                                if (
                                    index % 5 == 0 ||
                                    index == schedule.lastIndex
                                ) {
                                    val progress = index + 1
                                    val total = schedule.size

                                    runOnUiThread {
                                        statusText.text =
                                            "正在處理影格：$progress / $total"
                                    }
                                }
                            }

                            val fpsLabel = if (fps == 0) {
                                "original"
                            } else {
                                fps.toString()
                            }

                            val manifest = """
                                {
                                  "package": "REDMI Dynamic Watch intermediate assets",
                                  "device": "REDMI Watch 6 Lite",
                                  "model": "M2565W1",
                                  "width": $TARGET_WIDTH,
                                  "height": $TARGET_HEIGHT,
                                  "pixelFormat": "RGB565_LE_RAW",
                                  "bytesPerPixel": 2,
                                  "fps": "$fpsLabel",
                                  "frameCount": ${schedule.size},
                                  "installable": false,
                                  "note": "Intermediate assets only. A verified Lite watchface container encoder is still required.",
                                  "frames": [
                                ${manifestFrames}
                                  ]
                                }
                            """.trimIndent()

                            zip.putNextEntry(
                                ZipEntry("manifest.json")
                            )
                            zip.write(
                                manifest.toByteArray(Charsets.UTF_8)
                            )
                            zip.closeEntry()

                            zip.putNextEntry(
                                ZipEntry("README.txt")
                            )
                            zip.write(
                                """
                                REDMI Dynamic Watch - Intermediate Assets

                                Target canvas: 410 x 502
                                Pixel format: RGB565 little-endian
                                Frame data: raw pixels, no LVGL header
                                Preview: preview.png
                                Index: manifest.json

                                This package is NOT an installable watchface BIN.
                                It must be converted into the verified REDMI Watch 6 Lite
                                resource/container format before installation.
                                """.trimIndent().toByteArray(Charsets.UTF_8)
                            )
                            zip.closeEntry()
                        }
                    }
                } finally {
                    gif.recycle()
                }

                success = true
            } catch (e: Exception) {
                errorMessage = e.message ?: "未知錯誤"
                e.printStackTrace()
            }

            runOnUiThread {
                selectButton.isEnabled = true
                exportButton.isEnabled = gifBytes != null
                fpsSpinner.isEnabled = true

                statusText.text = if (success) {
                    "資源 ZIP 建立成功"
                } else {
                    "建立失敗：$errorMessage"
                }

                if (success) {
                    infoText.text = """
                        已完成資源準備。

                        目標尺寸：410 × 502
                        像素格式：RGB565 little-endian
                        輸出上限：$MAX_FRAMES 幀

                        ZIP 內含：
                        • frames/：原始 RGB565 影格
                        • preview.png：第一幀預覽
                        • manifest.json：影格索引
                        • README.txt：格式說明

                        注意：這仍然不是可安裝的 BIN。
                    """.trimIndent()
                }
            }
        }.start()
    }

    private fun renderFrame(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(
            TARGET_WIDTH,
            TARGET_HEIGHT,
            Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)

        val sourceWidth = source.width.toFloat()
        val sourceHeight = source.height.toFloat()

        val scale = max(
            TARGET_WIDTH / sourceWidth,
            TARGET_HEIGHT / sourceHeight
        )

        val drawWidth = sourceWidth * scale
        val drawHeight = sourceHeight * scale

        val left = (TARGET_WIDTH - drawWidth) / 2f
        val top = (TARGET_HEIGHT - drawHeight) / 2f

        val paint = Paint(
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
        ).apply {
            isDither = true
        }

        canvas.drawBitmap(
            source,
            null,
            RectF(
                left,
                top,
                left + drawWidth,
                top + drawHeight
            ),
            paint
        )

        return output
    }

    private fun toRgb565(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val pixels = IntArray(width * height)

        bitmap.getPixels(
            pixels,
            0,
            width,
            0,
            0,
            width,
            height
        )

        val output = ByteArray(pixels.size * 2)

        for (i in pixels.indices) {
            val color = pixels[i]

            val red = (color shr 16) and 0xFF
            val green = (color shr 8) and 0xFF
            val blue = color and 0xFF

            val value =
                ((red shr 3) shl 11) or
                ((green shr 2) shl 5) or
                (blue shr 3)

            output[i * 2] = (value and 0xFF).toByte()
            output[i * 2 + 1] =
                ((value shr 8) and 0xFF).toByte()
        }

        return output
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
