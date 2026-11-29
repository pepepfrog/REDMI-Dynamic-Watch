
package tw.redmi.dynamicwatch

import android.Manifest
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

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                showBondedDevices()
            } else {
                resultText.text = "未授予藍牙權限，無法讀取已配對裝置。"
            }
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
            text = "此階段只讀取已配對裝置，不會連線或修改配對。"
            textSize = 16f
        }

        val refresh = Button(this).apply {
            text = "讀取已配對裝置"
            setOnClickListener {
                checkPermissionAndRead()
            }
        }

        root.addView(title)
        root.addView(resultText)
        root.addView(refresh)

        setContentView(
            ScrollView(this).apply {
                addView(root)
            }
        )
    }

    private fun checkPermissionAndRead() {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
            != PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            showBondedDevices()
        }
    }

    @Suppress("MissingPermission")
    private fun showBondedDevices() {
        try {
            val manager =
                getSystemService(BLUETOOTH_SERVICE) as BluetoothManager

            val adapter = manager.adapter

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
                    if (address.length >= 2) "MAC 尾碼：${address.takeLast(2)}"
                    else "MAC 已隱藏"

                "$name\n$maskedAddress"
            }

        } catch (e: SecurityException) {
            resultText.text = "讀取失敗：缺少藍牙權限。"
        } catch (e: Exception) {
            resultText.text = "讀取失敗：${e.message}"
        }
    }
}
