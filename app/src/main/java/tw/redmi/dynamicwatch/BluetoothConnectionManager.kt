
package tw.redmi.dynamicwatch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class BluetoothConnectionManager(
    private val listener: Listener
) {

    interface Listener {
        fun onStatus(message: String)
        fun onConnected(version: Int, response: String)
        fun onDisconnected(message: String)
        fun onError(message: String)
    }

    private val sppUuid = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var manuallyStopped = false

    @Volatile
    private var connecting = false

    private val closed = AtomicBoolean(false)

    private val connectTimeoutMs = 15000L
    private val readTimeoutMs = 10000L
    private val sessionTimeoutMs = 30000L
    private val maxReconnectAttempts = 3

    private val versionRequest = byteArrayOf(
        0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(),
        0x00, 0xC0.toByte(), 0x03, 0x00,
        0x00, 0x00, 0x00, 0xEF.toByte()
    )

    fun connect(device: BluetoothDevice) {
        if (closed.get() || connecting) return

        manuallyStopped = false
        connecting = true

        try {
            executor.execute {
                connectLoop(device)
            }
        } catch (e: RejectedExecutionException) {
            connecting = false
            postError("無法啟動藍牙連線工作：${e.message}")
        }
    }

    fun disconnect() {
        manuallyStopped = true

        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }

        activeSocket = null

        postStatus("正在停止藍牙連線……")
    }

    fun close() {
        closed.set(true)
        manuallyStopped = true

        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }

        activeSocket = null
        executor.shutdownNow()
    }

    private fun connectLoop(device: BluetoothDevice) {
        var attempt = 0

        var finalError = "連線中斷。"

        while (
            !manuallyStopped &&
            !closed.get() &&
            attempt < maxReconnectAttempts
        ) {
            attempt++

            try {
                postStatus(
                    if (attempt == 1) {
                        "正在建立 SPP 連線……"
                    } else {
                        "正在重新連線（$attempt/$maxReconnectAttempts）……"
                    }
                )

                connectAndMaintain(device)

                if (manuallyStopped || closed.get()) {
                    break
                }

                finalError = "藍牙連線已中斷。"

            } catch (e: Exception) {
                finalError =
                    "${e.javaClass.simpleName}：${e.message ?: "未知錯誤"}"
            }

            closeActiveSocket()

            if (manuallyStopped || closed.get()) {
                break
            }

            if (attempt < maxReconnectAttempts) {
                postStatus(
                    "連線中斷，2 秒後重新連線（$attempt/$maxReconnectAttempts）……"
                )

                try {
                    Thread.sleep(2000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        connecting = false

        if (closed.get()) {
            return
        }

        if (manuallyStopped) {
            postDisconnected("已手動中斷藍牙連線。")
        } else {
            postError(
                "連線失敗：$finalError\n\n已停止自動重連。"
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectAndMaintain(device: BluetoothDevice) {
        val socket = device.createRfcommSocketToServiceRecord(sppUuid)

        activeSocket = socket

        try {
            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            connectWithTimeout(socket)

            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            postStatus("SPP 已連線，正在查詢協定版本……")

            val input = socket.inputStream
            val output = socket.outputStream

            output.write(versionRequest)
            output.flush()

            val versionFrame = readV1Frame(input, socket)

            val version = parseVersion(versionFrame)
                ?: throw IOException(
                    "無法解析 SPP 版本回覆：${toHex(versionFrame)}"
                )

            if (version < 2) {
                throw IOException(
                    "手錶回報 SPP V$version，不支援目前的 V2 Session 流程。"
                )
            }

            postStatus(
                "SPP V$version，正在初始化 V2 Session……"
            )

            val sessionRequest = buildSessionStartRequest()

            output.write(sessionRequest)
            output.flush()

            val sessionResult = waitForSessionResponse(
                input,
                output,
                socket
            )

            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            postConnected(
                version,
                toHex(sessionResult)
            )

            postStatus(
                "V2 Session 已收到 Response，維持藍牙連線中。"
            )

            readLoop(
                input,
                output,
                socket
            )

        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }

            if (activeSocket === socket) {
                activeSocket = null
            }
        }
    }

    private fun readLoop(
        input: InputStream,
        output: OutputStream,
        socket: BluetoothSocket
    ) {
        while (!manuallyStopped && !closed.get()) {
            val frame = readV2Frame(
                input,
                socket,
                timeoutMs = 0L
            )

            val type = frame[2].toInt() and 0x0F
            val sequence = frame[3].toInt() and 0xFF
            val payload = frame.copyOfRange(8, frame.size)

            when (type) {
                1 -> {
                    if (payload.isNotEmpty()) {
                        throw IOException(
                            "收到異常 ACK：${toHex(frame)}"
                        )
                    }

                    postStatus(
                        "收到 V2 ACK，連線正常。"
                    )
                }

                2 -> {
                    val opcode = payload.firstOrNull()
                        ?.toInt()
                        ?.and(0xFF) ?: -1

                    when (opcode) {
                        3 -> {
                            throw IOException(
                                "手錶要求停止 Session。"
                            )
                        }

                        4 -> {
                            postStatus(
                                "收到 Session Stop Response。"
                            )
                        }

                        else -> {
                            postStatus(
                                "收到 Session 封包，Opcode=$opcode。"
                            )
                        }
                    }
                }

                3 -> {
                    val ack = encodeV2Frame(
                        packetType = 1,
                        sequence = sequence,
                        payload = byteArrayOf()
                    )

                    output.write(ack)
                    output.flush()

                    postStatus(
                        "收到 Data 封包，已回覆 ACK（序號 $sequence）。"
                    )
                }

                else -> {
                    throw IOException(
                        "未知 V2 Packet Type：$type，${toHex(frame)}"
                    )
                }
            }
        }
    }

    private fun waitForSessionResponse(
        input: InputStream,
        output: OutputStream,
        socket: BluetoothSocket
    ): ByteArray {

        val deadline =
            System.currentTimeMillis() + sessionTimeoutMs

        while (
            System.currentTimeMillis() < deadline &&
            !manuallyStopped &&
            !closed.get()
        ) {

            val frame = readV2Frame(
                input,
                socket,
                readTimeoutMs
            )

            val type = frame[2].toInt() and 0x0F
            val sequence = frame[3].toInt() and 0xFF
            val payload = frame.copyOfRange(8, frame.size)

            when (type) {

                1 -> {
                    if (payload.isNotEmpty()) {
                        throw IOException(
                            "ACK Payload 異常：${toHex(frame)}"
                        )
                    }
                }

                2 -> {
                    val opcode = payload.firstOrNull()
                        ?.toInt()
                        ?.and(0xFF) ?: -1

                    when (opcode) {

                        2 -> {
                            if (!validateSessionResponse(payload)) {
                                throw IOException(
                                    "Session Response TLV 格式錯誤：${toHex(frame)}"
                                )
                            }

                            return frame
                        }

                        1 -> {
                            throw IOException(
                                "收到 Session Start Request，而不是 Response。"
                            )
                        }

                        3, 4 -> {
                            throw IOException(
                                "收到非預期的 Session Stop 封包。"
                            )
                        }

                        else -> {
                            throw IOException(
                                "未知 Session Opcode：$opcode"
                            )
                        }
                    }
                }

                3 -> {
                    val ack = encodeV2Frame(
                        packetType = 1,
                        sequence = sequence,
                        payload = byteArrayOf()
                    )

                    output.write(ack)
                    output.flush()
                }

                else -> {
                    throw IOException(
                        "未知 V2 Packet Type：$type"
                    )
                }
            }
        }

        throw SocketTimeoutException(
            "等待 Session Response 超過 30 秒。"
        )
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

    private fun validateSessionResponse(
        payload: ByteArray
    ): Boolean {

        if (payload.isEmpty()) return false

        if ((payload[0].toInt() and 0xFF) != 2) {
            return false
        }

        var offset = 1

        while (offset < payload.size) {

            if (payload.size - offset < 3) {
                return false
            }

            offset++

            val length =
                (payload[offset].toInt() and 0xFF) or
                ((payload[offset + 1].toInt() and 0xFF) shl 8)

            offset += 2

            if (length > payload.size - offset) {
                return false
            }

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

        handler.postDelayed(
            timeoutTask,
            connectTimeoutMs
        )

        try {
            socket.connect()

            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "SPP 連線逾時。"
                )
            }

        } catch (e: IOException) {

            if (timedOut.get()) {
                throw SocketTimeoutException(
                    "SPP 連線超過 15 秒。"
                )
            }

            throw e

        } finally {
            handler.removeCallbacks(timeoutTask)
        }
    }

    private fun readExactly(
        input: InputStream,
        count: Int,
        socket: BluetoothSocket,
        timeoutMs: Long
    ): ByteArray {

        if (count < 0 || count > 4096) {
            throw IOException(
                "資料長度不合理：$count"
            )
        }

        if (count == 0) return byteArrayOf()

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

        if (timeoutMs > 0) {
            handler.postDelayed(
                timeoutTask,
                timeoutMs
            )
        }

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
                            "讀取手錶資料超過 ${timeoutMs / 1000} 秒。"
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
                throw SocketTimeoutException(
                    "讀取資料逾時。"
                )
            }

        } finally {

            if (timeoutMs > 0) {
                handler.removeCallbacks(timeoutTask)
            }
        }

        return result
    }

    private fun readV1Frame(
        input: InputStream,
        socket: BluetoothSocket
    ): ByteArray {

        val header = readExactly(
            input,
            7,
            socket,
            readTimeoutMs
        )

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
            throw IOException(
                "V1 封包長度異常：$payloadSize"
            )
        }

        val remaining = readExactly(
            input,
            8 + payloadSize - header.size,
            socket,
            readTimeoutMs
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

        if (frame.last() != 0xEF.toByte()) {
            return null
        }

        if ((frame[3].toInt() and 0xFF) != 0) {
            return null
        }

        val flags = frame[4].toInt() and 0xFF

        val payloadSize =
            (frame[5].toInt() and 0xFF) or
            ((frame[6].toInt() and 0xFF) shl 8)

        if (payloadSize < 4) return null

        if (frame.size != 8 + payloadSize) {
            return null
        }

        val opcode = frame[7].toInt() and 0xFF

        if (opcode != 1) return null

        if ((flags and 0x40) != 0) {
            return null
        }

        return frame[10].toInt() and 0xFF
    }

    private fun readV2Frame(
        input: InputStream,
        socket: BluetoothSocket,
        timeoutMs: Long
    ): ByteArray {

        val header = readExactly(
            input,
            8,
            socket,
            timeoutMs
        )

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
            socket,
            timeoutMs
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

        if (frame.size != 8 + payloadSize) {
            return false
        }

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

    private fun closeActiveSocket() {

        try {
            activeSocket?.close()
        } catch (_: Exception) {
        }

        activeSocket = null
    }

    private fun postStatus(message: String) {
        handler.post {
            if (!closed.get()) {
                listener.onStatus(message)
            }
        }
    }

    private fun postConnected(
        version: Int,
        response: String
    ) {
        handler.post {
            if (!closed.get()) {
                listener.onConnected(
                    version,
                    response
                )
            }
        }
    }

    private fun postDisconnected(message: String) {
        handler.post {
            if (!closed.get()) {
                listener.onDisconnected(message)
            }
        }
    }

    private fun postError(message: String) {
        handler.post {
            if (!closed.get()) {
                listener.onError(message)
            }
        }
    }

    private fun toHex(bytes: ByteArray): String {

        if (bytes.isEmpty()) {
            return "(沒有資料)"
        }

        return bytes.joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }
}
