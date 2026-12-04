
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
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
                }

                override fun onDisconnected(message: String) {
                    if (isFinishing || isDestroyed) return

                    appendDiagnostic("連線已結束\n$message")

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false
                    deviceButton.isEnabled = true
                    watchfaceListButton.isEnabled = false
                }

                override fun onError(message: String) {
                    if (isFinishing || isDestroyed) return

                    appendDiagnostic("藍牙錯誤\n$message")

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false
                    deviceButton.isEnabled = true
                    watchfaceListButton.isEnabled = false
                }

                override fun onDataMessage(
                    message: XiaomiV2Transport.DataMessage
                ) {
                    if (isFinishing || isDestroyed) return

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

        root.addView(title)
        root.addView(resultText)
        root.addView(authLabel)
        root.addView(authKeyInput)
        root.addView(authNote)
        root.addView(deviceButton)
        root.addView(connectButton)
        root.addView(watchfaceListButton)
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
