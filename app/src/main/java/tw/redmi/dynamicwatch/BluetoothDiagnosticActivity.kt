
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.io.InputStream
import java.util.UUID

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var testButton: Button
    private lateinit var deviceButton: Button

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    // Xiaomi SPP V1 Version READ request
    private val versionRequest = byteArrayOf(
        0xBA.toByte(),
        0xDC.toByte(),
        0xFE.toByte(),
        0x00,
        0xC0.toByte(),
        0x03,
        0x00,
        0x00,
        0x00,
        0x00,
        0xEF.toByte()
    )

    // Xiaomi SPP V2 Session Start Request
    private val sessionStartRequest = byteArrayOf(
        0xA5.toByte(), 0xA5.toByte(),
        0x02, 0x00,
        0x16, 0x00,
        0x1D, 0x4D,
        0x01,
        0x01, 0x03, 0x00, 0x01, 0x00, 0x00,
        0x02, 0x02, 0x00, 0x00, 0xFC.toByte(),
        0x03, 0x02, 0x00, 0x20, 0x00,
        0x04, 0x02, 0x00, 0x10, 0x27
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
            "裝置：${device.name}\n" +
            "藍牙類型：${deviceTypeName(device)}\n\n" +
            "步驟 1：連接 SPP\n" +
            "步驟 2：查詢 SPP 版本\n" +
            "步驟 3：送出 V2 Session Start\n" +
            "步驟 4：等待 Session Config 回覆"

        Thread {
            var socket: BluetoothSocket? = null

            try {
                val activeSocket =
                    device.createRfcommSocketToServiceRecord(sppUuid)

                socket = activeSocket
                activeSocket.connect()
                activeSocket.soTimeout = 10000

                val input = activeSocket.inputStream
                val output = activeSocket.outputStream

                // Step 1: Version request
                output.write(versionRequest)
                output.flush()

                val versionFrame = readV1Frame(input)
                val version = parseVersion(versionFrame)

                if (version == null) {
                    throw IllegalStateException(
                        "無法解析 SPP 版本回覆：${toHex(versionFrame)}"
                    )
                }

                if (version < 2) {
                    throw IllegalStateException(
                        "手錶回報 SPP V$version，並非預期的 V2 封包模式。"
                    )
                }

                // Step 2: V2 Session Start
                output.write(sessionStartRequest)
                output.flush()

                // Step 3: Receive V2 response
                val sessionFrame = readV2Frame(input)

                val frameValid = validateV2Frame(sessionFrame)
                val packetType = sessionFrame[2].toInt() and 0x0F
                val sequence = sessionFrame[3].toInt() and 0xFF
                val payloadLength =
                    (sessionFrame[4].toInt() and 0xFF) or
                    ((sessionFrame[5].toInt() and 0xFF) shl 8)

                val payload = sessionFrame.copyOfRange(
                    8,
                    8 + payloadLength
                )

                val opcode = if (payload.isNotEmpty()) {
                    payload[0].toInt() and 0xFF
                } else {
                    -1
                }

                val sessionStatus = when {
                    !frameValid ->
                        "V2 回覆 CRC 或封包格式驗證失敗"

                    packetType == 2 && opcode == 2 ->
                        "收到 Session Start Response"

                    packetType == 2 && opcode == 1 ->
                        "收到 Session Start Request"

                    packetType == 1 ->
                        "收到 ACK 封包"

                    packetType == 3 ->
                        "收到 Data 封包"

                    else ->
                        "收到其他 V2 封包"
                }

                val result =
                    "SPP V2 初始化測試完成\n\n" +
                    "裝置：${device.name}\n" +
                    "SPP 版本：V$version\n\n" +
                    "V1 版本回覆：\n${toHex(versionFrame)}\n\n" +
                    "V2 Session Start：\n" +
                    "${toHex(sessionStartRequest)}\n\n" +
                    "V2 回覆結果：$sessionStatus\n" +
                    "CRC 驗證：${if (frameValid) "通過" else "失敗"}\n" +
                    "封包類型：$packetType\n" +
                    "序號：$sequence\n" +
                    "Payload Opcode：$opcode\n\n" +
                    "V2 原始回覆：\n${toHex(sessionFrame)}"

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

    private fun readExactly(
        input: InputStream,
        count: Int
    ): ByteArray {
        val result = ByteArray(count)
        var offset = 0

        while (offset < count) {
            val read = input.read(
                result,
                offset,
                count - offset
            )

            if (read < 0) {
                throw IllegalStateException(
                    "手錶提前關閉連線，資料只收到 $offset/$count bytes。"
                )
            }

            offset += read
        }

        return result
    }

    private fun readV1Frame(input: InputStream): ByteArray {
        val header = readExactly(input, 7)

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

        val totalSize = 8 + payloadSize

        if (totalSize < 11 || totalSize > 4096) {
            throw IllegalStateException(
                "V1 封包長度異常：$totalSize"
            )
        }

        val remaining = readExactly(
            input,
            totalSize - header.size
        )

        return header + remaining
    }

    private fun parseVersion(frame: ByteArray): Int? {
        if (frame.size < 11) return null
        if (frame.last() != 0xEF.toByte()) return null
        if ((frame[3].toInt() and 0xFF) != 0) return null

        val payloadSize =
            (frame[5].toInt() and 0xFF) or
            ((frame[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 4) return null

        return frame[10].toInt() and 0xFF
    }

    private fun readV2Frame(input: InputStream): ByteArray {
        val header = readExactly(input, 8)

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

        if (payloadSize > 60000) {
            throw IllegalStateException(
                "V2 封包長度異常：$payloadSize"
            )
        }

        return header + readExactly(input, payloadSize)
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
}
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

    private fun readExactly(
        input: InputStream,
        count: Int
    ): ByteArray {
        val result = ByteArray(count)
        var offset = 0

        while (offset < count) {
            val read = input.read(
                result,
                offset,
                count - offset
            )

            if (read < 0) {
                throw IllegalStateException(
                    "手錶提前關閉連線，資料只收到 $offset/$count bytes。"
                )
            }

            offset += read
        }

        return result
    }

    private fun readV1Frame(input: InputStream): ByteArray {
        val header = readExactly(input, 7)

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

        val totalSize = 8 + payloadSize

        if (totalSize < 11 || totalSize > 4096) {
            throw IllegalStateException(
                "V1 封包長度異常：$totalSize"
            )
        }

        val remaining = readExactly(
            input,
            totalSize - header.size
        )

        return header + remaining
    }

    private fun parseVersion(frame: ByteArray): Int? {
        if (frame.size < 11) return null
        if (frame.last() != 0xEF.toByte()) return null
        if ((frame[3].toInt() and 0xFF) != 0) return null

        val payloadSize =
            (frame[5].toInt() and 0xFF) or
            ((frame[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 4) return null

        return frame[10].toInt() and 0xFF
    }

    private fun readV2Frame(input: InputStream): ByteArray {
        val header = readExactly(input, 8)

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

        if (payloadSize > 60000) {
            throw IllegalStateException(
                "V2 封包長度異常：$payloadSize"
            )
        }

        return header + readExactly(input, payloadSize)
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
}\n\n" +
                    "收到資料長度：${rawBytes.size} bytes\n" +
                    "原始回覆：\n" +
                    if (rawHex.isEmpty()) {
                        "沒有收到任何資料"
                    } else {
                        rawHex
                    }

                runOnUiThread {
                    resultText.text = result
                }

            } catch (e: Exception) {

                val message =
                    "${e.javaClass.simpleName}: " +
                    (e.message ?: "沒有額外資訊")

                runOnUiThread {
                    resultText.text =
                        "$testName 失敗\n\n" +
                        "裝置：${device.name}\n" +
                        "藍牙類型：${deviceTypeName(device)}\n" +
                        "錯誤：$message"
                }

            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                runOnUiThread {
                    refreshButton.isEnabled = true
                    idleButton.isEnabled = true
                    probeButton.isEnabled = true
                }
            }

        }.start()
    }

    private fun toHex(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""

        return bytes.joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }

    private fun parseVersionResponse(bytes: ByteArray): Int? {
        if (bytes.size < 11) return null

        for (start in 0..bytes.size - 11) {

            if (
                bytes[start] != 0xBA.toByte() ||
                bytes[start + 1] != 0xDC.toByte() ||
                bytes[start + 2] != 0xFE.toByte()
            ) {
                continue
            }

            val channel = bytes[start + 3].toInt() and 0xFF

            val size =
                (bytes[start + 5].toInt() and 0xFF) or
                ((bytes[start + 6].toInt() and 0xFF) shl 8)

            if (size < 3) continue

            val totalLength = size + 8

            if (start + totalLength > bytes.size) continue

            val end = start + totalLength - 1

            if (bytes[end] != 0xEF.toByte()) continue
            if (channel != 0) continue

            val payloadLength = size - 3

            if (payloadLength < 1) continue

            return bytes[start + 10].toInt() and 0xFF
        }

        return null
    }
}
