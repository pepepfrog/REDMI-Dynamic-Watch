
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var authKeyInput: EditText
    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var deviceButton: Button
    private lateinit var watchfaceListButton: Button
    private lateinit var pickImageButton: Button
    private lateinit var pickFaceButton: Button
    private lateinit var minFaceButton: Button
    private lateinit var installButton: Button

    /** App 產生的測試錶盤檔，安裝時使用。 */
    @Volatile
    private var generatedFace: ByteArray? = null

    /** 兩種免簽章安裝路線：相簿照片（已驗證），或完整自製錶盤（實驗中）。 */
    private enum class InstallMode { ALBUM, FACE }

    /** 目前產生的檔案是哪種路線，決定安裝時用哪套指令。 */
    @Volatile
    private var installMode = InstallMode.ALBUM

    /** 按下某個「選擇照片」鈕後、挑到圖片前，先記住要產生哪種檔案。 */
    @Volatile
    private var pendingGenerateMode = InstallMode.ALBUM

    /** FACE 路線使用的自製錶盤 ID（9 位；韌體在安裝請求就會擋掉非 9/12 位的 ID）。 */
    private val faceWatchfaceId = Rw6FaceEncoder.FACE_TEST_ID.toString()

    private companion object {
        /** 同時在路上、還沒收到 ACK 的資料塊數上限（Mi Fitness 實測最多約 10 塊）。 */
        const val UPLOAD_WINDOW = 10
    }

    private enum class InstallState { IDLE, WAIT_PREPARE_LIGHT, WAIT_INSTALL_STATUS, WAIT_UPLOAD_ACK, UPLOADING, WAIT_FINISH }

    /** 傳送中斷線時，重連成功後自動重傳的剩餘次數。 */
    @Volatile
    private var autoRetryLeft = 0

    @Volatile
    private var retryAfterReconnect = false

    @Volatile
    private var installState = InstallState.IDLE

    private lateinit var snoopButton: Button

    private val snoopPicker =
        registerForActivityResult(
            ActivityResultContracts.GetContent()
        ) { uri ->
            if (uri != null) decodeSnoopLog(uri)
        }

    private val imagePicker =
        registerForActivityResult(
            ActivityResultContracts.GetContent()
        ) { uri ->
            if (uri != null) generateFaceFromImage(uri)
        }
    private lateinit var connectionManager: BluetoothConnectionManager

    private var pendingAction: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                pendingAction?.invoke()
            } else {
                resultText.text = "未授予藍牙權限，無法操作手錶。"
            }
            pendingAction = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        connectionManager = BluetoothConnectionManager(
            object : BluetoothConnectionManager.Listener {

                override fun onStatus(message: String) {
                    if (isFinishing || isDestroyed) return
                    appendDiagnostic("連線狀態：$message")
                }

                override fun onConnected(version: Int, response: String) {
                    if (isFinishing || isDestroyed) return

                    appendDiagnostic(
                        "身分認證成功\n\n" +
                            "SPP 協定版本：V$version\n\n" +
                            "Session Response：\n$response\n\n" +
                            "目前狀態：保持加密連線中\n\n" +
                            "等待接收 Protobuf 命令。"
                    )

                    connectButton.isEnabled = false
                    disconnectButton.isEnabled = true
                    deviceButton.isEnabled = false
                    watchfaceListButton.isEnabled = true
                    installButton.isEnabled = generatedFace != null

                    val face = generatedFace
                    if (retryAfterReconnect && face != null) {
                        retryAfterReconnect = false
                        appendDiagnostic("已重新連線，自動重新上傳自訂照片（剩 $autoRetryLeft 次）……")
                        beginInstall(face)
                    }
                }

                override fun onDisconnected(message: String) {
                    if (isFinishing || isDestroyed) return

                    appendDiagnostic("連線已結束\n$message")

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false
                    deviceButton.isEnabled = true
                    watchfaceListButton.isEnabled = false
                    installButton.isEnabled = false
                    retryAfterReconnect = false
                    connectionManager.quietPackets = false
                    if (installState != InstallState.IDLE) {
                        appendDiagnostic("連線中斷，錶盤安裝已中止。")
                        installState = InstallState.IDLE
                    }
                }

                override fun onError(message: String) {
                    if (isFinishing || isDestroyed) return

                    appendDiagnostic("藍牙錯誤\n$message")

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false
                    deviceButton.isEnabled = true
                    watchfaceListButton.isEnabled = false
                    installButton.isEnabled = false
                    retryAfterReconnect = false
                    connectionManager.quietPackets = false
                    if (installState != InstallState.IDLE) {
                        appendDiagnostic("連線中斷，錶盤安裝已中止。")
                        installState = InstallState.IDLE
                    }
                }

                override fun onDataMessage(
                    message: XiaomiV2Transport.DataMessage
                ) {
                    if (isFinishing || isDestroyed) return

                    answerMusicRequest(message)
                    handleInstallMessage(message)

                    val watchfaceReport = buildWatchfaceListReport(message)

                    val report = buildString {
                        if (watchfaceReport != null) {
                            appendLine(watchfaceReport)
                            appendLine()
                        }

                        appendLine("========== Protobuf 資料解析 ==========")
                        appendLine("Sequence：${message.sequence}")
                        appendLine(
                            "RawChannel：0x${
                                message.rawChannel.toString(16).uppercase()
                            }"
                        )
                        appendLine("Channel：${message.channel}")
                        appendLine("Opcode：${message.opcode}")
                        appendLine("Encrypted：${message.encrypted}")
                        appendLine("WireBytes：${message.wireBodySize}")
                        appendLine("DecodedBytes：${message.body.size}")

                        appendLine()
                        appendLine("【Protobuf 原始資料 HEX】")
                        appendLine(formatHex(message.body))

                        try {
                            val command =
                                XiaomiProtoParser.parseCommand(message.body)

                            appendLine()
                            appendLine("【Command 資訊】")
                            appendLine("Command Type：${command.type}")
                            appendLine(
                                "Command Subtype：${command.subtype ?: "未提供"}"
                            )
                            appendLine(
                                "Command Status：${command.status ?: "未提供"}"
                            )

                            appendLine()
                            appendLine("【Protobuf Fields 與巢狀欄位】")
                            appendLine(formatFields(command.fields))

                            appendLine()
                            append("Command 解析成功")

                        } catch (commandError: Exception) {

                            appendLine()
                            appendLine(
                                "Command 結構解析未成功：${commandError.message}"
                            )

                            try {
                                val fields =
                                    XiaomiProtoParser.parseFields(message.body)

                                appendLine()
                                appendLine("【一般 Protobuf 欄位與巢狀欄位】")
                                appendLine(formatFields(fields))

                                appendLine()
                                append("Protobuf 欄位解析成功")

                            } catch (fieldError: Exception) {
                                appendLine()
                                append(
                                    "Protobuf 欄位解析失敗：${fieldError.message}"
                                )
                            }
                        }

                        appendLine()
                        append("======================================")
                    }

                    appendDiagnostic(report)
                }
            }
        )

        buildInterface()
    }

    /**
     * 若收到的是錶盤列表回應（type 4 / subtype 0），整理成好讀的清單。
     */
    private fun buildWatchfaceListReport(
        message: XiaomiV2Transport.DataMessage
    ): String? {
        val command = try {
            XiaomiProtoParser.parseCommand(message.body)
        } catch (e: Exception) {
            return null
        }

        if (!XiaomiWatchfaceProtocol.isWatchfaceListResponse(command)) {
            return null
        }

        val watchfaces = try {
            XiaomiWatchfaceProtocol.parseWatchfaceList(message.body)
        } catch (e: Exception) {
            return "========== 手錶錶盤列表 ==========\n" +
                "收到錶盤回應，但解析失敗：${e.message}"
        }

        return buildString {
            appendLine("========== 手錶錶盤列表 ==========")
            appendLine("Command Status：${command.status ?: "未提供"}")

            if (watchfaces == null) {
                append("回應中沒有錶盤列表欄位，請把下方 HEX 貼給開發者分析。")
                return@buildString
            }

            appendLine("共 ${watchfaces.size} 個錶盤")

            watchfaces.forEachIndexed { index, face ->
                appendLine()
                appendLine("#${index + 1}${if (face.active) "（目前使用中）" else ""}")
                appendLine("ID：${face.id ?: "未提供"}")
                appendLine("名稱：${face.name ?: "未提供"}")
                appendLine("可刪除：${if (face.canDelete) "是" else "否"}")
                if (face.otherFields.isNotEmpty()) {
                    appendLine(
                        "其他欄位：" + face.otherFields.entries
                            .joinToString { "${it.key}=${it.value}" }
                    )
                }
            }
        }.trimEnd()
    }

    // ---------------- 產生與安裝測試錶盤 ----------------

    /**
     * 產生一張純色的最小 .face：背景只有一種顏色，LZ4 幾乎壓到底，整個檔只有幾 KB。
     * 用來判斷手錶的 status 3（空間不足）是「總空間滿了」還是「單張錶盤有大小上限」：
     * 連這麼小的檔都回 3 → 是總空間；小檔可以、照片不行 → 是單張大小上限。
     */
    private fun generateMinimalFace() {
        pickImageButton.isEnabled = false
        pickFaceButton.isEnabled = false
        minFaceButton.isEnabled = false
        appendDiagnostic("正在產生純色最小測試錶盤……")

        Thread {
            val result = try {
                val pixels = IntArray(Rw6FaceEncoder.SCREEN_WIDTH * Rw6FaceEncoder.SCREEN_HEIGHT) {
                    0xFF203040.toInt() // 深藍灰，單一顏色
                }
                val face = Rw6FaceEncoder.buildStaticFace(
                    watchfaceId = Rw6FaceEncoder.FACE_TEST_ID,
                    name = "RDW Mini",
                    argb = pixels
                )
                val file = java.io.File(getExternalFilesDir(null), "rdw_face_min.face")
                file.writeBytes(face)
                generatedFace = face
                installMode = InstallMode.FACE
                "純色最小測試錶盤產生完成\n\n" +
                    "槽位 ID：$faceWatchfaceId\n" +
                    "大小：${face.size} bytes\n" +
                    "已存到：${file.absolutePath}\n\n" +
                    "按下方「寫入手錶」測試。這麼小還回空間不足，就是手錶總空間滿了。"
            } catch (e: Exception) {
                "產生最小測試錶盤失敗：${e.message ?: e.javaClass.simpleName}"
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                appendDiagnostic(result)
                pickImageButton.isEnabled = true
                pickFaceButton.isEnabled = true
                minFaceButton.isEnabled = true
                installButton.isEnabled = generatedFace != null && disconnectButton.isEnabled
            }
        }.start()
    }

    private fun generateFaceFromImage(uri: Uri) {
        val mode = pendingGenerateMode
        pickImageButton.isEnabled = false
        pickFaceButton.isEnabled = false
        minFaceButton.isEnabled = false
        appendDiagnostic(
            if (mode == InstallMode.FACE) "正在把圖片包成自製 .face 錶盤檔……"
            else "正在把圖片轉成錶盤檔……"
        )

        Thread {
            val result = try {
                val pixels = loadScreenPixels(uri)
                if (mode == InstallMode.FACE) {
                    val face = Rw6FaceEncoder.buildStaticFace(
                        watchfaceId = Rw6FaceEncoder.FACE_TEST_ID,
                        name = "RDW Face",
                        argb = pixels
                    )
                    val file = java.io.File(getExternalFilesDir(null), "rdw_face.face")
                    file.writeBytes(face)
                    generatedFace = face
                    installMode = InstallMode.FACE
                    "自製錶盤檔（.face / lqsw）產生完成\n\n" +
                        "槽位 ID：$faceWatchfaceId\n" +
                        "大小：${face.size} bytes\n" +
                        "已存到：${file.absolutePath}\n\n" +
                        "按下方「寫入手錶」會用免簽章流程測試 6 Lite 收不收。"
                } else {
                    val face = Rw6FaceEncoder.encodeAlbumRgb565(argb = pixels)
                    val file = java.io.File(getExternalFilesDir(null), "rdw_album.bin")
                    file.writeBytes(face)
                    generatedFace = face
                    installMode = InstallMode.ALBUM
                    "自訂照片影格產生完成\n\n" +
                        "格式：raw RGB565 LE（${Rw6FaceEncoder.SCREEN_WIDTH}×${Rw6FaceEncoder.SCREEN_HEIGHT}）\n" +
                        "大小：${face.size} bytes\n" +
                        "已存到：${file.absolutePath}"
                }
            } catch (e: Exception) {
                "產生錶盤檔失敗：${e.message ?: e.javaClass.simpleName}"
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                appendDiagnostic(result)
                pickImageButton.isEnabled = true
                pickFaceButton.isEnabled = true
                minFaceButton.isEnabled = true
                installButton.isEnabled = generatedFace != null && disconnectButton.isEnabled
            }
        }.start()
    }

    /** 讀取圖片，置中裁切並縮放成 410×502，回傳 ARGB 像素。 */
    private fun loadScreenPixels(uri: Uri): IntArray {
        val w = Rw6FaceEncoder.SCREEN_WIDTH
        val h = Rw6FaceEncoder.SCREEN_HEIGHT

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalArgumentException("無法讀取圖片尺寸")
        }

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) {
            sample *= 2
        }

        val source = contentResolver.openInputStream(uri).use {
            BitmapFactory.decodeStream(
                it, null,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            )
        } ?: throw IllegalArgumentException("無法解碼圖片")

        val scale = maxOf(w.toFloat() / source.width, h.toFloat() / source.height)
        val cropW = (w / scale).toInt().coerceAtMost(source.width)
        val cropH = (h / scale).toInt().coerceAtMost(source.height)
        val left = (source.width - cropW) / 2
        val top = (source.height - cropH) / 2

        val target = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(target).apply {
            drawColor(android.graphics.Color.BLACK)
            drawBitmap(
                source,
                Rect(left, top, left + cropW, top + cropH),
                Rect(0, 0, w, h),
                Paint(Paint.FILTER_BITMAP_FLAG)
            )
        }
        source.recycle()

        val pixels = IntArray(w * h)
        target.getPixels(pixels, 0, w, 0, 0, w, h)
        target.recycle()

        // 錶盤背景一律不透明。
        for (i in pixels.indices) pixels[i] = pixels[i] or (0xFF shl 24)
        return pixels
    }

    // ---------------- 解析藍牙 HCI 記錄 ----------------

    private fun readAuthKeyOrNull(): ByteArray? {
        val hex = authKeyInput.text.toString().trim()
            .removePrefix("0x").removePrefix("0X").replace(" ", "")
        if (!Regex("(?i)^[0-9a-f]{32}$").matches(hex)) return null
        return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun startSnoopPick() {
        if (readAuthKeyOrNull() == null) {
            appendDiagnostic(
                "請先在上方輸入 32 位 Auth Key，再按「解析藍牙記錄」。\n" +
                    "金鑰只在手機上用來解密，不會存檔，也不會寫進報告。"
            )
            return
        }
        snoopPicker.launch("*/*")
    }

    private fun displayName(uri: Uri): String {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (i >= 0 && c.moveToFirst()) c.getString(i) else null
            } ?: uri.lastPathSegment ?: "log"
        } catch (_: Exception) {
            uri.lastPathSegment ?: "log"
        }
    }

    private fun decodeSnoopLog(uri: Uri) {
        val key = readAuthKeyOrNull() ?: return
        authKeyInput.text.clear()
        snoopButton.isEnabled = false
        appendDiagnostic("正在解析藍牙記錄，檔案大的話需要一點時間……")

        Thread {
            val message = try {
                val name = displayName(uri)
                val result = contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "無法開啟檔案" }
                    XiaomiSnoopDecoder.decode(input, name, key)
                }
                val dir = getExternalFilesDir(null)
                val reportFile = java.io.File(dir, "snoop_report.txt")
                reportFile.writeText(result.report)
                val saved = result.uploadedFiles.mapIndexed { i, bytes ->
                    java.io.File(dir, "snoop_upload_${i + 1}.bin").apply { writeBytes(bytes) }.name
                }
                buildString {
                    appendLine("藍牙記錄解析完成")
                    appendLine()
                    appendLine(result.summary)
                    appendLine()
                    appendLine("完整報告：${reportFile.absolutePath}")
                    if (saved.isNotEmpty()) appendLine("還原的檔案：${saved.joinToString()}")
                    appendLine()
                    appendLine("（請把 snoop_report.txt 和還原的檔案上傳給開發者）")
                    appendLine()
                    append(result.report.take(3000))
                }
            } catch (e: Exception) {
                "解析藍牙記錄失敗：${e.message ?: e.javaClass.simpleName}"
            } finally {
                key.fill(0)
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                appendDiagnostic(message)
                snoopButton.isEnabled = true
            }
        }.start()
    }

    private fun confirmInstall() {
        val face = generatedFace ?: return
        val (titleText, msgText) = if (installMode == InstallMode.FACE) {
            "測試安裝自製錶盤（免簽章）？" to
                "這會用免簽章的完整錶盤流程（type 4/sub 4 + 版本碼）把自製 .face 寫入手錶" +
                    "（槽位 $faceWatchfaceId，${face.size} bytes），裝完自動切過去。\n\n" +
                    "這是實驗性測試：如果 6 Lite 回 status 6，代表它仍要求簽章，會自動中止，不會影響手錶。\n" +
                    "失敗或樣式不對時可以在 Mi Fitness 換回原本的錶盤。"
        } else {
            "把自訂照片設成手錶錶盤？" to
                "這會用「自訂照片」流程（免簽章）把這張圖寫入手錶的相簿背景" +
                    "（槽位 ${XiaomiCustomPhotoInstaller.ALBUM_WATCHFACE_ID}，${face.size} bytes）。\n\n" +
                    "失敗時可以在 Mi Fitness 換回原本的錶盤。"
        }

        AlertDialog.Builder(this)
            .setTitle(titleText)
            .setMessage(msgText)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (installMode == InstallMode.FACE) "測試" else "設定") { _, _ -> startInstall(face) }
            .show()
    }

    private fun startInstall(face: ByteArray) {
        autoRetryLeft = 2
        retryAfterReconnect = false
        beginInstall(face)
    }

    private fun beginInstall(face: ByteArray) {
        installButton.isEnabled = false
        if (installMode == InstallMode.FACE) {
            installState = InstallState.WAIT_INSTALL_STATUS
            appendDiagnostic(
                "步驟 1/3：送出完整錶盤「安裝請求」（type 4/sub 4，含版本碼 ${XiaomiWatchfaceInstaller.DEFAULT_VERSION_CODE}），等待手錶回應……"
            )
            sendCommandInBackground(
                XiaomiWatchfaceInstaller.buildInstallStart(faceWatchfaceId, face.size),
                "安裝請求"
            )
            return
        }

        installState = InstallState.WAIT_PREPARE_LIGHT
        appendDiagnostic("步驟 1/3：送出自訂照片「準備上傳」（type 4/sub 11），等待手錶回應……")

        sendCommandInBackground(
            XiaomiCustomPhotoInstaller.buildPrepareLight(XiaomiCustomPhotoInstaller.ALBUM_WATCHFACE_ID),
            "準備上傳（前導）"
        )
    }

    /** 前導 sub 11 通過後，照 Mi Fitness 的順序送 type 2/sub 67，再送完整的 sub 11。 */
    private fun sendFullPrepare(face: ByteArray) {
        installState = InstallState.WAIT_INSTALL_STATUS
        Thread {
            val error = try {
                val seq = connectionManager.sendEncryptedCommand(
                    XiaomiWatchfaceProtocol.CHANNEL_PROTOBUF_COMMAND,
                    XiaomiCustomPhotoInstaller.buildSystem67()
                )
                connectionManager.awaitCommandAck(seq)
                val seq2 = connectionManager.sendEncryptedCommand(
                    XiaomiWatchfaceProtocol.CHANNEL_PROTOBUF_COMMAND,
                    XiaomiCustomPhotoInstaller.buildPrepare(
                        XiaomiCustomPhotoInstaller.ALBUM_WATCHFACE_ID,
                        face,
                        "RDW Photo"
                    )
                )
                if (connectionManager.awaitCommandAck(seq2)) null else "手錶沒有回 ACK"
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }
            if (error != null) runOnUiThread { failInstall("準備上傳失敗：$error") }
        }.start()
    }

    /**
     * 手錶會不定時送 type 18 / subtype 0 詢問音樂播放狀態。Mi Fitness 會馬上回
     * type 18 / subtype 1；不回的話手錶過一陣子會主動關掉連線（上傳到一半斷線的原因）。
     * 這裡照 Mi Fitness 的最小回應：music(20).info(1) { state = 0（沒在播放）, volume = 24 }。
     */
    private fun answerMusicRequest(message: XiaomiV2Transport.DataMessage) {
        val command = try {
            XiaomiProtoParser.parseCommand(message.body)
        } catch (e: Exception) {
            return
        }
        if (command.type != 18 || (command.subtype ?: 0) != 0) return

        val reply = byteArrayOf(
            0x08, 0x12, 0x10, 0x01, 0xA2.toByte(), 0x01, 0x06,
            0x0A, 0x04, 0x08, 0x00, 0x10, 0x18
        )
        Thread {
            try {
                connectionManager.sendEncryptedCommand(
                    XiaomiWatchfaceProtocol.CHANNEL_PROTOBUF_COMMAND,
                    reply
                )
            } catch (_: Exception) {
            }
        }.start()
        appendDiagnostic("已回覆手錶的音樂狀態詢問（type 18/sub 1）。")
    }

    private fun sendCommandInBackground(command: ByteArray, label: String) {
        Thread {
            val error = try {
                val seq = connectionManager.sendEncryptedCommand(
                    XiaomiWatchfaceProtocol.CHANNEL_PROTOBUF_COMMAND,
                    command
                )
                if (connectionManager.awaitCommandAck(seq)) null else "手錶沒有回 ACK"
            } catch (e: Exception) {
                e.message ?: e.javaClass.simpleName
            }

            if (error != null) {
                runOnUiThread { failInstall("$label 失敗：$error") }
            }
        }.start()
    }

    private fun handleInstallMessage(message: XiaomiV2Transport.DataMessage) {
        if (installState == InstallState.IDLE) return

        val command = try {
            XiaomiProtoParser.parseCommand(message.body)
        } catch (e: Exception) {
            return
        }

        if (installMode == InstallMode.FACE) {
            handleFaceMessage(command)
            return
        }

        when {
            XiaomiCustomPhotoInstaller.isPrepareResponse(command) &&
                installState == InstallState.WAIT_PREPARE_LIGHT -> {
                val status = XiaomiCustomPhotoInstaller.parsePrepareStatus(command)
                if (status != 0L) return failInstall("手錶拒絕前導準備，status=${status ?: "未提供"}。")
                val face = generatedFace ?: return failInstall("照片影格不見了")
                appendDiagnostic("前導準備通過，送出完整準備資訊……")
                sendFullPrepare(face)
            }

            XiaomiCustomPhotoInstaller.isPrepareResponse(command) &&
                installState == InstallState.WAIT_INSTALL_STATUS -> {
                val status = XiaomiCustomPhotoInstaller.parsePrepareStatus(command)
                when (status) {
                    0L -> {
                        val face = generatedFace ?: return failInstall("照片影格不見了")
                        installState = InstallState.WAIT_UPLOAD_ACK
                        appendDiagnostic("手錶同意上傳（status=0）。\n步驟 2/3：送出上傳請求（檔案類型 48）……")
                        sendCommandInBackground(
                            XiaomiCustomPhotoInstaller.buildUploadRequest(face),
                            "上傳請求"
                        )
                    }
                    else -> failInstall("手錶拒絕上傳，status=${status ?: "未提供"}。")
                }
            }

            XiaomiCustomPhotoInstaller.isUploadResponse(command) &&
                installState == InstallState.WAIT_UPLOAD_ACK -> {
                val ack = XiaomiCustomPhotoInstaller.parseUploadAck(command)
                    ?: return failInstall("上傳回應缺少 dataUploadAck。")

                if (ack.unknown2 != 0L) {
                    return failInstall("上傳回應異常：unknown2=${ack.unknown2}")
                }
                if (ack.resumePosition != 0L) {
                    // 先記錄下來弄清楚單位，這一版仍從頭傳。
                    appendDiagnostic("手錶回報 resumePosition=${ack.resumePosition}（先從頭傳）")
                }

                val chunkSize = ack.chunkSize ?: XiaomiCustomPhotoInstaller.DEFAULT_CHUNK_SIZE
                installState = InstallState.UPLOADING
                uploadChunks(chunkSize)
            }

            XiaomiCustomPhotoInstaller.isFinishResponse(command) &&
                installState == InstallState.WAIT_FINISH -> {
                val savedName = XiaomiCustomPhotoInstaller.parseFinishName(command)
                appendDiagnostic(
                    "手錶回報已存成相簿背景" +
                        (savedName?.let { "（$it）" } ?: "") + "。\n" +
                        "請看手錶畫面，在手錶上把錶盤切到自訂照片／相簿錶盤確認。"
                )
                installState = InstallState.IDLE
                autoRetryLeft = 0
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                installButton.isEnabled = disconnectButton.isEnabled
            }
        }
    }

    /** PrepareStatus enum（小米 wear_common.proto）對照，給診斷訊息用。 */
    private fun prepareStatusName(status: Long?): String = when (status) {
        0L -> "READY 可以上傳"
        1L -> "BUSY 忙碌中"
        2L -> "DUPLICATED 已存在同一個"
        3L -> "LOW_STORAGE 空間不足"
        4L -> "LOW_BATTERY 電量不足"
        5L -> "DOWNGRADE 版本倒退"
        6L -> "OP_NOT_SUPPORT 不支援此操作"
        7L -> "EXCEED_QUANTITY_LIMIT 超過數量上限"
        8L -> "NETWORK_ERROR 網路錯誤"
        255L -> "FAILED 失敗"
        else -> "未知"
    }

    /** 處理免簽章完整錶盤（FACE）路線的手錶回應。 */
    private fun handleFaceMessage(command: XiaomiProtoParser.Command) {
        when {
            XiaomiWatchfaceInstaller.isInstallResponse(command) &&
                installState == InstallState.WAIT_INSTALL_STATUS -> {
                val reply = XiaomiWatchfaceInstaller.parsePrepareReply(command)
                if (reply.commandStatus != null && reply.commandStatus != 0L) {
                    return failInstall("手錶命令層回報錯誤 status=${reply.commandStatus}。")
                }
                when (reply.prepareStatus) {
                    0L, null -> {
                        val face = generatedFace ?: return failInstall("錶盤檔不見了")
                        installState = InstallState.WAIT_UPLOAD_ACK
                        val sliceNote = reply.expectedSliceLength?.let { "，手錶建議每塊 $it bytes" } ?: ""
                        appendDiagnostic("手錶同意安裝（免簽章，status=${reply.prepareStatus ?: "空=視為同意"}$sliceNote）。\n步驟 2/3：送出上傳請求（檔案類型 16）……")
                        sendCommandInBackground(
                            XiaomiWatchfaceInstaller.buildUploadRequest(face),
                            "上傳請求"
                        )
                    }
                    3L -> failInstall(
                        "手錶回 status 3 = LOW_STORAGE（空間不足）。好消息：安裝請求本身已被接受，只差空間。\n" +
                            "請在 Mi Fitness 刪掉幾個手錶上的錶盤（留 1～2 個）再試；或先用「最小測試錶盤」測。"
                    )
                    6L -> failInstall(
                        "手錶回 status 6 = OP_NOT_SUPPORT（不支援此操作）。這版韌體不接受這個安裝請求。"
                    )
                    else -> failInstall("手錶拒絕安裝，status=${reply.prepareStatus}（${prepareStatusName(reply.prepareStatus)}）。")
                }
            }

            XiaomiWatchfaceInstaller.isUploadResponse(command) &&
                installState == InstallState.WAIT_UPLOAD_ACK -> {
                val ack = XiaomiWatchfaceInstaller.parseUploadAck(command)
                    ?: return failInstall("上傳回應缺少 dataUploadAck。")
                if (ack.unknown2 != 0L) {
                    return failInstall("上傳回應異常：unknown2=${ack.unknown2}")
                }
                if (ack.resumePosition != 0L) {
                    appendDiagnostic("手錶回報 resumePosition=${ack.resumePosition}（先從頭傳）")
                }
                val chunkSize = ack.chunkSize ?: XiaomiWatchfaceInstaller.DEFAULT_CHUNK_SIZE
                installState = InstallState.UPLOADING
                uploadChunks(chunkSize)
            }

            XiaomiWatchfaceInstaller.isInstallResultResponse(command) &&
                installState == InstallState.WAIT_FINISH -> {
                // InstallResult.Code：2 INSTALL_SUCCESS / 3 INSTALL_USED 代表成功；0/1 代表失敗。
                val code = XiaomiWatchfaceInstaller.parseInstallResultCode(command)
                if (code != null && code != 2L && code != 3L) {
                    val name = if (code == 0L) "VERIFY_FAILED 驗證失敗" else "INSTALL_FAILED 安裝失敗"
                    return failInstall("手錶回報安裝失敗（type 4/sub 5，code=$code $name）。")
                }
                appendDiagnostic("手錶回報安裝成功（type 4/sub 5，code=${code ?: "空"}）。\n步驟 3/3：切換到剛裝好的錶盤（type 4/sub 1）……")
                installState = InstallState.IDLE
                autoRetryLeft = 0
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                sendCommandInBackground(
                    XiaomiWatchfaceInstaller.buildActivate(faceWatchfaceId),
                    "切換錶盤"
                )
                appendDiagnostic("完成！如果手錶換成了自製錶盤，代表 6 Lite 接受免簽章完整錶盤，接下來就能加動畫元件了。")
                installButton.isEnabled = disconnectButton.isEnabled
            }
        }
    }

    private fun uploadChunks(chunkSize: Int) {
        val face = generatedFace ?: return failInstall("錶盤檔不見了")
        val chunks = if (installMode == InstallMode.FACE) {
            XiaomiWatchfaceInstaller.buildChunks(face, chunkSize)
        } else {
            XiaomiCustomPhotoInstaller.buildChunks(face, chunkSize)
        }
        appendDiagnostic("步驟 3/3：開始傳送，共 ${chunks.size} 塊（每塊 $chunkSize bytes）……")
        connectionManager.quietPackets = true
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        Thread {
            try {
                // 照 Mi Fitness 的做法連續送，不要每塊都等 ACK：手錶大約每 6 塊才回一次
                // 累積 ACK，逐塊等待會讓每塊卡 1.3 秒，整張圖要傳 4 分多鐘。
                val window = UPLOAD_WINDOW
                val inFlight = java.util.ArrayDeque<Pair<Int, Int>>() // (序號, 第幾塊)
                val startedAt = android.os.SystemClock.elapsedRealtime()
                var lastReported = 0

                fun awaitOldest() {
                    val (seq, index) = inFlight.pollFirst() ?: return
                    if (!connectionManager.awaitCommandAck(seq, 10000L)) {
                        throw java.io.IOException("第 ${index + 1} 塊等 10 秒都沒有收到 ACK")
                    }
                    val done = index + 1
                    if (done == chunks.size || done - lastReported >= 20) {
                        lastReported = done
                        runOnUiThread {
                            appendDiagnostic("已傳送 $done/${chunks.size} 塊（${done * 100 / chunks.size}%）")
                        }
                    }
                }

                chunks.forEachIndexed { i, chunk ->
                    if (installState != InstallState.UPLOADING) return@Thread
                    while (inFlight.size >= window) awaitOldest()
                    val seq = connectionManager.sendPlaintextCommand(
                        XiaomiCustomPhotoInstaller.CHANNEL_FILE_DATA,
                        chunk
                    )
                    inFlight.addLast(seq to i)
                }
                while (inFlight.isNotEmpty()) awaitOldest()

                val seconds = (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000.0
                runOnUiThread {
                    appendDiagnostic(String.format(java.util.Locale.ROOT, "傳送耗時 %.1f 秒。", seconds))
                }
                runOnUiThread {
                    connectionManager.quietPackets = false
                    installState = InstallState.WAIT_FINISH
                    appendDiagnostic("檔案已全部送出，等待手錶回報安裝結果……")
                    // FACE 路線保險：萬一手錶不主動回 sub5，4 秒後仍直接切換，避免卡在等待。
                    if (installMode == InstallMode.FACE) {
                        installButton.postDelayed({
                            if (!isFinishing && !isDestroyed && installState == InstallState.WAIT_FINISH) {
                                appendDiagnostic("手錶沒有主動回安裝結果，直接嘗試切換到自製錶盤……")
                                installState = InstallState.IDLE
                                autoRetryLeft = 0
                                this@BluetoothDiagnosticActivity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                                sendCommandInBackground(
                                    XiaomiWatchfaceInstaller.buildActivate(faceWatchfaceId),
                                    "切換錶盤"
                                )
                                installButton.isEnabled = disconnectButton.isEnabled
                            }
                        }, 4000L)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    val reason = "傳送失敗：${e.message ?: e.javaClass.simpleName}"
                    if (autoRetryLeft > 0) {
                        autoRetryLeft--
                        retryAfterReconnect = true
                        appendDiagnostic("$reason\n等 App 自動重新連線後會再試一次。")
                    }
                    failInstall(reason)
                }
            }
        }.start()
    }

    private fun failInstall(reason: String) {
        if (isFinishing || isDestroyed) return
        connectionManager.quietPackets = false
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        installState = InstallState.IDLE
        appendDiagnostic("錶盤安裝中止\n$reason")
        installButton.isEnabled = generatedFace != null && disconnectButton.isEnabled
    }

    private fun requestWatchfaceList() {
        watchfaceListButton.isEnabled = false
        appendDiagnostic("正在讀取手錶錶盤列表（唯讀，不會修改手錶）……")

        Thread {
            val result = try {
                val sequence = connectionManager.sendEncryptedCommand(
                    XiaomiWatchfaceProtocol.CHANNEL_PROTOBUF_COMMAND,
                    XiaomiWatchfaceProtocol.buildWatchfaceListRequest()
                )

                val acked = connectionManager.awaitCommandAck(sequence)

                if (acked) {
                    "手錶已確認收到錶盤列表請求（ACK），等待回應……"
                } else {
                    "手錶沒有在時間內回 ACK，若稍後仍沒有錶盤列表，代表此指令可能不適用。"
                }
            } catch (e: Exception) {
                "送出錶盤列表請求失敗：${e.message}"
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                appendDiagnostic(result)
                watchfaceListButton.isEnabled = disconnectButton.isEnabled
            }
        }.start()
    }

    private fun formatHex(data: ByteArray): String {
        if (data.isEmpty()) return "(空資料)"

        val limit = minOf(data.size, 256)

        val hex = data.take(limit).joinToString(" ") { byte ->
            (byte.toInt() and 0xFF)
                .toString(16)
                .uppercase()
                .padStart(2, '0')
        }

        return if (data.size > limit) {
            "$hex\n... 已省略 ${data.size - limit} Bytes"
        } else {
            hex
        }
    }

    private fun formatFields(
        fields: List<XiaomiProtoParser.Field>,
        depth: Int = 0
    ): String {
        return buildString {
            fields.forEachIndexed { index, field ->

                val indent = "  ".repeat(depth)

                appendLine("${indent}Field Index：$index")
                appendLine("${indent}Field Number：${field.number}")
                appendLine("${indent}WireType：${field.wireType}")

                when {
                    field.varint != null -> {
                        appendLine("${indent}Varint：${field.varint}")
                        appendLine(
                            "${indent}Varint HEX：0x${
                                field.varint.toString(16).uppercase()
                            }"
                        )
                    }

                    field.bytes != null -> {
                        appendLine(
                            "${indent}Bytes Length：${field.bytes.size}"
                        )
                        appendLine(
                            "${indent}Bytes HEX：${formatHex(field.bytes)}"
                        )
                    }

                    else -> {
                        appendLine("${indent}Value：無資料")
                    }
                }

                val nested = field.nestedFields

                if (!nested.isNullOrEmpty()) {
                    appendLine("${indent}【Nested Protobuf】")
                    appendLine(
                        formatFields(
                            fields = nested,
                            depth = depth + 1
                        )
                    )
                }
            }
        }.trimEnd()
    }

    private fun appendDiagnostic(message: String) {
        if (!::resultText.isInitialized) return

        val previous = resultText.text.toString()
            .lines()
            .take(300)
            .joinToString("\n")

        resultText.text =
            "$message\n\n---------- 先前診斷紀錄 ----------\n$previous"
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val title = TextView(this).apply {
            text = "REDMI Watch 身分認證診斷"
            textSize = 22f
        }

        resultText = TextView(this).apply {
            text =
                "等待操作。\n\n" +
                    "目標裝置：REDMI Watch 6 Lite\n" +
                    "型號：M2565W1"
            textSize = 15f
            setPadding(0, 24, 0, 20)
        }

        val authLabel = TextView(this).apply {
            text = "Auth Key（32 位十六進位）"
            textSize = 15f
        }

        authKeyInput = EditText(this).apply {
            hint = "輸入 32 位 Auth Key"
            inputType =
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            setSingleLine(true)
        }

        val authNote = TextView(this).apply {
            text = "金鑰只在本次連線時使用，不會儲存至檔案或設定。"
            textSize = 12f
            setPadding(0, 4, 0, 16)
        }

        deviceButton = Button(this).apply {
            text = "讀取已配對裝置"
            setOnClickListener {
                checkPermissionAndRun {
                    showBondedDevices()
                }
            }
        }

        connectButton = Button(this).apply {
            text = "連線並執行身分認證"
            setOnClickListener {
                checkPermissionAndRun {
                    connectToWatch()
                }
            }
        }

        disconnectButton = Button(this).apply {
            text = "中斷連線"
            isEnabled = false
            setOnClickListener {
                isEnabled = false
                connectionManager.disconnect()
            }
        }

        watchfaceListButton = Button(this).apply {
            text = "讀取手錶錶盤列表（唯讀）"
            isEnabled = false
            setOnClickListener {
                requestWatchfaceList()
            }
        }

        pickImageButton = Button(this).apply {
            text = "選擇照片產生自訂錶盤影格"
            setOnClickListener {
                pendingGenerateMode = InstallMode.ALBUM
                imagePicker.launch("image/*")
            }
        }

        pickFaceButton = Button(this).apply {
            text = "選擇照片產生自製錶盤（.face，免簽章測試）"
            setOnClickListener {
                pendingGenerateMode = InstallMode.FACE
                imagePicker.launch("image/*")
            }
        }

        minFaceButton = Button(this).apply {
            text = "產生最小測試錶盤（純色，約數 KB，測空間上限）"
            setOnClickListener { generateMinimalFace() }
        }

        installButton = Button(this).apply {
            text = "寫入手錶（會依上面選的路線安裝）"
            isEnabled = false
            setOnClickListener { confirmInstall() }
        }

        snoopButton = Button(this).apply {
            text = "解析藍牙記錄（需先輸入 Auth Key）"
            setOnClickListener { startSnoopPick() }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(authLabel)
        root.addView(authKeyInput)
        root.addView(authNote)
        root.addView(deviceButton)
        root.addView(connectButton)
        root.addView(watchfaceListButton)
        root.addView(pickImageButton)
        root.addView(pickFaceButton)
        root.addView(minFaceButton)
        root.addView(installButton)
        root.addView(snoopButton)
        root.addView(disconnectButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun checkPermissionAndRun(action: () -> Unit) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingAction = action

            permissionLauncher.launch(
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            action()
        }
    }

    @SuppressLint("MissingPermission")
    private fun getBluetoothAdapter() =
        (
            getSystemService(BLUETOOTH_SERVICE)
                as BluetoothManager
        ).adapter

    @SuppressLint("MissingPermission")
    private fun findWatchDevice(): BluetoothDevice? {
        return getBluetoothAdapter()
            ?.bondedDevices
            ?.firstOrNull {
                val name = it.name ?: ""

                name.contains("6 Lite", true) ||
                    name.contains("M2565W1", true) ||
                    name.contains("REDMI Watch 6 Lite", true)
            }
    }

    @SuppressLint("MissingPermission")
    private fun showBondedDevices() {
        try {
            val adapter = getBluetoothAdapter()

            if (adapter == null || !adapter.isEnabled) {
                resultText.text = "請先開啟手機藍牙。"
                return
            }

            val devices = adapter.bondedDevices.sortedBy {
                it.name ?: ""
            }

            resultText.text = if (devices.isEmpty()) {
                "目前沒有已配對裝置。"
            } else {
                devices.joinToString("\n\n") {
                    "名稱：${it.name ?: "未命名"}\n" +
                        "藍牙類型：${it.type}\n" +
                        "位址：${it.address}"
                }
            }

        } catch (e: Exception) {
            resultText.text = "讀取裝置失敗：${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToWatch() {
        val authKeyHex = authKeyInput.text
            .toString()
            .trim()
            .removePrefix("0x")
            .removePrefix("0X")
            .replace(" ", "")

        if (!Regex("(?i)^[0-9a-f]{32}$").matches(authKeyHex)) {
            resultText.text =
                "Auth Key 格式錯誤。\n\n" +
                    "請輸入 32 個十六進位字元，也就是 16 bytes。"
            return
        }

        val adapter = try {
            getBluetoothAdapter()
        } catch (e: Exception) {
            resultText.text = "取得藍牙介面失敗：${e.message}"
            return
        }

        if (adapter == null || !adapter.isEnabled) {
            resultText.text = "請先開啟手機藍牙。"
            return
        }

        val device = try {
            findWatchDevice()
        } catch (e: Exception) {
            resultText.text = "讀取手錶資料失敗：${e.message}"
            return
        }

        if (device == null) {
            resultText.text =
                "找不到已配對的 REDMI Watch 6 Lite。\n\n" +
                    "請確認手錶已透過 Mi Fitness 配對。"
            return
        }

        val authKeyBytes = try {
            ByteArray(16) { index ->
                authKeyHex
                    .substring(index * 2, index * 2 + 2)
                    .toInt(16)
                    .toByte()
            }
        } catch (e: Exception) {
            resultText.text = "Auth Key 轉換失敗：${e.message}"
            return
        }

        connectButton.isEnabled = false
        disconnectButton.isEnabled = true
        deviceButton.isEnabled = false

        resultText.text =
            "準備進行身分認證……\n\n" +
                "裝置：${device.name}\n" +
                "型號：M2565W1\n\n" +
                "執行流程：\n" +
                "1. 建立 Bluetooth SPP 連線\n" +
                "2. 查詢 SPP 協定版本\n" +
                "3. 初始化 V2 Session\n" +
                "4. 發送 Phone Nonce\n" +
                "5. 接收 Watch Nonce 與 HMAC\n" +
                "6. 驗證 HMAC 並衍生金鑰\n" +
                "7. 發送 AES-CCM 加密的 Auth Confirm\n" +
                "8. 等待手錶認證結果\n\n" +
                "認證成功後將啟用 Protobuf 命令診斷。\n" +
                "目前不會上傳任何錶盤檔案。"

        connectionManager.connect(device, authKeyBytes)
        authKeyInput.text.clear()
    }

    override fun onDestroy() {
        connectionManager.close()
        super.onDestroy()
    }
}
