
package tw.redmi.dynamicwatch

import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import pl.droidsonroids.gif.GifDrawable
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

class MainActivity : ComponentActivity() {

    private lateinit var preview: GifPreviewView
    private lateinit var status: TextView
    private lateinit var info: TextView
    private lateinit var timeLabel: TextView
    private lateinit var timeline: SeekBar
    private lateinit var playButton: Button
    private lateinit var fpsSpinner: Spinner
    private lateinit var cropSpinner: Spinner
    private lateinit var zoomBar: SeekBar
    private lateinit var xBar: SeekBar
    private lateinit var yBar: SeekBar
    private lateinit var exportButton: Button
    private lateinit var batchButton: Button

    private var gifBytes: ByteArray? = null
    private var durationMs = 1000
    private var isDragging = false
    private var sourceWidth = 0
    private var sourceHeight = 0
    private var frameCount = 0
    private var frameDelays = IntArray(0)

    private val openGif =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) {
            uri: Uri? -> if (uri != null) loadGif(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        setControlsEnabled(false)
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        val scroll = ScrollView(this)
        scroll.addView(root)
        setContentView(scroll)

        fun label(text: String, size: Float = 15f) {
            root.addView(TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(6))
            }, matchWrap())
        }

        fun button(text: String, action: () -> Unit): Button {
            return Button(this).apply {
                this.text = text
                setOnClickListener { action() }
                root.addView(this, matchWrap())
            }
        }

        label("REDMI Dynamic Watch", 24f)
        label("GIF 動態桌布製作工具 1.2.0", 14f)

        preview = GifPreviewView(this)
        root.addView(preview, LinearLayout.LayoutParams(
            -1, dp(300)
        ).apply {
            topMargin = dp(10)
            bottomMargin = dp(10)
        })

        status = TextView(this).apply {
            text = "請先匯入 GIF"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        root.addView(status, matchWrap())

        info = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        root.addView(info, matchWrap())

        timeLabel = TextView(this).apply {
            text = "時間：00:00 / 00:00"
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
        }
        root.addView(timeLabel, matchWrap())

        timeline = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(
                object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(
                        bar: SeekBar?, progress: Int, fromUser: Boolean
                    ) {
                        if (fromUser) {
                            val t = durationMs * progress / 1000
                            preview.seekTo(t)
                            updateTime(t)
                        }
                    }

                    override fun onStartTrackingTouch(bar: SeekBar?) {
                        isDragging = true
                    }

                    override fun onStopTrackingTouch(bar: SeekBar?) {
                        isDragging = false
                    }
                }
            )
        }
        root.addView(timeline, matchWrap())

        playButton = button("播放") {
            if (preview.isPlaying) {
                preview.pause()
                playButton.text = "播放"
            } else {
                preview.play()
                playButton.text = "暫停"
            }
        }

        button("匯入 GIF") {
            openGif.launch(arrayOf("image/gif", "image/*"))
        }

        label("輸出幀率")
        fpsSpinner = Spinner(this)
        val fpsOptions = listOf("原始幀", "15 FPS", "24 FPS", "30 FPS", "60 FPS")
        fpsSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, fpsOptions
        )
        root.addView(fpsSpinner, matchWrap())

        label("畫面裁切模式")
        cropSpinner = Spinner(this)
        val cropOptions = listOf("填滿畫面", "完整顯示", "自訂裁切")
        cropSpinner.adapter = ArrayAdapter(
            this, android.R.layout.simple_spinner_dropdown_item, cropOptions
        )
        root.addView(cropSpinner, matchWrap())

        cropSpinner.onItemSelectedListener =
            object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) {}

                override fun onItemSelected(
                    parent: AdapterView<*>?, view: View?,
                    position: Int, id: Long
                ) {
                    preview.cropMode = position
                    preview.invalidate()
                }
            }

        label("自訂縮放")
        zoomBar = SeekBar(this).apply {
            max = 200
            progress = 0
            setOnSeekBarChangeListener(simpleListener {
                preview.zoom = 1f + it / 100f
                preview.invalidate()
            })
        }
        root.addView(zoomBar, matchWrap())

        label("水平位置")
        xBar = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(simpleListener {
                preview.offsetX = (it - 100) / 100f
                preview.invalidate()
            })
        }
        root.addView(xBar, matchWrap())

        label("垂直位置")
        yBar = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(simpleListener {
                preview.offsetY = (it - 100) / 100f
                preview.invalidate()
            })
        }
        root.addView(yBar, matchWrap())

        exportButton = button("匯出目前畫格 PNG") {
            exportSelected()
        }

        batchButton = button("批次匯出 PNG") {
            exportFrames()
        }

        // v1.3：開啟手錶藍牙診斷頁面
        button("手錶藍牙診斷") {
            startActivity(
                Intent(this, BluetoothDiagnosticActivity::class.java)
            )
        }

        label("輸出尺寸：410 × 502", 13f)

        preview.onTimeChanged = { time ->
            if (!isDragging) {
                timeline.progress =
                    (time.toFloat() / durationMs * 1000)
                        .toInt().coerceIn(0, 1000)
                updateTime(time)
            }
        }
    }

    private fun simpleListener(
        callback: (Int) -> Unit
    ): SeekBar.OnSeekBarChangeListener {
        return object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(
                bar: SeekBar?, value: Int, fromUser: Boolean
            ) {
                callback(value)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        }
    }

    private fun loadGif(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use {
                it.readBytes()
            } ?: error("無法讀取 GIF")

            val gif = GifDrawable(bytes)

            sourceWidth = gif.intrinsicWidth
            sourceHeight = gif.intrinsicHeight
            frameCount = gif.numberOfFrames

            frameDelays = IntArray(frameCount) { i ->
                gif.getFrameDuration(i).coerceAtLeast(10)
            }

            durationMs = frameDelays.sum().coerceAtLeast(1)

            gifBytes = bytes
            preview.setGif(bytes)
            preview.play()

            playButton.text = "暫停"
            timeline.progress = 0

            info.text =
                "原始尺寸：${sourceWidth} × ${sourceHeight}\n" +
                "總幀數：$frameCount\n" +
                "動畫長度：${durationMs} ms\n" +
                "需要放大：${sourceWidth < 410 || sourceHeight < 502}"

            status.text = "GIF 載入成功"
            updateTime(0)
            setControlsEnabled(true)

            gif.recycle()
        } catch (e: Exception) {
            status.text = "載入失敗：${e.message}"
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        playButton.isEnabled = enabled
        timeline.isEnabled = enabled
        exportButton.isEnabled = enabled
        batchButton.isEnabled = enabled
        fpsSpinner.isEnabled = enabled
        cropSpinner.isEnabled = enabled
        zoomBar.isEnabled = enabled
        xBar.isEnabled = enabled
        yBar.isEnabled = enabled
    }

    private fun updateTime(time: Int) {
        timeLabel.text =
            "時間：${formatTime(time)} / ${formatTime(durationMs)}"
    }

    private fun formatTime(ms: Int): String {
        val s = ms / 1000
        return String.format(
            Locale.US, "%02d:%02d.%03d",
            s / 60, s % 60, ms % 1000
        )
    }

    private fun exportSelected() {
        val bytes = gifBytes ?: return
        val time = preview.currentTimeMs
        val settings = preview.settings()

        setControlsEnabled(false)
        status.text = "正在匯出……"

        Thread {
            var success = false
            try {
                val gif = GifDrawable(bytes)
                val source = gif.seekToPositionAndGet(time)
                val output = renderFrame(source, settings)

                try {
                    success = saveBitmap(
                        output, "RDW_selected_${timestamp()}.png"
                    )
                } finally {
                    output.recycle()
                    gif.recycle()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text =
                    if (success) "單張 PNG 匯出成功"
                    else "匯出失敗"
            }
        }.start()
    }

    private fun exportFrames() {
        val bytes = gifBytes ?: return
        val settings = preview.settings()
        val fpsIndex = fpsSpinner.selectedItemPosition

        preview.pause()
        playButton.text = "播放"
        setControlsEnabled(false)
        status.text = "正在批次匯出，請稍候……"

        Thread {
            var exported = 0
            var failed = false

            try {
                val gif = GifDrawable(bytes)
                val duration = gif.duration.coerceAtLeast(1)
                val count = gif.numberOfFrames

                val fps = when (fpsIndex) {
                    1 -> 15
                    2 -> 24
                    3 -> 30
                    4 -> 60
                    else -> 0
                }

                val outputCount = if (fps == 0) {
                    count
                } else {
                    ceil(duration * fps / 1000.0).toInt()
                        .coerceAtLeast(1)
                }

                if (outputCount > 1200) {
                    error("輸出超過 1200 張，請縮短 GIF 或降低幀率")
                }

                val prefix = timestamp()
                val cumulative = IntArray(count)
                var total = 0

                for (i in 0 until count) {
                    cumulative[i] = total
                    total += gif.getFrameDuration(i).coerceAtLeast(10)
                }

                for (i in 0 until outputCount) {
                    val time = if (fps == 0) {
                        cumulative[i]
                    } else {
                        (i * 1000L / fps).toInt()
                            .coerceAtMost(duration - 1)
                    }

                    val source = gif.seekToPositionAndGet(time)
                    val output = renderFrame(source, settings)

                    try {
                        val name =
                            "RDW_${prefix}_frame_" +
                            String.format(Locale.US, "%04d", i + 1) +
                            ".png"

                        if (saveBitmap(output, name)) {
                            exported++
                        } else {
                            failed = true
                        }
                    } finally {
                        output.recycle()
                    }
                }

                gif.recycle()
            } catch (e: Exception) {
                e.printStackTrace()
                failed = true
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text =
                    "匯出完成：$exported 張 PNG" +
                    if (failed) "（部分檔案可能失敗）" else ""
            }
        }.start()
    }

    private fun renderFrame(
        source: Bitmap,
        settings: PreviewSettings
    ): Bitmap {
        val width = 410
        val height = 502

        val output = Bitmap.createBitmap(
            width, height, Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)

        val sw = source.width.toFloat()
        val sh = source.height.toFloat()

        val baseScale = when (settings.cropMode) {
            1 -> minOf(width / sw, height / sh)
            else -> max(width / sw, height / sh)
        }

        val scale = when (settings.cropMode) {
            2 -> baseScale * settings.zoom
            else -> baseScale
        }

        val dw = sw * scale
        val dh = sh * scale

        val extraX = if (settings.cropMode == 2) {
            settings.offsetX * max(0f, dw - width) / 2f
        } else 0f

        val extraY = if (settings.cropMode == 2) {
            settings.offsetY * max(0f, dh - height) / 2f
        } else 0f

        val left = (width - dw) / 2f + extraX
        val top = (height - dh) / 2f + extraY

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.isDither = true

        canvas.drawBitmap(
            source, null,
            RectF(left, top, left + dw, top + dh),
            paint
        )

        return output
    }

    private fun saveBitmap(
        bitmap: Bitmap, filename: String
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES +
                    "/REDMI-Dynamic-Watch"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ) ?: return false

        return try {
            val written = contentResolver.openOutputStream(uri)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } ?: false

            if (!written) {
                contentResolver.delete(uri, null, null)
                false
            } else {
                val finish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, finish, null, null)
                true
            }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun timestamp() =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)

    private fun dp(value: Int) =
        (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        if (::preview.isInitialized) preview.pause()
    }
}

data class PreviewSettings(
    val cropMode: Int,
    val zoom: Float,
    val offsetX: Float,
    val offsetY: Float
)

class GifPreviewView(context: android.content.Context) : View(context) {

    private var gif: GifDrawable? = null

    var currentTimeMs = 0
        private set

    var isPlaying = false
        private set

    var cropMode = 0
    var zoom = 1f
    var offsetX = 0f
    var offsetY = 0f

    private var startedAt = 0L
    private var durationMs = 1000

    var onTimeChanged: ((Int) -> Unit)? = null

    private val paint = Paint(
        Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
    )

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun settings() = PreviewSettings(
        cropMode, zoom, offsetX, offsetY
    )

    fun setGif(bytes: ByteArray) {
        gif?.recycle()
        gif = GifDrawable(bytes)
        durationMs = gif?.duration?.coerceAtLeast(1) ?: 1000
        currentTimeMs = 0
        isPlaying = false
        invalidate()
    }

    fun seekTo(time: Int) {
        currentTimeMs = time.coerceIn(0, durationMs - 1)
        gif?.seekTo(currentTimeMs)

        if (isPlaying) {
            startedAt =
                SystemClock.uptimeMillis() - currentTimeMs
        }
        invalidate()
    }

    fun play() {
        val drawable = gif ?: return
        if (!isPlaying) {
            drawable.seekTo(currentTimeMs)
            drawable.start()
            startedAt =
                SystemClock.uptimeMillis() - currentTimeMs
            isPlaying = true
            invalidate()
        }
    }

    fun pause() {
        gif?.pause()
        isPlaying = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        val drawable = gif ?: return

        if (isPlaying) {
            currentTimeMs =
                ((SystemClock.uptimeMillis() - startedAt) %
                    durationMs).toInt()
        }

        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)

        onTimeChanged?.invoke(currentTimeMs)

        if (isPlaying) postInvalidateOnAnimation()
    }
}
eMs
        val settings = preview.settings()

        setControlsEnabled(false)
        status.text = "正在匯出……"

        Thread {
            var success = false
            try {
                val gif = GifDrawable(bytes)
                val source = gif.seekToPositionAndGet(time)
                val output = renderFrame(source, settings)

                try {
                    success = saveBitmap(
                        output, "RDW_selected_${timestamp()}.png"
                    )
                } finally {
                    output.recycle()
                    gif.recycle()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text =
                    if (success) "單張 PNG 匯出成功"
                    else "匯出失敗"
            }
        }.start()
    }

    private fun exportFrames() {
        val bytes = gifBytes ?: return
        val settings = preview.settings()
        val fpsIndex = fpsSpinner.selectedItemPosition

        preview.pause()
        playButton.text = "播放"
        setControlsEnabled(false)
        status.text = "正在批次匯出，請稍候……"

        Thread {
            var exported = 0
            var failed = false

            try {
                val gif = GifDrawable(bytes)
                val duration = gif.duration.coerceAtLeast(1)
                val count = gif.numberOfFrames

                val fps = when (fpsIndex) {
                    1 -> 15
                    2 -> 24
                    3 -> 30
                    4 -> 60
                    else -> 0
                }

                val outputCount = if (fps == 0) {
                    count
                } else {
                    ceil(duration * fps / 1000.0).toInt()
                        .coerceAtLeast(1)
                }

                // 防止超長 GIF 一次產生過多圖片
                if (outputCount > 1200) {
                    error("輸出超過 1200 張，請縮短 GIF 或降低幀率")
                }

                val prefix = timestamp()
                val cumulative = IntArray(count)
                var total = 0

                for (i in 0 until count) {
                    cumulative[i] = total
                    total += gif.getFrameDuration(i).coerceAtLeast(10)
                }

                for (i in 0 until outputCount) {
                    val time = if (fps == 0) {
                        cumulative[i]
                    } else {
                        (i * 1000L / fps).toInt()
                            .coerceAtMost(duration - 1)
                    }

                    val source = gif.seekToPositionAndGet(time)
                    val output = renderFrame(source, settings)

                    try {
                        val name =
                            "RDW_${prefix}_frame_" +
                            String.format(Locale.US, "%04d", i + 1) +
                            ".png"

                        if (saveBitmap(output, name)) {
                            exported++
                        } else {
                            failed = true
                        }
                    } finally {
                        output.recycle()
                    }
                }

                gif.recycle()
            } catch (e: Exception) {
                e.printStackTrace()
                failed = true
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text =
                    "匯出完成：$exported 張 PNG" +
                    if (failed) "（部分檔案可能失敗）" else ""
            }
        }.start()
    }

    private fun renderFrame(
        source: Bitmap,
        settings: PreviewSettings
    ): Bitmap {
        val width = 410
        val height = 502

        val output = Bitmap.createBitmap(
            width, height, Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(output)
        canvas.drawColor(Color.BLACK)

        val sw = source.width.toFloat()
        val sh = source.height.toFloat()

        val baseScale = when (settings.cropMode) {
            1 -> minOf(width / sw, height / sh)
            else -> max(width / sw, height / sh)
        }

        val scale = when (settings.cropMode) {
            2 -> baseScale * settings.zoom
            else -> baseScale
        }

        val dw = sw * scale
        val dh = sh * scale

        val extraX = if (settings.cropMode == 2) {
            settings.offsetX * max(0f, dw - width) / 2f
        } else 0f

        val extraY = if (settings.cropMode == 2) {
            settings.offsetY * max(0f, dh - height) / 2f
        } else 0f

        val left = (width - dw) / 2f + extraX
        val top = (height - dh) / 2f + extraY

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.isDither = true

        canvas.drawBitmap(
            source, null,
            RectF(left, top, left + dw, top + dh),
            paint
        )

        return output
    }

    private fun saveBitmap(
        bitmap: Bitmap, filename: String
    ): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES +
                    "/REDMI-Dynamic-Watch"
            )
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }

        val uri = contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            values
        ) ?: return false

        return try {
            val written = contentResolver.openOutputStream(uri)?.use {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
            } ?: false

            if (!written) {
                contentResolver.delete(uri, null, null)
                false
            } else {
                val finish = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, finish, null, null)
                true
            }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun timestamp() =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private fun matchWrap() = LinearLayout.LayoutParams(-1, -2)

    private fun dp(value: Int) =
        (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        super.onPause()
        if (::preview.isInitialized) preview.pause()
    }
}

data class PreviewSettings(
    val cropMode: Int,
    val zoom: Float,
    val offsetX: Float,
    val offsetY: Float
)

class GifPreviewView(context: android.content.Context) : View(context) {

    private var gif: GifDrawable? = null

    var currentTimeMs = 0
        private set

    var isPlaying = false
        private set

    var cropMode = 0
    var zoom = 1f
    var offsetX = 0f
    var offsetY = 0f

    private var startedAt = 0L
    private var durationMs = 1000

    var onTimeChanged: ((Int) -> Unit)? = null

    private val paint = Paint(
        Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
    )

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun settings() = PreviewSettings(
        cropMode, zoom, offsetX, offsetY
    )

    fun setGif(bytes: ByteArray) {
        gif?.recycle()
        gif = GifDrawable(bytes)
        durationMs = gif?.duration?.coerceAtLeast(1) ?: 1000
        currentTimeMs = 0
        isPlaying = false
        invalidate()
    }

    fun seekTo(time: Int) {
        currentTimeMs = time.coerceIn(0, durationMs - 1)
        gif?.seekTo(currentTimeMs)

        if (isPlaying) {
            startedAt =
                SystemClock.uptimeMillis() - currentTimeMs
        }
        invalidate()
    }

    fun play() {
        val drawable = gif ?: return
        if (!isPlaying) {
            drawable.seekTo(currentTimeMs)
            drawable.start()
            startedAt =
                SystemClock.uptimeMillis() - currentTimeMs
            isPlaying = true
            invalidate()
        }
    }

    fun pause() {
        gif?.pause()
        isPlaying = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        val drawable = gif ?: return

        if (isPlaying) {
            currentTimeMs =
                ((SystemClock.uptimeMillis() - startedAt) %
                    durationMs).toInt()
        }

        drawable.setBounds(0, 0, width, height)
        drawable.draw(canvas)

        onTimeChanged?.invoke(currentTimeMs)

        if (isPlaying) postInvalidateOnAnimation()
    }
}
