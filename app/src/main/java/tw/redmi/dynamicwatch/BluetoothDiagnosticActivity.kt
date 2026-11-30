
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var testButton: Button
    private lateinit var deviceButton: Button

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    private val connectTimeoutMs = 15000L
    private val readTimeoutMs = 10000L
    private val sessionTimeoutMs = 30000L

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
                        "藍牙類型：${it.type}"
                }
            }
        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }

    private fun buildSessionStartRequest(): ByteArray {
        val payload = byteArrayOf(
            0x01,

            // Version 1.0.0
            0x01, 0x03, 0x00,
            0x01, 0x00, 0x00,

            // Maximum packet size: 64512
            0x02, 0x02, 0x00,
            0x00, 0xFC.toByte(),

            // Transmission window: 32
            0x03, 0x02, 0x00,
            0x20, 0x00,

            // Send timeout: 10000ms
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
        frame[2] = (packetType and 0x0F).toByte()
        frame[3] = sequence.toByte()

        frame[4] = (payload.size and 0xFF).toByte()
        frame[5] = ((payload.size shr 8) and 0xFF).toByte()

        frame[6] = (crc and 0xFF).toByte()
        frame[7] = ((crc shr 8) and 0xFF).toByte()

        payload.copyInto(frame, 8)

        return frame
    }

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
            "SPP V2 初始化進行中……\n\n" +
            "裝置：${device.name}\n" +
            "1. 建立 SPP 連線\n" +
            "2. 查詢 SPP 版本\n" +
            "3. 發送 Session Start\n" +
            "4. 接收 V2 封包\n" +
            "5. 處理 ACK / Data / Session Response\n\n" +
            "等待 Session 最長 30 秒。"

        Thread {
            var socket: BluetoothSocket? = null

            try {
                val active =
                    device.createRfcommSocketToServiceRecord(sppUuid)

                socket = active
                activeSocket = active

                connectWithTimeout(active)

                val input = active.inputStream
                val output = active.outputStream

                output.write(versionRequest)
                output.flush()

                val versionFrame = readV1Frame(input, active)

                val version = parseVersion(versionFrame)
                    ?: throw IOException(
                        "無法解析 SPP 版本回覆：${toHex(versionFrame)}"
                    )

                if (version < 2) {
                    throw IOException(
                        "手錶回報 SPP V$version，無法使用 V2 Session。"
                    )
                }

                val sessionRequest = buildSessionStartRequest()

                output.write(sessionRequest)
                output.flush()

                val sessionResult = waitForSessionResponse(
                    input,
                    output,
                    active
                )

                val result =
                    "SPP V2 初始化處理完成\n\n" +
                    "裝置：${device.name}\n" +
                    "SPP 版本：V$version\n\n" +
                    "Session Start Request：\n" +
                    "${toHex(sessionRequest)}\n\n" +
                    "收到 ACK：${sessionResult.ackCount} 個\n" +
                    "收到 Data：${sessionResult.dataCount} 個\n" +
                    "已回覆 Data ACK：${sessionResult.dataAckCount} 個\n\n" +
                    "Session Response：\n" +
                    "${toHex(sessionResult.responseFrame)}\n\n" +
                    "Response 序號：${sessionResult.responseSequence}\n" +
                    "Response TLV：格式通過\n\n" +
                    "結果：Session Response 已確認\n\n" +
                    "尚未執行身分認證或錶盤上傳。"

                runOnUiThread {
                    resultText.text = result
                }

            } catch (e: Exception) {
                val result =
                    "SPP V2 初始化失敗\n\n" +
                    "裝置：${device.name}\n" +
                    "錯誤類型：${e.javaClass.simpleName}\n" +
                    "錯誤內容：${e.message ?: "沒有額外資訊"}\n\n" +
                    "尚未執行身分認證或錶盤上傳。"

                runOnUiThread {
                    resultText.text = result
                }

            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                if (activeSocket === socket) {
                    activeSocket = null
                }

                runOnUiThread {
                    deviceButton.isEnabled = true
                    testButton.isEnabled = true
                }
            }
        }.start()
    }

    private data class SessionResult(
        val responseFrame: ByteArray,
        val responseSequence: Int,
        val ackCount: Int,
        val dataCount: Int,
        val dataAckCount: Int
    )

    private fun waitForSessionResponse(
        input: InputStream,
        output: OutputStream,
        socket: BluetoothSocket
    ): SessionResult {
        val deadline =
            System.currentTimeMillis() + sessionTimeoutMs

        var ackCount = 0
        var dataCount = 0
        var dataAckCount = 0

        while (System.currentTimeMillis() < deadline) {
            val frame = readV2Frame(input, socket)

            val packetType = frame[2].toInt() and 0x0F
            val sequence = frame[3].toInt() and 0xFF
            val payload = frame.copyOfRange(8, frame.size)

            when (packetType) {
                1 -> {
                    if (payload.isNotEmpty()) {
                        throw IOException(
                            "ACK 封包 Payload 異常：${toHex(frame)}"
                        )
                    }
                    ackCount++
                }

                2 -> {
                    val opcode = payload.firstOrNull()
                        ?.toInt()
                        ?.and(0xFF) ?: -1

                    when (opcode) {
                        2 -> {
                            if (!validateSessionResponse(payload)) {
                                throw IOException(
                                    "Session Response TLV 結構異常：${toHex(frame)}"
                                )
                            }

                            return SessionResult(
                                responseFrame = frame,
                                responseSequence = sequence,
                                ackCount = ackCount,
                                dataCount = dataCount,
                                dataAckCount = dataAckCount
                            )
                        }

                        1 -> throw IOException(
                            "收到 Session Start Request，而不是 Response。"
                        )

                        3, 4 -> throw IOException(
                            "收到非預期的 Session Stop 封包。"
                        )

                        else -> throw IOException(
                            "未知 Session Opcode：$opcode"
                        )
                    }
                }

                3 -> {
                    dataCount++

                    val ack = encodeV2Frame(
                        packetType = 1,
                        sequence = sequence,
                        payload = byteArrayOf()
                    )

                    output.write(ack)
                    output.flush()

                    dataAckCount++
                }

                else -> throw IOException(
                    "未知 V2 Packet Type：$packetType，${toHex(frame)}"
                )
            }
        }

        throw SocketTimeoutException(
            "等待 Session Response 超過 30 秒。" +
                " ACK=$ackCount，Data=$dataCount"
        )
    }

    private fun validateSessionResponse(payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        if ((payload[0].toInt() and 0xFF) != 2) return false

        var offset = 1

        while (offset < payload.size) {
            if (payload.size - offset < 3) return false

            offset++

            val length =
                (payload[offset].toInt() and 0xFF) or
                ((payload[offset + 1].toInt() and 0xFF) shl 8)

            offset += 2

            if (length > payload.size - offset) return false

            offset += length
        }

        return true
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

        mainHandler.postDelayed(timeoutTask, connectTimeoutMs)

        try {
            socket.connect()

            if (timedOut.get()) {
                throw SocketTimeoutException("SPP 連線逾時。")
            }
        } catch (e: IOException) {
            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "SPP 連線超過 15 秒。"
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
            throw IOException("資料長度不合理：$count")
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

        mainHandler.postDelayed(timeoutTask, readTimeoutMs)

        try {
            while (offset < count) {
                val read = try {
                    input.read(result, offset, count - offset)
                } catch (e: IOException) {
                    if (timedOut.get()) {
                        throw SocketTimeoutException(
                            "讀取手錶資料超過 10 秒。"
                        )
                    }
                    throw e
                }

                if (read < 0) {
                    throw IOException(
                        "手錶提前關閉連線：$offset/$count bytes"
                    )
                }

                offset += read
            }

            if (timedOut.get()) {
                throw SocketTimeoutException("讀取資料逾時。")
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
            throw IOException(
                "V1 封包開頭錯誤：${toHex(header)}"
            )
        }

        val payloadSize =
            (header[5].toInt() and 0xFF) or
            ((header[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 3 || payloadSize > 4096) {
            throw IOException("V1 封包長度異常：$payloadSize")
        }

        val remaining = readExactly(
            input,
            8 + payloadSize - header.size,
            socket
        )

        val frame = header + remaining

        if (frame.last() != 0xEF.toByte()) {
            throw IOException(
                "V1 封包結尾錯誤：${toHex(frame)}"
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

        if ((flags and 0x40) != 0) return null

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
            throw IOException(
                "V2 封包開頭錯誤：${toHex(header)}"
            )
        }

        val payloadSize =
            (header[4].toInt() and 0xFF) or
            ((header[5].toInt() and 0xFF) shl 8)

        if (payloadSize > 4096) {
            throw IOException(
                "V2 封包長度異常：$payloadSize"
            )
        }

        val payload = readExactly(
            input,
            payloadSize,
            socket
        )

        val frame = header + payload

        if (!validateV2Frame(frame)) {
            throw IOException(
                "V2 CRC 驗證失敗：${toHex(frame)}"
            )
        }

        return frame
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

        val payload = frame.copyOfRange(8, frame.size)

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

    override fun onDestroy() {
        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }

        activeSocket = null
        super.onDestroy()
    }
}
