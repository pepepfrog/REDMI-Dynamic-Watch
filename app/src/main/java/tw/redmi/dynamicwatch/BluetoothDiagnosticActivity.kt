
package tw.redmi.dynamicwatch

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

class BluetoothDiagnosticActivity : ComponentActivity() {

    private lateinit var resultText: TextView

    private lateinit var connectButton: Button
    private lateinit var disconnectButton: Button
    private lateinit var deviceButton: Button

    private lateinit var connectionManager: BluetoothConnectionManager

    private var pendingAction: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->

            if (granted) {
                pendingAction?.invoke()
            } else {
                resultText.text =
                    "未授予藍牙權限，無法操作手錶。"
            }

            pendingAction = null
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        connectionManager = BluetoothConnectionManager(
            object : BluetoothConnectionManager.Listener {

                override fun onStatus(message: String) {

                    if (isFinishing || isDestroyed) {
                        return
                    }

                    resultText.text =
                        "連線狀態：$message\n\n" +
                        resultText.text
                }

                override fun onConnected(
                    version: Int,
                    response: String
                ) {

                    if (isFinishing || isDestroyed) {
                        return
                    }

                    resultText.text =
                        "SPP V2 Session 初始化完成\n\n" +
                        "協定版本：V$version\n\n" +
                        "Session Response：\n$response\n\n" +
                        "目前狀態：保持連線中\n\n" +
                        "尚未執行身分認證或錶盤上傳。"

                    connectButton.isEnabled = false
                    disconnectButton.isEnabled = true

                    deviceButton.isEnabled = false
                }

                override fun onDisconnected(message: String) {

                    if (isFinishing || isDestroyed) {
                        return
                    }

                    resultText.text =
                        "連線已結束\n\n$message"

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false

                    deviceButton.isEnabled = true
                }

                override fun onError(message: String) {

                    if (isFinishing || isDestroyed) {
                        return
                    }

                    resultText.text =
                        "藍牙錯誤\n\n$message"

                    connectButton.isEnabled = true
                    disconnectButton.isEnabled = false

                    deviceButton.isEnabled = true
                }
            }
        )

        buildInterface()
    }

    private fun buildInterface() {

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
        }

        val title = TextView(this).apply {
            text = "REDMI Watch 藍牙連線管理"
            textSize = 22f
        }

        resultText = TextView(this).apply {
            text =
                "等待操作。\n\n目標裝置：REDMI Watch 6 Lite"

            textSize = 15f

            setPadding(
                0,
                24,
                0,
                24
            )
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
            text = "連線並初始化 V2 Session"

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

        root.addView(title)
        root.addView(resultText)
        root.addView(deviceButton)
        root.addView(connectButton)
        root.addView(disconnectButton)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun checkPermissionAndRun(
        action: () -> Unit
    ) {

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

                name.contains(
                    "6 Lite",
                    true
                ) ||
                name.contains(
                    "M2565W1",
                    true
                ) ||
                name.contains(
                    "REDMI Watch 6 Lite",
                    true
                )
            }
    }

    @SuppressLint("MissingPermission")
    private fun showBondedDevices() {

        try {

            val adapter = getBluetoothAdapter()

            if (adapter == null || !adapter.isEnabled) {
                resultText.text =
                    "請先開啟手機藍牙。"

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

            resultText.text =
                "讀取裝置失敗：${e.message}"
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToWatch() {

        val adapter = try {

            getBluetoothAdapter()

        } catch (e: Exception) {

            resultText.text =
                "取得藍牙介面失敗：${e.message}"

            return
        }

        if (adapter == null || !adapter.isEnabled) {

            resultText.text =
                "請先開啟手機藍牙。"

            return
        }

        val device = try {

            findWatchDevice()

        } catch (e: Exception) {

            resultText.text =
                "讀取手錶資料失敗：${e.message}"

            return
        }

        if (device == null) {

            resultText.text =
                "找不到已配對的 REDMI Watch 6 Lite。\n\n" +
                "請確認手錶已透過 Mi Fitness 配對。"

            return
        }

        connectButton.isEnabled = false
        disconnectButton.isEnabled = true
        deviceButton.isEnabled = false

        resultText.text =
            "準備連線……\n\n" +
            "裝置：${device.name}\n" +
            "型號：M2565W1\n\n" +
            "將執行：\n" +
            "1. 建立 Bluetooth SPP 連線\n" +
            "2. 查詢協定版本\n" +
            "3. 發送 V2 Session Start\n" +
            "4. 接收 Session Response\n" +
            "5. 維持連線及監聽封包\n" +
            "6. 斷線時最多自動重連 3 次"

        connectionManager.connect(device)
    }

    override fun onDestroy() {
        connectionManager.close()
        super.onDestroy()
    }
}
