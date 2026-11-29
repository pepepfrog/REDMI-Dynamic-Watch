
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
import java.util.UUID

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView
    private lateinit var refreshButton: Button
    private lateinit var testButton: Button

    private var pendingAction: (() -> Unit)? = null

    private val sppUuid: UUID =
        UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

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
            text = "已配對裝置讀取與 SPP 連線測試\n\n此測試不會傳送錶盤或修改配對。"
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

        testButton = Button(this).apply {
            text = "測試 SPP 直接連線"
            setOnClickListener {
                checkPermissionAndRun {
                    testSppConnection()
                }
            }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(refreshButton)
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
    private fun showBondedDevices() {
        try {
            val adapter = getBluetoothAdapter()

            if (adapter == null) {
                resultText.text = "此手機沒有藍牙介面。"
                return
            }

            if (!adapter.isEnabled) {
                resultText.text = "請先開啟手機藍牙，再重新讀取。"
                return
            }

            val devices = adapter.bondedDevices.sortedBy {
                it.name ?: ""
            }

            if (devices.isEmpty()) {
                resultText.text = "目前沒有已配對裝置。"
                return
            }

            resultText.text = devices.joinToString("\n\n") { device ->
                val name = device.name ?: "未命名裝置"
                val address = device.address
                val maskedAddress =
                    if (address.length >= 2) {
                        "MAC 尾碼：${address.takeLast(2)}"
                    } else {
                        "MAC 已隱藏"
                    }

                "$name\n$maskedAddress"
            }

        } catch (e: SecurityException) {
            resultText.text = "讀取失敗：缺少藍牙權限。"
        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun testSppConnection() {
        val adapter = try {
            getBluetoothAdapter()
        } catch (e: Exception) {
            resultText.text = "取得藍牙介面失敗：${e.message}"
            return
        }

        if (adapter == null) {
            resultText.text = "此手機沒有藍牙介面。"
            return
        }

        if (!adapter.isEnabled) {
            resultText.text = "請先開啟手機藍牙。"
            return
        }

        val device = try {
            adapter.bondedDevices.firstOrNull {
                val name = it.name ?: ""
                name.contains("Watch", ignoreCase = true) &&
                    (
                        name.contains("Lite", ignoreCase = true) ||
                        name.contains("M2565W1", ignoreCase = true)
                    )
            }
        } catch (e: Exception) {
            resultText.text = "讀取手錶資料失敗：${e.message}"
            return
        }

        if (device == null) {
            resultText.text =
                "找不到已配對的 REDMI Watch 6 Lite。\n請先重新讀取已配對裝置。"
            return
        }

        refreshButton.isEnabled = false
        testButton.isEnabled = false

        resultText.text =
            "正在測試 SPP 連線……\n\n" +
            "目標裝置：${device.name}\n" +
            "目前只建立連線，不會傳送資料。"

        Thread {
            var socket: BluetoothSocket? = null

            try {
                socket = device.createRfcommSocketToServiceRecord(sppUuid)

                socket.connect()

                runOnUiThread {
                    resultText.text =
                        "SPP 連線成功！\n\n" +
                        "裝置：${device.name}\n" +
                        "結果：Bluetooth Classic RFCOMM 已成功建立連線。\n\n" +
                        "注意：這只證明通訊通道可建立，尚未驗證手錶通訊協定或錶盤上傳。"
                }

            } catch (e: Exception) {
                runOnUiThread {
                    resultText.text =
                        "SPP 連線失敗。\n\n" +
                        "裝置：${device.name}\n" +
                        "錯誤類型：${e.javaClass.simpleName}\n" +
                        "錯誤訊息：${e.message ?: "沒有額外資訊"}\n\n" +
                        "目前尚不能判定手錶不支援 SPP，可能需要進一步檢查。"
                }

            } finally {
                try {
                    socket?.close()
                } catch (_: Exception) {
                }

                runOnUiThread {
                    refreshButton.isEnabled = true
                    testButton.isEnabled = true
                }
            }
        }.start()
    }
}
