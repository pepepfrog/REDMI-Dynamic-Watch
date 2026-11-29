
package tw.redmi.dynamicwatch

import androidx.activity.ComponentActivity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Movie
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {
    private lateinit var preview: GifPreviewView
    private lateinit var status: TextView
    private lateinit var speedLabel: TextView
    private var gifBytes: ByteArray? = null
    private var speed = 1f

    private val pickGif = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) loadGif(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(Color.rgb(15, 18, 25))
        }

        val title = TextView(this).apply {
            text = "REDMI Dynamic Watch"
            textSize = 23f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
        }
        root.addView(title, LinearLayout.LayoutParams(-1, -2))

        val subtitle = TextView(this).apply {
            text = "GIF 匯入 · 動畫預覽 · 410 × 502 影格轉換"
            textSize = 13f
            setTextColor(Color.LTGRAY)
            gravity = Gravity.CENTER
            setPadding(0, pad / 2, 0, pad)
        }
        root.addView(subtitle)

        preview = GifPreviewView(this)
        val previewParams = LinearLayout.LayoutParams(-1, 0, 1f)
        previewParams.gravity = Gravity.CENTER
        root.addView(preview, previewParams)

        status = TextView(this).apply {
            text = "尚未匯入 GIF"
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, pad, 0, pad / 2)
        }
        root.addView(status)

        speedLabel = TextView(this).apply {
            text = "播放速度：1.0×"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        root.addView(speedLabel)

        val speedBar = SeekBar(this).apply {
            max = 19
            progress = 9
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(
                    seekBar: SeekBar?,
                    progress: Int,
                    fromUser: Boolean
                ) {
                    speed = (progress + 1) / 10f
                    speedLabel.text =
                        "播放速度：${"%.1f".format(speed)}×"
                    preview.playbackSpeed = speed
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        root.addView(speedBar)

        val importButton = Button(this).apply {
            text = "匯入 GIF"
            setOnClickListener {
                pickGif.launch(arrayOf("image/gif"))
            }
        }
        root.addView(importButton, LinearLayout.LayoutParams(-1, -2))

        val exportButton = Button(this).apply {
            text = "匯出 410 × 502 PNG 影格"
            isEnabled = false
            setOnClickListener { exportFrames() }
        }
        root.addView(exportButton, LinearLayout.LayoutParams(-1, -2))

        preview.onGifReady = { movie ->
            status.text =
                "已載入：${movie.width()} × ${movie.height()} · ${max(1, movie.duration())} ms"
            exportButton.isEnabled = true
        }

        setContentView(root)
    }

    private fun loadGif(uri: Uri) {
        try {
            val bytes = contentResolver.openInputStream(uri)?.use {
                it.readBytes()
            } ?: throw IllegalStateException("無法讀取檔案")

            val movie = Movie.decodeByteArray(bytes, 0, bytes.size)
                ?: throw IllegalArgumentException("無法解析此 GIF")

            gifBytes = bytes
            preview.setMovie(movie)
            status.text =
                "GIF 已載入：${movie.width()} × ${movie.height()}"
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "匯入失敗：${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportFrames() {
        val bytes = gifBytes ?: return
        val movie = Movie.decodeByteArray(bytes, 0, bytes.size) ?: return
        val duration = max(100, movie.duration())
        val stepMs = 100L
        val frameCount = min(
            120,
            max(1, (duration / stepMs).toInt())
        )

        var saved = 0

        try {
            for (i in 0 until frameCount) {
                val time = (i * stepMs).toInt() % duration
                val bitmap = renderFrame(movie, time, 410, 502)

                val values = ContentValues().apply {
                    put(
                        MediaStore.Images.Media.DISPLAY_NAME,
                        "RDW_frame_%03d.png".format(i + 1)
                    )
                    put(
                        MediaStore.Images.Media.MIME_TYPE,
                        "image/png"
                    )
                    put(
                        MediaStore.Images.Media.RELATIVE_PATH,
                        "Pictures/REDMI-Dynamic-Watch"
                    )
                }

                val uri = contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    values
                ) ?: continue

                contentResolver.openOutputStream(uri)?.use { out ->
                    bitmap.compress(
                        Bitmap.CompressFormat.PNG,
                        100,
                        out
                    )
                }

                bitmap.recycle()
                saved++
            }

            Toast.makeText(
                this,
                "完成：已匯出 $saved 張 PNG 影格至 Pictures/REDMI-Dynamic-Watch",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                "匯出失敗：${e.message}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun renderFrame(
        movie: Movie,
        timeMs: Int,
        width: Int,
        height: Int
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(
            width,
            height,
            Bitmap.Config.ARGB_8888
        )

        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLACK)
        movie.setTime(timeMs)

        val scale = max(
            width.toFloat() / movie.width(),
            height.toFloat() / movie.height()
        )

        val drawW = movie.width() * scale
        val drawH = movie.height() * scale
        val left = (width - drawW) / 2f
        val top = (height - drawH) / 2f

        canvas.save()
        canvas.translate(left, top)
        canvas.scale(scale, scale)
        movie.draw(canvas, 0f, 0f)
        canvas.restore()

        return bitmap
    }

    inner class GifPreviewView(
        context: android.content.Context
    ) : View(context) {

        private var movie: Movie? = null
        private var startedAt = 0L
        var playbackSpeed = 1f
        var onGifReady: ((Movie) -> Unit)? = null

        private val paint = Paint(
            Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG
        )

        fun setMovie(value: Movie) {
            movie = value
            startedAt = SystemClock.uptimeMillis()
            onGifReady?.invoke(value)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawColor(Color.rgb(28, 32, 42))

            val m = movie ?: run {
                paint.color = Color.WHITE
                paint.textSize = 16f
                canvas.drawText(
                    "匯入 GIF 後會在這裡預覽",
                    24f,
                    height / 2f,
                    paint
                )
                return
            }

            val duration = max(1, m.duration())
            val elapsed = (
                (SystemClock.uptimeMillis() - startedAt) *
                    playbackSpeed
            ).toInt()

            m.setTime(elapsed % duration)

            val scale = min(
                width.toFloat() / m.width(),
                height.toFloat() / m.height()
            )

            val x = (width - m.width() * scale) / 2f
            val y = (height - m.height() * scale) / 2f

            canvas.save()
            canvas.translate(x, y)
            canvas.scale(scale, scale)
            m.draw(canvas, 0f, 0f)
            canvas.restore()

            postInvalidateOnAnimation()
        }
    }
}
