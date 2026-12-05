
package tw.redmi.dynamicwatch

import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class XiaomiV2Transport internal constructor(
    private val output: OutputStream,
    private val authenticator: XiaomiAuthProtocol,
    initialSequence: Int = 0
) {
    companion object {
        const val PACKET_NACK = 0
        const val PACKET_ACK = 1
        const val PACKET_SESSION = 2
        const val PACKET_DATA = 3

        const val CHANNEL_AUTHENTICATION = 1
        const val CHANNEL_DATA = 2
        const val CHANNEL_ACTIVITY = 5

        const val OPCODE_PLAINTEXT = 1
        const val OPCODE_ENCRYPTED = 2

        private const val HEADER_SIZE = 8
        private const val MAX_PAYLOAD_SIZE = 65535
    }

    data class Packet(
        val type: Int,
        val sequence: Int,
        val payload: ByteArray
    )

    data class DataMessage(
        val sequence: Int,
        val rawChannel: Int,
        val channel: Int,
        val opcode: Int,
        val body: ByteArray,
        val encrypted: Boolean,
        val wireBodySize: Int
    )

    private var nextSequence = initialSequence.also {
        require(it in 0..255)
    }

    private val pendingAcks =
        ConcurrentHashMap<Int, CompletableFuture<Boolean>>()

    /** 已送出、還沒收到 ACK 的 Data 封包序號（依送出順序）。手錶的 ACK 是累積確認。 */
    private val sendOrder = java.util.ArrayDeque<Int>()

    @Synchronized
    fun sendEncryptedCommand(
        channel: Int,
        plaintext: ByteArray
    ): Int {
        validateChannel(channel)

        val encrypted =
            authenticator.encryptV2Message(plaintext)

        return sendTrackedDataPacket(
            channel,
            OPCODE_ENCRYPTED,
            encrypted
        )
    }

    @Synchronized
    fun sendPlaintextCommand(
        channel: Int,
        plaintext: ByteArray
    ): Int {
        validateChannel(channel)

        return sendTrackedDataPacket(
            channel,
            OPCODE_PLAINTEXT,
            plaintext
        )
    }

    /**
     * 等待指定 Data Packet 的 ACK。
     * 必須在 Bluetooth read loop 以外的執行緒呼叫。
     *
     * 回傳 true：收到 ACK。
     * 回傳 false：等待逾時。
     * 收到 NACK：拋出 IOException。
     */
    fun awaitAck(
        sequence: Int,
        timeoutMs: Long = 5000L
    ): Boolean {
        require(sequence in 0..255)
        require(timeoutMs > 0)

        val future = pendingAcks[sequence]
            ?: throw IOException(
                "找不到 Sequence=$sequence 的待確認封包。"
            )

        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)

        } catch (_: TimeoutException) {
            false

        } catch (e: ExecutionException) {
            val cause = e.cause

            throw IOException(
                cause?.message ?: "封包遭到 NACK 或確認失敗。",
                cause ?: e
            )

        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()

            throw IOException(
                "等待 ACK 時執行緒遭到中斷。",
                e
            )

        } catch (e: Exception) {
            throw IOException(
                "等待 ACK 失敗：${e.message}",
                e
            )

        } finally {
            pendingAcks.remove(sequence, future)
        }
    }

    /**
     * 收到 ACK 時完成 Future。
     * 不立即移除，避免 ACK 先於 awaitAck() 抵達時遺失。
     */
    fun onAckReceived(sequence: Int) {
        require(sequence in 0..255)
        // 手錶的 ACK 是累積確認：收到 seq N 代表 N 以前送出的封包都收到了
        // （Mi Fitness 連續送多塊，手錶大約每 6 塊才回一次 ACK）。
        synchronized(sendOrder) {
            if (sendOrder.contains(sequence)) {
                while (true) {
                    val s = sendOrder.pollFirst() ?: break
                    pendingAcks[s]?.complete(true)
                    if (s == sequence) break
                }
                return
            }
        }
        pendingAcks[sequence]?.complete(true)
    }

    /**
     * 收到 NACK 時，讓對應命令立即失敗。
     *
     * 不在這裡自動重傳，因為目前尚未確認手錶的
     * NACK Payload 與重傳規則。
     *
     * 回傳 true 表示找到對應的待確認命令。
     */
    fun onNackReceived(
        sequence: Int,
        payload: ByteArray = byteArrayOf()
    ): Boolean {
        require(sequence in 0..255)

        val future = pendingAcks[sequence]
            ?: return false

        val detail = if (payload.isEmpty()) {
            "沒有額外原因資料"
        } else {
            "Payload=${formatHex(payload)}"
        }

        return future.completeExceptionally(
            IOException(
                "手錶拒絕 Data Packet，" +
                    "Sequence=$sequence，$detail"
            )
        )
    }

    fun failPendingAcks(cause: Throwable? = null) {
        val error = cause
            ?: IOException("V2 傳輸連線已關閉。")

        pendingAcks.values.forEach {
            it.completeExceptionally(error)
        }

        pendingAcks.clear()
        synchronized(sendOrder) { sendOrder.clear() }
    }

    @Synchronized
    fun sendAck(receivedSequence: Int) {
        require(receivedSequence in 0..255)

        writeFrame(
            PACKET_ACK,
            receivedSequence,
            byteArrayOf()
        )
    }

    @Synchronized
    fun sendSessionPacket(
        opcode: Int,
        payload: ByteArray = byteArrayOf()
    ): Int {
        require(opcode in 0..255)

        val sequence = allocateSequence()

        writeFrame(
            PACKET_SESSION,
            sequence,
            byteArrayOf(opcode.toByte()) + payload
        )

        return sequence
    }

    fun decodeFrame(frame: ByteArray): Packet {
        if (frame.size < HEADER_SIZE) {
            throw IOException("V2 封包長度不足。")
        }

        if (
            frame[0] != 0xA5.toByte() ||
            frame[1] != 0xA5.toByte()
        ) {
            throw IOException("V2 封包標頭錯誤。")
        }

        val type = frame[2].toInt() and 0x0F
        val sequence = frame[3].toInt() and 0xFF

        val payloadLength =
            (frame[4].toInt() and 0xFF) or
                ((frame[5].toInt() and 0xFF) shl 8)

        if (frame.size != HEADER_SIZE + payloadLength) {
            throw IOException("V2 封包長度不符。")
        }

        val expectedCrc =
            (frame[6].toInt() and 0xFF) or
                ((frame[7].toInt() and 0xFF) shl 8)

        val payload = frame.copyOfRange(
            HEADER_SIZE,
            frame.size
        )

        if (crc16Arc(payload) != expectedCrc) {
            throw IOException("V2 CRC16 校驗失敗。")
        }

        if (type !in PACKET_NACK..PACKET_DATA) {
            throw IOException("未知 V2 Packet Type：$type。")
        }

        if (type == PACKET_ACK && payload.isNotEmpty()) {
            throw IOException("ACK 封包不應包含 Payload。")
        }

        return Packet(
            type = type,
            sequence = sequence,
            payload = payload
        )
    }

    fun decodeDataMessage(packet: Packet): DataMessage {
        if (packet.type != PACKET_DATA) {
            throw IOException("Packet is not V2 DATA")
        }

        if (packet.payload.size < 2) {
            throw IOException("V2 DATA payload is too short")
        }

        val rawChannel =
            packet.payload[0].toInt() and 0xFF

        val channel = rawChannel and 0x0F

        val opcode =
            packet.payload[1].toInt() and 0xFF

        val encodedBody = packet.payload.copyOfRange(
            2,
            packet.payload.size
        )

        val wireBodySize = encodedBody.size

        return when (opcode) {
            OPCODE_PLAINTEXT -> DataMessage(
                sequence = packet.sequence,
                rawChannel = rawChannel,
                channel = channel,
                opcode = opcode,
                body = encodedBody,
                encrypted = false,
                wireBodySize = wireBodySize
            )

            OPCODE_ENCRYPTED -> DataMessage(
                sequence = packet.sequence,
                rawChannel = rawChannel,
                channel = channel,
                opcode = opcode,
                body = authenticator.decryptV2Message(
                    encodedBody
                ),
                encrypted = true,
                wireBodySize = wireBodySize
            )

            else -> throw IOException(
                "Unsupported V2 DATA opcode: $opcode"
            )
        }
    }

    private fun sendTrackedDataPacket(
        channel: Int,
        opcode: Int,
        body: ByteArray
    ): Int {
        if (body.size + 2 > MAX_PAYLOAD_SIZE) {
            throw IOException(
                "V2 Data Payload 超過長度限制。"
            )
        }

        val sequence = allocateSequence()

        // 序號只有 0..255 會循環；繞回來時舊的紀錄（例如沒人等待的音樂回覆）已經過期，直接取代。
        pendingAcks.remove(sequence)?.complete(false)
        synchronized(sendOrder) { sendOrder.remove(sequence) }

        val future = CompletableFuture<Boolean>()

        pendingAcks[sequence] = future
        synchronized(sendOrder) { sendOrder.addLast(sequence) }

        try {
            writeFrame(
                PACKET_DATA,
                sequence,
                byteArrayOf(
                    channel.toByte(),
                    opcode.toByte()
                ) + body
            )
        } catch (e: Exception) {
            pendingAcks.remove(sequence, future)
            future.completeExceptionally(e)
            throw e
        }

        return sequence
    }

    @Synchronized
    private fun writeFrame(
        type: Int,
        sequence: Int,
        payload: ByteArray
    ) {
        output.write(
            encodeFrame(type, sequence, payload)
        )

        output.flush()
    }

    private fun allocateSequence(): Int {
        val result = nextSequence

        nextSequence = (nextSequence + 1) and 0xFF

        return result
    }

    private fun validateChannel(channel: Int) {
        require(channel in 0..15)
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

    private fun encodeFrame(
        type: Int,
        sequence: Int,
        payload: ByteArray
    ): ByteArray {
        require(type in 0..15)
        require(sequence in 0..255)
        require(payload.size <= MAX_PAYLOAD_SIZE)

        val crc = crc16Arc(payload)
        val frame = ByteArray(HEADER_SIZE + payload.size)

        frame[0] = 0xA5.toByte()
        frame[1] = 0xA5.toByte()
        frame[2] = type.toByte()
        frame[3] = sequence.toByte()

        frame[4] = (payload.size and 0xFF).toByte()
        frame[5] = ((payload.size shr 8) and 0xFF).toByte()

        frame[6] = (crc and 0xFF).toByte()
        frame[7] = ((crc shr 8) and 0xFF).toByte()

        payload.copyInto(frame, HEADER_SIZE)

        return frame
    }

    private fun formatHex(data: ByteArray): String {
        return data.joinToString(" ") {
            (it.toInt() and 0xFF)
                .toString(16)
                .uppercase()
                .padStart(2, '0')
        }
    }
}
