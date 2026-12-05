
package tw.redmi.dynamicwatch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.Locale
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

        fun onDataMessage(message: XiaomiV2Transport.DataMessage) {
            // Optional callback. Existing listeners may leave this empty.
        }
    }

    private val sppUuid = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeSocket: BluetoothSocket? = null

    @Volatile
    private var activeTransport: XiaomiV2Transport? = null

    @Volatile
    private var manuallyStopped = false

    @Volatile
    private var connecting = false

    private val closed = AtomicBoolean(false)

    private val connectTimeoutMs = 15000L
    private val readTimeoutMs = 10000L
    private val sessionTimeoutMs = 30000L
    private val authTimeoutMs = 15000L
    private val maxReconnectAttempts = 3
    private val MAX_RESYNC_BYTES = 8192

    private val versionRequest = byteArrayOf(
        0xBA.toByte(), 0xDC.toByte(), 0xFE.toByte(),
        0x00, 0xC0.toByte(), 0x03, 0x00,
        0x00, 0x00, 0x00, 0xEF.toByte()
    )

    fun connect(
        device: BluetoothDevice,
        authKey: ByteArray
    ) {
        if (closed.get() || connecting) {
            authKey.fill(0)
            return
        }

        val keyCopy = authKey.copyOf()
        authKey.fill(0)

        manuallyStopped = false
        connecting = true

        try {
            executor.execute {
                connectLoop(device, keyCopy)
            }
        } catch (e: RejectedExecutionException) {
            connecting = false
            keyCopy.fill(0)
            postError("無法啟動藍牙連線工作：${e.message}")
        }
    }

    /**
     * Sends an authenticated and encrypted V2 command.
     * The command must already be encoded as a Xiaomi Protobuf command.
     */
    /** 上傳大檔時設成 true，避免每個封包都寫一行診斷紀錄。 */
    @Volatile
    var quietPackets = false

    fun sendEncryptedCommand(channel: Int, command: ByteArray): Int {
        val transport = activeTransport
            ?: throw IOException("尚未建立已認證的 V2 傳輸連線。")

        val sequence = transport.sendEncryptedCommand(
            channel,
            command.copyOf()
        )

        postStatus("已送出加密命令，Sequence=$sequence。")
        return sequence
    }

    /**
     * Sends a plaintext V2 command on a protocol-defined plaintext channel.
     */
    fun sendPlaintextCommand(channel: Int, command: ByteArray): Int {
        val transport = activeTransport
            ?: throw IOException("尚未建立已認證的 V2 傳輸連線。")

        val sequence = transport.sendPlaintextCommand(
            channel,
            command.copyOf()
        )

        if (!quietPackets) postStatus("已送出明文命令，Sequence=$sequence。")
        return sequence
    }

    /**
     * Waits for the ACK of a previously sent command.
     *
     * Must be called from a worker thread, not the Android main thread
     * and not from the Bluetooth read loop.
     */
    fun awaitCommandAck(
        sequence: Int,
        timeoutMs: Long = 5000L
    ): Boolean {
        val transport = activeTransport
            ?: throw IOException("目前沒有可用的 V2 傳輸連線。")

        return transport.awaitAck(sequence, timeoutMs)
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
        activeTransport?.failPendingAcks()
        activeTransport = null
        executor.shutdownNow()
    }

    private fun connectLoop(
        device: BluetoothDevice,
        authKey: ByteArray
    ) {
        var attempt = 0
        var finalError = "連線中斷。"
        var authRejected = false

        try {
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

                    connectAndMaintain(device, authKey)

                    if (manuallyStopped || closed.get()) {
                        break
                    }

                    finalError = "藍牙連線已中斷。"
                } catch (e: XiaomiAuthenticationException) {
                    finalError = e.message ?: "身分認證遭拒。"
                    authRejected = true
                    break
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
                        "連線中斷（$finalError），2 秒後重新連線（$attempt/$maxReconnectAttempts）……"
                    )

                    try {
                        Thread.sleep(2000)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        } finally {
            connecting = false
            authKey.fill(0)
        }

        if (closed.get()) {
            return
        }

        if (manuallyStopped) {
            postDisconnected("已手動中斷藍牙連線。")
        } else if (authRejected) {
            postError(
                "身份認證失敗：$finalError\n\n" +
                    "已停止重試，請確認 Auth Key 及手錶相容性。"
            )
        } else {
            postError(
                "連線失敗：$finalError\n\n" +
                    "已停止自動重連。\n\n" +
                    "提示：手錶同時只接受一個 App 的 SPP 連線。" +
                    "若 Mi Fitness 正在連線，請先到系統設定把 Mi Fitness 強制停止，再重新連線。"
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectAndMaintain(
        device: BluetoothDevice,
        authKey: ByteArray
    ) {
        val socket = createConnectedSocket(device)
        activeSocket = socket

        val authenticator = XiaomiAuthProtocol(
            authKey = authKey,
            phoneName = Build.MODEL,
            apiLevel = Build.VERSION.SDK_INT,
            language = Locale.getDefault().language
        )

        var transport: XiaomiV2Transport? = null

        try {
            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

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

            postStatus("SPP V$version，正在初始化 V2 Session……")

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

            postStatus("V2 Session 已建立，準備開始身分認證……")

            val phoneNonce = authenticator.createPhoneNonce()
            val phoneNonceCommand =
                authenticator.buildPhoneNonceCommand(phoneNonce)

            sendV2AuthCommand(
                output,
                sequence = 0,
                command = phoneNonceCommand
            )

            postStatus("已發送 Phone Nonce，等待手錶回覆……")

            val watchNonceResponse = waitForAuthReply(
                input,
                output,
                socket,
                authenticator,
                expectedStep = 26
            )

            postStatus("已收到 Watch Nonce，正在驗證 HMAC……")

            val authConfirmCommand =
                authenticator.buildAuthConfirmation(
                    phoneNonce,
                    watchNonceResponse
                )

            sendV2AuthCommand(
                output,
                sequence = 1,
                command = authConfirmCommand
            )

            postStatus(
                "HMAC 驗證通過，已發送 Auth Confirm，等待手錶確認……"
            )

            val authResult = waitForAuthReply(
                input,
                output,
                socket,
                authenticator,
                expectedStep = 27
            )

            if (!authenticator.isAuthSuccessReply(authResult)) {
                throw XiaomiAuthenticationException(
                    "手錶沒有確認身分認證。"
                )
            }

            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            // Authentication already used outgoing Data sequence 0 and 1.
            // Continue with sequence 2 after authentication.
            transport = XiaomiV2Transport(
                output = output,
                authenticator = authenticator,
                initialSequence = 2
            )

            activeTransport = transport

            postConnected(version, toHex(sessionResult))

            postStatus(
                "V2 Session 與身分認證完成，已啟用加密資料傳輸層。"
            )

            readLoop(input, socket, transport)
        } finally {
            transport?.failPendingAcks()
            activeTransport = null
            authenticator.clear()

            try {
                socket.close()
            } catch (_: Exception) {
            }

            if (activeSocket === socket) {
                activeSocket = null
            }
        }
    }

    private fun sendV2AuthCommand(
        output: OutputStream,
        sequence: Int,
        command: ByteArray
    ) {
        // Authentication channel = 1, plaintext opcode = 1.
        val payload = byteArrayOf(0x01, 0x01) + command

        val frame = encodeV2Frame(
            packetType = 3,
            sequence = sequence,
            payload = payload
        )

        output.write(frame)
        output.flush()
    }

    private fun waitForAuthReply(
        input: InputStream,
        output: OutputStream,
        socket: BluetoothSocket,
        authenticator: XiaomiAuthProtocol,
        expectedStep: Int
    ): ByteArray {
        val deadline = System.currentTimeMillis() + authTimeoutMs

        while (
            System.currentTimeMillis() < deadline &&
            !manuallyStopped &&
            !closed.get()
        ) {
            val remaining =
                (deadline - System.currentTimeMillis()).coerceAtLeast(1L)

            val frame = readV2Frame(
                input,
                socket,
                timeoutMs = remaining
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
                }

                2 -> {
                    val opcode = payload.firstOrNull()
                        ?.toInt()
                        ?.and(0xFF) ?: -1

                    if (opcode == 3) {
                        throw IOException("手錶要求停止 V2 Session。")
                    }
                }

                3 -> {
                    if (payload.size < 2) {
                        throw IOException("認證 Data 封包長度不足。")
                    }

                    // Acknowledge every received V2 Data packet.
                    output.write(
                        encodeV2Frame(
                            packetType = 1,
                            sequence = sequence,
                            payload = byteArrayOf()
                        )
                    )
                    output.flush()

                    val rawChannel = payload[0].toInt() and 0x0F
                    val opcode = payload[1].toInt() and 0xFF

                    if (rawChannel != 1) {
                        continue
                    }

                    val body = payload.copyOfRange(2, payload.size)

                    val command = when (opcode) {
                        1 -> body
                        2 -> authenticator.decryptV2Message(body)
                        else -> {
                            throw IOException(
                                "未知 V2 Data Opcode：$opcode"
                            )
                        }
                    }

                    if (
                        expectedStep == 26 &&
                        authenticator.isWatchNonceReply(command)
                    ) {
                        return command
                    }

                    if (
                        expectedStep == 27 &&
                        authenticator.isAuthSuccessReply(command)
                    ) {
                        return command
                    }

                    if (authenticator.isAuthFailureReply(command)) {
                        throw XiaomiAuthenticationException(
                            "手錶回報身份認證失敗。"
                        )
                    }
                }

                else -> {
                    throw IOException("未知 V2 Packet Type：$type")
                }
            }
        }

        throw SocketTimeoutException(
            if (expectedStep == 26) {
                "等待 Watch Nonce 超過 15 秒。"
            } else {
                "等待 Auth Result 超過 15 秒。"
            }
        )
    }

    private fun readLoop(
        input: InputStream,
        socket: BluetoothSocket,
        transport: XiaomiV2Transport
    ) {
        while (!manuallyStopped && !closed.get()) {
            val rawFrame = try {
                readV2Frame(
                    input,
                    socket,
                    timeoutMs = 0L
                )
            } catch (e: CorruptFrameException) {
                // 壞封包不中斷連線，略過後繼續讀取並重新對齊。
                postStatus("略過異常封包：${e.message}")
                continue
            }

            try {
                handleLoopFrame(rawFrame, transport)
            } catch (e: SessionStoppedException) {
                throw e
            } catch (e: Exception) {
                if (!socket.isConnected) throw e
                postStatus(
                    "封包處理失敗，已略過並維持連線：" +
                        "${e.message ?: e.javaClass.simpleName}"
                )
            }
        }
    }

    private fun handleLoopFrame(
        rawFrame: ByteArray,
        transport: XiaomiV2Transport
    ) {
        run {
            val packet = transport.decodeFrame(rawFrame)

            when (packet.type) {
                XiaomiV2Transport.PACKET_NACK -> {
                    val matched = transport.onNackReceived(
                        packet.sequence,
                        packet.payload
                    )

                    postStatus(
                        if (matched) {
                            "收到 V2 NACK，Sequence=${packet.sequence}。" +
                                "已標記對應命令失敗，等待診斷。"
                        } else {
                            "收到未匹配的 V2 NACK，" +
                                "Sequence=${packet.sequence}，" +
                                "Payload=${packet.payload.size} Bytes。"
                        }
                    )
                }

                XiaomiV2Transport.PACKET_ACK -> {
                    if (packet.payload.isNotEmpty()) {
                        postStatus(
                            "收到帶 Payload 的 ACK，仍視為確認：${toHex(rawFrame)}"
                        )
                    }

                    transport.onAckReceived(packet.sequence)

                    if (!quietPackets) postStatus(
                        "收到 V2 ACK，Sequence=${packet.sequence}。"
                    )
                }

                XiaomiV2Transport.PACKET_SESSION -> {
                    val opcode = packet.payload.firstOrNull()
                        ?.toInt()
                        ?.and(0xFF) ?: -1

                    when (opcode) {
                        3 -> throw SessionStoppedException("手錶要求停止 Session。")
                        4 -> postStatus("收到 Session Stop Response。")
                        else -> postStatus(
                            "收到 Session 封包，Opcode=$opcode。"
                        )
                    }
                }

                XiaomiV2Transport.PACKET_DATA -> {
                    // ACK every received Data packet before processing its body.
                    transport.sendAck(packet.sequence)

                    val message = transport.decodeDataMessage(packet)

                    postStatus(
                        "收到 V2 Data：Seq=${message.sequence}，" +
                            "RawChannel=0x${message.rawChannel.toString(16).uppercase(Locale.ROOT)}，" +
                            "Channel=${message.channel}，" +
                            "Opcode=${message.opcode}，" +
                            "Encrypted=${message.encrypted}，" +
                            "WireBytes=${message.wireBodySize}，" +
                            "DecodedBytes=${message.body.size}。"
                    )

                    postDataMessage(message)
                }

                else -> {
                    postStatus(
                        "略過未知 V2 Packet Type：${packet.type}，${toHex(rawFrame)}"
                    )
                }
            }
        }
    }

    private fun postDataMessage(
        message: XiaomiV2Transport.DataMessage
    ) {
        handler.post {
            if (!closed.get()) {
                listener.onDataMessage(message)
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
            val remaining =
                (deadline - System.currentTimeMillis()).coerceAtLeast(1L)

            val frame = readV2Frame(
                input,
                socket,
                timeoutMs = remaining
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
                    output.write(
                        encodeV2Frame(
                            packetType = 1,
                            sequence = sequence,
                            payload = byteArrayOf()
                        )
                    )
                    output.flush()
                }

                else -> {
                    throw IOException("未知 V2 Packet Type：$type")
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

            0x01, 0x03, 0x00,
            0x01, 0x00, 0x00,

            0x02, 0x02, 0x00,
            0x00, 0xFC.toByte(),

            0x03, 0x02, 0x00,
            0x20, 0x00,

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

    private fun validateSessionResponse(payload: ByteArray): Boolean {
        if (payload.isEmpty()) return false
        if ((payload[0].toInt() and 0xFF) != 2) return false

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
    private fun createConnectedSocket(
        device: BluetoothDevice
    ): BluetoothSocket {
        try {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter?.isDiscovering == true) {
                adapter.cancelDiscovery()
                postStatus("已停止藍牙搜尋，準備建立 SPP 連線。")
            }
        } catch (e: Exception) {
            postStatus(
                "停止藍牙搜尋失敗：${e.message ?: e.javaClass.simpleName}"
            )
        }

        var secureError: Exception? = null
        var candidate: BluetoothSocket? = null

        try {
            postStatus("正在嘗試安全 SPP 連線……")
            candidate =
                device.createRfcommSocketToServiceRecord(sppUuid)
            activeSocket = candidate
            connectWithTimeout(candidate)
            postStatus("安全 SPP 連線成功。")
            return candidate
        } catch (e: Exception) {
            secureError = e
            try {
                candidate?.close()
            } catch (_: Exception) {
            }
            activeSocket = null

            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            postStatus(
                "安全 SPP 失敗，改試不安全 SPP："
                    + (e.message ?: e.javaClass.simpleName)
            )
        }

        candidate = null

        try {
            if (manuallyStopped || closed.get()) {
                throw IOException("連線已取消。")
            }

            candidate =
                device.createInsecureRfcommSocketToServiceRecord(sppUuid)
            activeSocket = candidate
            connectWithTimeout(candidate)
            postStatus("不安全 SPP 備援連線成功。")
            return candidate
        } catch (e: Exception) {
            try {
                candidate?.close()
            } catch (_: Exception) {
            }
            activeSocket = null

            throw IOException(
                "安全與不安全 SPP 均失敗。"
                    + "安全連線：${secureError?.message}；"
                    + "備援連線：${e.message}",
                e
            )
        }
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

        handler.postDelayed(timeoutTask, connectTimeoutMs)

        try {
            socket.connect()

            if (timedOut.get()) {
                throw SocketTimeoutException("SPP 連線逾時。")
            }
        } catch (e: IOException) {
            if (timedOut.get()) {
                throw SocketTimeoutException("SPP 連線超過 15 秒。")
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
            throw IOException("資料長度不合理：$count")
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
            handler.postDelayed(timeoutTask, timeoutMs)
        }

        try {
            while (offset < count) {
                val read = try {
                    input.read(result, offset, count - offset)
                } catch (e: IOException) {
                    if (timedOut.get()) {
                        throw SocketTimeoutException("讀取手錶資料逾時。")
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
            throw IOException("V1 封包開頭錯誤：${toHex(header)}")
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
            socket,
            readTimeoutMs
        )

        val frame = header + remaining

        if (frame.last() != 0xEF.toByte()) {
            throw IOException("V1 封包結尾錯誤：${toHex(frame)}")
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
        socket: BluetoothSocket,
        timeoutMs: Long
    ): ByteArray {
        var header = readExactly(
            input,
            8,
            socket,
            timeoutMs
        )

        if (
            header[0] != 0xA5.toByte() ||
            header[1] != 0xA5.toByte()
        ) {
            if (timeoutMs > 0L) {
                throw IOException("V2 封包開頭錯誤：${toHex(header)}")
            }
            header = resyncV2Header(input, socket, header)
        }

        val payloadSize =
            (header[4].toInt() and 0xFF) or
                ((header[5].toInt() and 0xFF) shl 8)

        if (payloadSize > 4096) {
            if (timeoutMs == 0L) {
                throw CorruptFrameException("V2 封包長度異常：$payloadSize")
            }
            throw IOException("V2 封包長度異常：$payloadSize")
        }

        val payload = readExactly(
            input,
            payloadSize,
            socket,
            timeoutMs
        )

        val frame = header + payload

        if (!validateV2Frame(frame)) {
            if (timeoutMs == 0L) {
                throw CorruptFrameException("V2 CRC 驗證失敗")
            }
            throw IOException("V2 CRC 驗證失敗：${toHex(frame)}")
        }

        return frame
    }

    /**
     * 資料流錯位時，一次往後移 1 byte，直到找到 A5 A5 封包開頭。
     */
    private fun resyncV2Header(
        input: InputStream,
        socket: BluetoothSocket,
        misaligned: ByteArray
    ): ByteArray {
        var window = misaligned
        var skipped = 0

        while (
            window[0] != 0xA5.toByte() ||
            window[1] != 0xA5.toByte()
        ) {
            if (skipped >= MAX_RESYNC_BYTES) {
                throw IOException(
                    "資料流錯位，略過 $skipped bytes 仍找不到 V2 封包開頭。"
                )
            }
            window = window.copyOfRange(1, window.size) +
                readExactly(input, 1, socket, 0L)
            skipped++
        }

        postStatus("資料流錯位，已略過 $skipped bytes 重新對齊。")
        return window
    }

    private class CorruptFrameException(message: String) : IOException(message)

    private class SessionStoppedException(message: String) : IOException(message)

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
                listener.onConnected(version, response)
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
        if (bytes.isEmpty()) return "(沒有資料)"

        return bytes.joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }
}

         
