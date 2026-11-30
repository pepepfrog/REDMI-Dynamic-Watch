
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var testButton: Button
    private lateinit var deviceButton: Button

    private val mainHandler = Handler(Looper.getMainLooper())

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    private val connectTimeoutMs = 15000L
    private val readTimeoutMs = 10000L

    private val versionRequest = byteArrayOf(
        0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(),
        0x00, 0xC0.toByte(), 0x03, 0x00,
        0x00, 0x00, 0x00, 0xEF.toByte()
    )

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                pendingAction?.invoke()
            } else {
                resultText.text = "未授予藍牙權限。"
            }
            pendingAction = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val title = TextView(this).apply {
            text = "REDMI Watch SPP 診斷"
            textSize = 22f
        }

        resultText = TextView(this).apply {
            text = "請選擇測試項目。"
            textSize = 15f
            setPadding(0, 20, 0, 20)
        }

        deviceButton = Button(this).apply {
            text = "讀取已配對裝置"
            setOnClickListener {
                checkPermissionAndRun {
                    showBondedDevices()
                }
            }
        }

        testButton = Button(this).apply {
            text = "測試 SPP V2 初始化"
            setOnClickListener {
                checkPermissionAndRun {
                    runV2SessionTest()
                }
            }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(deviceButton)
        root.addView(testButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun checkPermissionAndRun(action: () -> Unit) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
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
        (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter

    @SuppressLint("MissingPermission")
    private fun findWatchDevice(): BluetoothDevice? {
        return getBluetoothAdapter()?.bondedDevices?.firstOrNull {
            val name = it.name ?: ""
            name.contains("6 Lite", true) ||
                name.contains("M2565W1", true)
        }
    }

    @SuppressLint("MissingPermission")
    private fun deviceTypeName(device: BluetoothDevice): String {
        return when (device.type) {
            BluetoothDevice.DEVICE_TYPE_CLASSIC -> "Classic"
            BluetoothDevice.DEVICE_TYPE_LE -> "BLE"
            BluetoothDevice.DEVICE_TYPE_DUAL -> "Dual Mode"
            else -> "Unknown"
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
                        "藍牙類型：${deviceTypeName(it)}"
                }
            }
        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }

    private fun buildSessionStartRequest(): ByteArray {

        // Xiaomi SPP V2 Session Config
        // Opcode 1 = Start Session Request

        val payload = byteArrayOf(
            0x01,

            // Version: 1.0.0
            0x01, 0x03, 0x00,
            0x01, 0x00, 0x00,

            // Maximum packet size: 64512
            0x02, 0x02, 0x00,
            0x00, 0xFC.toByte(),

            // Transmission window: 32
            0x03, 0x02, 0x00,
            0x20, 0x00,

            // Send timeout: 10000 ms
            0x04, 0x02, 0x00,
            0x10, 0x27
        )

        return encodeV2Frame(
            packetType = 2,
            sequence = 0,
            payload = payload
        )
    }

    private fun encodeV2Frame(
        packetType: Int,
        sequence: Int,
        payload: ByteArray
    ): ByteArray {

        val crc = crc16Arc(payload)

        val frame = ByteArray(8 + payload.size)

        frame[0] = 0xA5.toByte()
        frame[1] = 0xA5.toByte()
        frame[2] = packetType.toByte()
        frame[3] = sequence.toByte()

        frame[4] = (payload.size and 0xFF).toByte()
        frame[5] = ((payload.size shr 8) and 0xFF).toByte()

        frame[6] = (crc and 0xFF).toByte()
        frame[7] = ((crc shr 8) and 0xFF).toByte()

        payload.copyInto(frame, 8)

        return frame
    }

    @SuppressLint("MissingPermission")
    private fun runV2SessionTest() {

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
            resultText.text = "找不到已配對的 REDMI Watch 6 Lite。"
            return
        }

        deviceButton.isEnabled = false
        testButton.isEnabled = false

        resultText.text =
            "SPP V2 初始化測試進行中……\n\n" +
            "裝置：${device.name}\n\n" +
            "步驟 1：連接 SPP\n" +
            "步驟 2：查詢 SPP 版本\n" +
            "步驟 3：送出 V2 Session Start\n" +
            "步驟 4：等待 Session Response\n\n" +
            "連線與讀取均設有逾時保護。"

        Thread {
            var socket: BluetoothSocket? = null

            try {
                val activeSocket =
                    device.createRfcommSocketToServiceRecord(sppUuid)

                socket = activeSocket

                connectWithTimeout(activeSocket)

                val input = activeSocket.inputStream
                val output = activeSocket.outputStream

                output.write(versionRequest)
                output.flush()

                val versionFrame = readV1Frame(
                    input,
                    activeSocket
                )

                val version = parseVersion(versionFrame)
                    ?: throw IllegalStateException(
                        "無法解析 SPP 版本回覆：${toHex(versionFrame)}"
                    )

                if (version < 2) {
                    throw IllegalStateException(
                        "手錶回報 SPP V$version，並非預期的 V2 封包模式。"
                    )
                }

                val sessionRequest = buildSessionStartRequest()

                output.write(sessionRequest)
                output.flush()

                val sessionFrame = readV2Frame(
                    input,
                    activeSocket
                )

                val frameValid = validateV2Frame(sessionFrame)

                val packetType =
                    sessionFrame[2].toInt() and 0x0F

                val sequence =
                    sessionFrame[3].toInt() and 0xFF

                val payload = sessionFrame.copyOfRange(
                    8,
                    sessionFrame.size
                )

                val opcode = payload.firstOrNull()
                    ?.toInt()
                    ?.and(0xFF) ?: -1

                val sessionStatus = when {
                    !frameValid ->
                        "CRC 或封包格式驗證失敗"

                    packetType == 2 && opcode == 2 ->
                        "成功收到 Session Start Response"

                    packetType == 2 && opcode == 1 ->
                        "收到 Session Start Request"

                    packetType == 1 ->
                        "收到 ACK 封包，尚未確認 Session"

                    packetType == 3 ->
                        "收到 Data 封包，尚未確認 Session"

                    else ->
                        "收到其他 V2 封包"
                }

                val result =
                    "SPP V2 初始化測試完成\n\n" +
                    "裝置：${device.name}\n" +
                    "SPP 版本：V$version\n\n" +
                    "V1 版本回覆：\n" +
                    "${toHex(versionFrame)}\n\n" +
                    "V2 Session Start Request：\n" +
                    "${toHex(sessionRequest)}\n\n" +
                    "V2 回覆結果：$sessionStatus\n" +
                    "CRC 驗證：${if (frameValid) "通過" else "失敗"}\n" +
                    "封包類型：$packetType\n" +
                    "序號：$sequence\n" +
                    "Payload Opcode：$opcode\n\n" +
                    "V2 原始回覆：\n${toHex(sessionFrame)}\n\n" +
                    "目前尚未執行認證或桌布上傳。"

                runOnUiThread {
                    resultText.text = result
                }

            } catch (e: Exception) {

                val result =
                    "SPP V2 初始化測試失敗\n\n" +
                    "裝置：${device.name}\n" +
                    "錯誤類型：${e.javaClass.simpleName}\n" +
                    "錯誤內容：${e.message ?: "沒有額外資訊"}\n\n" +
                    "目前尚未執行認證或桌布上傳。"

                runOnUiThread {
                    resultText.text = result
                }

            } finally {

                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                runOnUiThread {
                    deviceButton.isEnabled = true
                    testButton.isEnabled = true
                }
            }
        }.start()
    }

    @SuppressLint("MissingPermission")
    private fun connectWithTimeout(socket: BluetoothSocket) {

        val timedOut = AtomicBoolean(false)

        val timeoutTask = Runnable {
            timedOut.set(true)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }

        mainHandler.postDelayed(
            timeoutTask,
            connectTimeoutMs
        )

        try {
            socket.connect()

            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "SPP 連線超過 ${connectTimeoutMs / 1000} 秒。"
                )
            }

        } catch (e: IOException) {
            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "SPP 連線逾時，已自動關閉連線。"
                )
            }
            throw e

        } finally {
            mainHandler.removeCallbacks(timeoutTask)
        }
    }

    private fun readExactly(
        input: InputStream,
        count: Int,
        socket: BluetoothSocket
    ): ByteArray {

        if (count < 0 || count > 4096) {
            throw IllegalArgumentException(
                "要求讀取的資料長度不合理：$count"
            )
        }

        val result = ByteArray(count)
        var offset = 0

        val timedOut = AtomicBoolean(false)

        val timeoutTask = Runnable {
            timedOut.set(true)
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }

        mainHandler.postDelayed(
            timeoutTask,
            readTimeoutMs
        )

        try {
            while (offset < count) {

                val read = try {
                    input.read(
                        result,
                        offset,
                        count - offset
                    )
                } catch (e: IOException) {
                    if (timedOut.get()) {
                        throw SocketTimeoutException(
                            "讀取手錶資料超過 ${readTimeoutMs / 1000} 秒。"
                        )
                    }
                    throw e
                }

                if (read < 0) {
                    if (timedOut.get()) {
                        throw SocketTimeoutException(
                            "等待手錶回覆逾時。"
                        )
                    }

                    throw IOException(
                        "手錶提前關閉連線，資料只收到 $offset/$count bytes。"
                    )
                }

                offset += read
            }

            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "讀取手錶資料逾時。"
                )
            }

        } finally {
            mainHandler.removeCallbacks(timeoutTask)
        }

        return result
    }

    private fun readV1Frame(
        input: InputStream,
        socket: BluetoothSocket
    ): ByteArray {

        val header = readExactly(input, 7, socket)

        if (
            header[0] != 0xBA.toByte() ||
            header[1] != 0xDC.toByte() ||
            header[2] != 0xFE.toByte()
        ) {
            throw IllegalStateException(
                "V1 封包開頭不正確：${toHex(header)}"
            )
        }

        val payloadSize =
            (header[5].toInt() and 0xFF) or
            ((header[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 3 || payloadSize > 4096) {
            throw IllegalStateException(
                "V1 封包長度異常：$payloadSize"
            )
        }

        val totalSize = 8 + payloadSize

        val remaining = readExactly(
            input,
            totalSize - header.size,
            socket
        )

        val frame = header + remaining

        if (frame.last() != 0xEF.toByte()) {
            throw IllegalStateException(
                "V1 封包結尾不正確：${toHex(frame)}"
            )
        }

        return frame
    }

    private fun parseVersion(frame: ByteArray): Int? {

        if (frame.size < 11) return null
        if (frame.last() != 0xEF.toByte()) return null

        if ((frame[3].toInt() and 0xFF) != 0) return null

        val flags = frame[4].toInt() and 0xFF
        val payloadSize =
            (frame[5].toInt() and 0xFF) or
            ((frame[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 4) return null
        if (frame.size != 8 + payloadSize) return null

        val opcode = frame[7].toInt() and 0xFF
        if (opcode != 1) return null

        val needsResponse = (flags and 0x40) != 0
        if (needsResponse) return null

        return frame[10].toInt() and 0xFF
    }

    private fun readV2Frame(
        input: InputStream,
        socket: BluetoothSocket
    ): ByteArray {

        val header = readExactly(input, 8, socket)

        if (
            header[0] != 0xA5.toByte() ||
            header[1] != 0xA5.toByte()
        ) {
            throw IllegalStateException(
                "V2 封包開頭不正確：${toHex(header)}"
            )
        }

        val payloadSize =
            (header[4].toInt() and 0xFF) or
            ((header[5].toInt() and 0xFF) shl 8)

        if (payloadSize > 4096) {
            throw IllegalStateException(
                "V2 封包長度異常：$payloadSize"
            )
        }

        val payload = readExactly(
            input,
            payloadSize,
            socket
        )

        return header + payload
    }

    private fun validateV2Frame(frame: ByteArray): Boolean {

        if (frame.size < 8) return false

        if (
            frame[0] != 0xA5.toByte() ||
            frame[1] != 0xA5.toByte()
        ) {
            return false
        }

        val payloadSize =
            (frame[4].toInt() and 0xFF) or
            ((frame[5].toInt() and 0xFF) shl 8)

        if (frame.size != 8 + payloadSize) return false

        val givenCrc =
            (frame[6].toInt() and 0xFF) or
            ((frame[7].toInt() and 0xFF) shl 8)

        val payload = frame.copyOfRange(
            8,
            frame.size
        )

        return crc16Arc(payload) == givenCrc
    }

    private fun crc16Arc(data: ByteArray): Int {

        var crc = 0

        for (byte in data) {

            crc = crc xor (byte.toInt() and 0xFF)

            repeat(8) {
                crc = if ((crc and 1) != 0) {
                    (crc ushr 1) xor 0xA001
                } else {
                    crc ushr 1
                }
            }
        }

        return crc and 0xFFFF
    }

    private fun toHex(bytes: ByteArray): String {

        if (bytes.isEmpty()) return "(沒有資料)"

        return bytes.joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }
}
