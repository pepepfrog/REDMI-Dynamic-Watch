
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
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var refreshButton: Button
    private lateinit var idleButton: Button
    private lateinit var probeButton: Button

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid =
        UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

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

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) {
                pendingAction?.invoke()
            } else {
                resultText.text = "未授予藍牙權限，無法執行測試。"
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
            text = "藍牙診斷"
            textSize = 22f
        }

        resultText = TextView(this).apply {
            text = "請選擇測試項目。"
            textSize = 15f
            setPadding(0, 20, 0, 20)
        }

        refreshButton = Button(this).apply {
            text = "讀取已配對裝置"
            setOnClickListener {
                checkPermissionAndRun {
                    showBondedDevices()
                }
            }
        }

        idleButton = Button(this).apply {
            text = "測試 SPP 閒置連線"
            setOnClickListener {
                checkPermissionAndRun {
                    runSocketTest(sendProbe = false)
                }
            }
        }

        probeButton = Button(this).apply {
            text = "送出版本封包並收集回覆"
            setOnClickListener {
                checkPermissionAndRun {
                    runSocketTest(sendProbe = true)
                }
            }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(refreshButton)
        root.addView(idleButton)
        root.addView(probeButton)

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

            name.contains("6 Lite", ignoreCase = true) ||
            name.contains("M2565W1", ignoreCase = true)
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

            if (adapter == null) {
                resultText.text = "此手機沒有藍牙介面。"
                return
            }

            if (!adapter.isEnabled) {
                resultText.text = "請先開啟手機藍牙。"
                return
            }

            val devices = adapter.bondedDevices.sortedBy {
                it.name ?: ""
            }

            if (devices.isEmpty()) {
                resultText.text = "目前沒有已配對裝置。"
                return
            }

            resultText.text = devices.joinToString("\n\n") {
                "名稱：${it.name ?: "未命名"}\n" +
                "藍牙類型：${deviceTypeName(it)}"
            }

        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun runSocketTest(sendProbe: Boolean) {

        val adapter = try {
            getBluetoothAdapter()
        } catch (e: Exception) {
            resultText.text = "取得藍牙介面失敗：${e.message}"
            return
        }

        if (adapter == null || !adapter.isEnabled) {
            resultText.text = "請先確認手機藍牙已開啟。"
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
                "找不到已配對的 REDMI Watch 6 Lite。\n" +
                "請先確認裝置已配對。"
            return
        }

        refreshButton.isEnabled = false
        idleButton.isEnabled = false
        probeButton.isEnabled = false

        val testName = if (sendProbe) {
            "SPP 版本封包測試"
        } else {
            "SPP 閒置連線測試"
        }

        resultText.text =
            "$testName 進行中……\n\n" +
            "裝置：${device.name}\n" +
            "藍牙類型：${deviceTypeName(device)}\n" +
            if (sendProbe) {
                "即將送出 Xiaomi SPP V1 版本查詢封包。"
            } else {
                "不傳送任何資料，只觀察連線是否自行中斷。"
            }

        Thread {
            var socket: BluetoothSocket? = null

            try {
                val activeSocket =
                    device.createRfcommSocketToServiceRecord(sppUuid)

                socket = activeSocket

                activeSocket.connect()

                var sent = false

                if (sendProbe) {
                    Thread.sleep(300)

                    activeSocket.outputStream.write(versionRequest)
                    activeSocket.outputStream.flush()

                    sent = true
                }

                val received = ByteArrayOutputStream()
                val finished = AtomicBoolean(false)
                val timedOut = AtomicBoolean(false)

                val timeoutMs = if (sendProbe) 6000L else 3000L

                Thread {
                    try {
                        Thread.sleep(timeoutMs)

                        if (!finished.get()) {
                            timedOut.set(true)

                            try {
                                activeSocket.close()
                            } catch (_: Exception) {
                            }
                        }
                    } catch (_: InterruptedException) {
                    }
                }.apply {
                    isDaemon = true
                    start()
                }

                var remoteClosed = false
                var readError: String? = null

                try {
                    val input = activeSocket.inputStream
                    val temp = ByteArray(256)

                    while (true) {
                        val count = input.read(temp)

                        if (count < 0) {
                            remoteClosed = true
                            break
                        }

                        received.write(temp, 0, count)

                        if (received.size() >= 4096) {
                            break
                        }
                    }

                } catch (e: Exception) {
                    if (!timedOut.get()) {
                        readError =
                            "${e.javaClass.simpleName}: ${e.message}"
                    }
                }

                finished.set(true)

                val rawBytes = received.toByteArray()
                val rawHex = toHex(rawBytes)

                val parsedVersion = parseVersionResponse(rawBytes)

                val outcome = when {
                    parsedVersion != null ->
                        "成功解析版本回覆：SPP V$parsedVersion"

                    remoteClosed ->
                        "收到 EOF：手錶端關閉了連線。"

                    timedOut.get() ->
                        "觀察時間結束：由 APK 主動關閉連線。"

                    readError != null ->
                        "讀取錯誤：$readError"

                    else ->
                        "測試結束，但沒有辨識到版本回覆。"
                }

                val sendStatus = when {
                    sendProbe && sent -> "已送出版本查詢封包"
                    sendProbe -> "版本查詢封包未確認送出"
                    else -> "沒有送出任何封包"
                }

                val result =
                    "$testName 完成\n\n" +
                    "裝置：${device.name}\n" +
                    "藍牙類型：${deviceTypeName(device)}\n" +
                    "$sendStatus\n\n" +
                    "結果：$outcome\n\n" +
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
