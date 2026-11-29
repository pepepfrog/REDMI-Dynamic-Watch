
package tw.redmi.dynamicwatch

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max

class MainActivity : ComponentActivity() {

    private lateinit var preview: GifPreviewView
    private lateinit var status: TextView
    private lateinit var timeLabel: TextView
    private lateinit var timeline: SeekBar
    private lateinit var playButton: Button
    private lateinit var speedLabel: TextView
    private lateinit var exportButton: Button
    private lateinit var batchButton: Button

    private var gifBytes: ByteArray? = null
    private var durationMs = 1000
    private var speed = 1f
    private var isDraggingTimeline = false

    private val openGif =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri != null) {
                loadGif(uri)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildInterface()
        setControlsEnabled(false)
    }

    private fun buildInterface() {
        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }

        scroll.addView(root)
        setContentView(scroll)

        val title = TextView(this).apply {
            text = "REDMI Dynamic Watch"
            textSize = 24f
            setTextColor(Color.BLACK)
            gravity = Gravity.CENTER
        }
        root.addView(title, matchWrap())

        val subtitle = TextView(this).apply {
            text = "GIF 動態桌布製作工具 1.1.0"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.DKGRAY)
        }
        root.addView(subtitle, matchWrap())

        preview = GifPreviewView(this)
        root.addView(
            preview,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(270)
            ).apply {
                topMargin = dp(16)
                bottomMargin = dp(12)
            }
        )

        status = TextView(this).apply {
            text = "請先匯入 GIF 檔案"
            textSize = 14f
            setTextColor(Color.DKGRAY)
            gravity = Gravity.CENTER
        }
        root.addView(status, matchWrap())

        timeLabel = TextView(this).apply {
            text = "時間：00:00 / 00:00"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
        }
        root.addView(timeLabel, matchWrap())

        timeline = SeekBar(this).apply {
            max = 1000
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    if (fromUser) {
                        val target = durationMs * progress / 1000
                        preview.seekTo(target)
                        updateTimeLabel(target)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {
                    isDraggingTimeline = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar?) {
                    isDraggingTimeline = false
                }
            })
        }
        root.addView(timeline, matchWrap())

        playButton = Button(this).apply {
            text = "播放"
            setOnClickListener {
                if (preview.isPlaying) {
                    preview.pause()
                    text = "播放"
                } else {
                    preview.play()
                    text = "暫停"
                }
            }
        }
        root.addView(playButton, matchWrap())

        speedLabel = TextView(this).apply {
            text = "播放速度：1.0x"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
        }
        root.addView(speedLabel, matchWrap())

        val speedBar = SeekBar(this).apply {
            max = 200
            progress = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    val value = max(10, progress) / 100f
                    speed = value
                    preview.setPlaybackSpeed(value)
                    speedLabel.text =
                        "播放速度：${String.format(Locale.US, "%.1f", value)}x"
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(speedBar, matchWrap())

        val importButton = Button(this).apply {
            text = "匯入 GIF"
            setOnClickListener {
                openGif.launch(arrayOf("image/gif", "image/*"))
            }
        }
        root.addView(importButton, matchWrap())

        exportButton = Button(this).apply {
            text = "匯出目前選取畫格 PNG"
            setOnClickListener {
                exportSelectedFrame()
            }
        }
        root.addView(exportButton, matchWrap())

        batchButton = Button(this).apply {
            text = "批次匯出 PNG（最多 120 張）"
            setOnClickListener {
                exportFrames()
            }
        }
        root.addView(batchButton, matchWrap())

        preview.onTimeChanged = { time ->
            if (!isDraggingTimeline) {
                val progress =
                    (time.toFloat() / durationMs * 1000).toInt().coerceIn(0, 1000)
                timeline.progress = progress
                updateTimeLabel(time)
            }
        }
    }

    private fun loadGif(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use {
                it.readBytes()
            } ?: throw Exception("無法讀取檔案")

            val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
                ?: throw Exception("無法解碼 GIF")

            if (movie.width() <= 0 || movie.height() <= 0) {
                throw Exception("GIF 尺寸無效")
            }

            gifBytes = bytes
            durationMs = max(1, movie.duration())
            preview.setGif(bytes)
            preview.setPlaybackSpeed(speed)
            preview.play()

            timeline.progress = 0
            playButton.text = "暫停"
            status.text =
                "GIF 已載入：${movie.width()} × ${movie.height()}，${durationMs} ms"

            updateTimeLabel(0)
            setControlsEnabled(true)

        } catch (e: Exception) {
            status.text = "載入失敗：${e.message}"
            Toast.makeText(this, "GIF 載入失敗", Toast.LENGTH_SHORT).show()
        }
    }

    private fun setControlsEnabled(enabled: Boolean) {
        playButton.isEnabled = enabled
        timeline.isEnabled = enabled
        exportButton.isEnabled = enabled
        batchButton.isEnabled = enabled
    }

    private fun updateTimeLabel(time: Int) {
        timeLabel.text =
            "時間：${formatTime(time)} / ${formatTime(durationMs)}"
    }

    private fun formatTime(ms: Int): String {
        val seconds = ms / 1000
        val millis = ms % 1000
        return String.format(
            Locale.US,
            "%02d:%02d.%03d",
            seconds / 60,
            seconds % 60,
            millis
        )
    }

    private fun exportSelectedFrame() {
        val bytes = gifBytes ?: return
        val selectedTime = preview.currentTimeMs

        status.text = "正在匯出選取畫格……"
        setControlsEnabled(false)

        Thread {
            var success = false
            try {
                val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw Exception("GIF 解碼失敗")

                movie.setTime(selectedTime)
                val bitmap = renderFrame(movie)

                try {
                    val filename = "RDW_selected_${timestamp()}.png"
                    success = saveBitmap(bitmap, filename)
                } finally {
                    bitmap.recycle()
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text = if (success) {
                    "單張 PNG 匯出成功！位置：Pictures/REDMI-Dynamic-Watch"
                } else {
                    "匯出失敗，請再試一次"
                }
            }
        }.start()
    }

    private fun exportFrames() {
        val bytes = gifBytes ?: return

        preview.pause()
        playButton.text = "播放"
        status.text = "正在批次匯出，請稍候……"
        setControlsEnabled(false)

        Thread {
            var exported = 0
            try {
                val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
                    ?: throw Exception("GIF 解碼失敗")

                val duration = max(1, movie.duration())
                val frameCount = minOf(120, ceil(duration / 100.0).toInt())
                val prefix = timestamp()

                for (i in 0 until frameCount) {
                    val time = minOf(i * 100, duration - 1)
                    movie.setTime(time)

                    val bitmap = renderFrame(movie)
                    try {
                        val filename =
                            "RDW_${prefix}_frame_${String.format(Locale.US, "%03d", i + 1)}.png"
                        if (saveBitmap(bitmap, filename)) {
                            exported++
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            runOnUiThread {
                setControlsEnabled(true)
                status.text =
                    "批次匯出完成：成功 $exported 張 PNG，位置：Pictures/REDMI-Dynamic-Watch"
            }
        }.start()
    }

    private fun renderFrame(movie: Movie): Bitmap {
        val width = 410
        val height = 502
        val bitmap = Bitmap.createBitmap(
            width,
            height,
            Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)

        val scale = max(
            width.toFloat() / movie.width(),
            height.toFloat() / movie.height()
        )

        val drawWidth = movie.width() * scale
        val drawHeight = movie.height() * scale

        canvas.save()
        canvas.translate(
            (width - drawWidth) / 2f,
            (height - drawHeight) / 2f
        )
        canvas.scale(scale, scale)
        movie.draw(canvas, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        canvas.restore()

        return bitmap
    }

    private fun saveBitmap(bitmap: Bitmap, filename: String): Boolean {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, filename)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(
                MediaStore.Images.Media.RELATIVE_PATH,
                Environment.DIRECTORY_PICTURES + "/REDMI-Dynamic-Watch"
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
                val finished = ContentValues().apply {
                    put(MediaStore.Images.Media.IS_PENDING, 0)
                }
                contentResolver.update(uri, finished, null, null)
                true
            }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            false
        }
    }

    private fun timestamp(): String {
        return SimpleDateFormat(
            "yyyyMMdd_HHmmss",
            Locale.US
        ).format(Date())
    }

    private fun matchWrap(): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    override fun onPause() {
        super.onPause()
        if (::preview.isInitialized) {
            preview.pause()
            if (::playButton.isInitialized) {
                playButton.text = "播放"
            }
        }
    }
}

class GifPreviewView(context: android.content.Context) : View(context) {

    private var movie: Movie? = null
    private var durationMs = 1000
    private var startedAt = 0L

    var currentTimeMs = 0
        private set

    var isPlaying = false
        private set

    private var playbackSpeed = 1f

    var onTimeChanged: ((Int) -> Unit)? = null

    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        isAntiAlias = true
    }

    init {
        setBackgroundColor(Color.BLACK)
    }

    fun setGif(bytes: ByteArray) {
        movie = Movie.decodeByteArray(bytes, 0, bytes.size)
        durationMs = max(1, movie?.duration() ?: 1000)
        currentTimeMs = 0
        isPlaying = false
        invalidate()
    }

    fun setPlaybackSpeed(value: Float) {
        val safeValue = value.coerceIn(0.1f, 2f)
        playbackSpeed = safeValue

        if (isPlaying) {
            startedAt =
                SystemClock.uptimeMillis() -
                (currentTimeMs / playbackSpeed).toLong()
        }
        invalidate()
    }

    fun seekTo(timeMs: Int) {
        currentTimeMs = timeMs.coerceIn(0, durationMs - 1)

        if (isPlaying) {
            startedAt =
                SystemClock.uptimeMillis() -
                (currentTimeMs / playbackSpeed).toLong()
        }

        movie?.setTime(currentTimeMs)
        invalidate()
    }

    fun play() {
        if (movie == null) return

        if (!isPlaying) {
            startedAt =
                SystemClock.uptimeMillis() -
                (currentTimeMs / playbackSpeed).toLong()
            isPlaying = true
            invalidate()
        }
    }

    fun pause() {
        isPlaying = false
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        canvas.drawColor(Color.BLACK)

        val currentMovie = movie ?: return

        if (isPlaying) {
            val elapsed =
                ((SystemClock.uptimeMillis() - startedAt) * playbackSpeed).toInt()

            currentTimeMs = elapsed % durationMs
        }

        currentMovie.setTime(currentTimeMs)

        val scale = max(
            width.toFloat() / currentMovie.width(),
            height.toFloat() / currentMovie.height()
        )

        val drawWidth = currentMovie.width() * scale
        val drawHeight = currentMovie.height() * scale

        canvas.save()
        canvas.translate(
            (width - drawWidth) / 2f,
            (height - drawHeight) / 2f
        )
        canvas.scale(scale, scale)
        currentMovie.draw(canvas, 0f, 0f, paint)
        canvas.restore()

        onTimeChanged?.invoke(currentTimeMs)

        if (isPlaying) {
            postInvalidateOnAnimation()
        }
    }
}
