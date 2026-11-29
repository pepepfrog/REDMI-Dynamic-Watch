Replace MainActivity with clean v1.3 codeat(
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
