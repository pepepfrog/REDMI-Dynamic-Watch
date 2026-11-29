
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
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
    private lateinit var sppButton: Button

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid =
        UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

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
            androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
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
            text = "目前已確認 SPP 連線成功。\n\n下一步：讀取手錶 SPP 協定版本。"
            textSize = 16f
        }

        refreshButton = Button(this).apply {
            text = "讀取已配對裝置"
            setOnClickListener {
                checkPermissionAndRun {
                    showBondedDevices()
                }
            }
        }

        sppButton = Button(this).apply {
            text = "讀取 SPP 協定版本"
            setOnClickListener {
                checkPermissionAndRun {
                    testProtocolVersion()
                }
            }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(refreshButton)
        root.addView(sppButton)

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
    private fun findWatchDevice() =
        getBluetoothAdapter()?.bondedDevices?.firstOrNull {
            val name = it.name ?: ""
            name.contains("Watch", ignoreCase = true) &&
                (
                    name.contains("Lite", ignoreCase = true) ||
                    name.contains("M2565W1", ignoreCase = true)
                )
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
                it.name ?: "未命名裝置"
            }

        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun testProtocolVersion() {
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
                "找不到已配對的 REDMI Watch 6 Lite。\n請先讀取已配對裝置。"
            return
        }

        refreshButton.isEnabled = false
        sppButton.isEnabled = false

        resultText.text =
            "正在查詢 SPP 協定版本……\n\n" +
            "目標：${device.name}\n" +
            "正在建立連線並傳送版本查詢封包。\n" +
            "不會進行認證或上傳資料。"

        Thread {
            var socket: BluetoothSocket? = null
            val timedOut = AtomicBoolean(false)
            val finished = AtomicBoolean(false)

            try {
                socket = device.createRfcommSocketToServiceRecord(sppUuid)

                val activeSocket = socket

                Thread {
                    try {
                        Thread.sleep(8000)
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

                socket.connect()

                val output = socket.outputStream
                val input = socket.inputStream

                output.write(versionRequest)
                output.flush()

                val buffer = ByteArrayOutputStream()
                val temp = ByteArray(256)

                var result: String? = null

                while (!timedOut.get()) {
                    val count = input.read(temp)

                    if (count < 0) {
                        throw Exception("手錶關閉了連線。")
                    }

                    buffer.write(temp, 0, count)

                    val bytes = buffer.toByteArray()
                    result = parseVersionResponse(bytes)

                    if (result != null) {
                        break
                    }

                    if (bytes.size > 2048) {
                        throw Exception("收到資料過多，無法辨識版本封包。")
                    }
                }

                if (timedOut.get()) {
                    throw Exception("等待手錶回覆逾時（8 秒）。")
                }

                if (result == null) {
                    throw Exception("沒有收到有效的 SPP 版本回覆。")
                }

                finished.set(true)

                runOnUiThread {
                    resultText.text =
                        "收到 SPP 版本回覆！\n\n" +
                        "裝置：${device.name}\n" +
                        "結果：$result\n\n" +
                        "這是協定版本探測結果，尚未完成 Auth Key 驗證。"
                }

            } catch (e: Exception) {
                finished.set(true)

                val message = if (timedOut.get()) {
                    "等待手錶回覆逾時（8 秒）。"
                } else {
                    "${e.javaClass.simpleName}：${e.message ?: "沒有額外資訊"}"
                }

                runOnUiThread {
                    resultText.text =
                        "SPP 協定版本查詢未成功。\n\n" +
                        "裝置：${device.name}\n" +
                        "結果：$message\n\n" +
                        "這不代表手錶不支援 SPP，還需要分析回覆情況。"
                }

            } finally {
                finished.set(true)

                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                runOnUiThread {
                    refreshButton.isEnabled = true
                    sppButton.isEnabled = true
                }
            }
        }.start()
    }

    private fun parseVersionResponse(bytes: ByteArray): String? {
        if (bytes.size < 11) return null

        for (start in 0..bytes.size - 11) {
            if (
                bytes[start] != 0xBA.toByte() ||
                bytes[start + 1] != 0xDC.toByte() ||
                bytes[start + 2] != 0xFE.toByte()
            ) {
                continue
            }

            val rawChannel = bytes[start + 3].toInt() and 0x0F

            val size =
                (bytes[start + 5].toInt() and 0xFF) or
                ((bytes[start + 6].toInt() and 0xFF) shl 8)

            val totalLength = size + 8

            if (totalLength < 11) continue
            if (start + totalLength > bytes.size) continue

            val end = start + totalLength - 1

            if (bytes[end] != 0xEF.toByte()) continue
            if (rawChannel != 0) continue

            val payloadLength = size - 3

            if (payloadLength < 1) continue

            val version =
                bytes[start + 10].toInt() and 0xFF

            return "SPP V$version"
        }

        return null
    }
}
