
package tw.redmi.dynamicwatch

import java.io.IOException
import java.io.OutputStream

/**
 * Xiaomi SPP V2 資料傳輸層。
 *
 * 負責：
 * 1. V2 封包編碼
 * 2. V2 封包格式與 CRC16 校驗
 * 3. Data Packet ACK
 * 4. 明文與 AES-CTR 加密資料通道
 *
 * 不負責：
 * 1. BluetoothSocket 連線管理
 * 2. Session 初始化
 * 3. 身分認證
 * 4. 錶盤檔案格式
 */
internal class XiaomiV2Transport(
    private val output: OutputStream,
    private val authenticator: XiaomiAuthProtocol
) {

    companion object {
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
        val channel: Int,
        val opcode: Int,
        val body: ByteArray,
        val encrypted: Boolean
    )

    private var nextSequence = 0

    @Synchronized
    fun sendEncryptedCommand(
        channel: Int,
        plaintext: ByteArray
    ): Int {

        validateChannel(channel)

        val encrypted = authenticator.encryptV2Message(
            plaintext
        )

        return sendDataPacket(
            channel = channel,
            opcode = OPCODE_ENCRYPTED,
            body = encrypted
        )
    }

    @Synchronized
    fun sendPlaintextCommand(
        channel: Int,
        plaintext: ByteArray
    ): Int {

        validateChannel(channel)

        return sendDataPacket(
            channel = channel,
            opcode = OPCODE_PLAINTEXT,
            body = plaintext
        )
    }

    @Synchronized
    fun sendAck(receivedSequence: Int) {
        require(receivedSequence in 0..255)

        writeFrame(
            type = PACKET_ACK,
            sequence = receivedSequence,
            payload = byteArrayOf()
        )
    }

    @Synchronized
    fun sendSessionPacket(
        opcode: Int,
        payload: ByteArray = byteArrayOf()
    ): Int {

        require(opcode in 0..255)

        val body = byteArrayOf(opcode.toByte()) + payload
        val sequence = allocateSequence()

        writeFrame(
            type = PACKET_SESSION,
            sequence = sequence,
            payload = body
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

        if (payloadLength > MAX_PAYLOAD_SIZE) {
            throw IOException("V2 Payload 長度超出限制。")
        }

        if (frame.size != HEADER_SIZE + payloadLength) {
            throw IOException(
                "V2 封包長度不符，預期 ${HEADER_SIZE + payloadLength}，" +
                    "實際 ${frame.size}。"
            )
        }

        val expectedCrc =
            (frame[6].toInt() and 0xFF) or
            ((frame[7].toInt() and 0xFF) shl 8)

        val payload = frame.copyOfRange(
            HEADER_SIZE,
            frame.size
        )

        val actualCrc = crc16Arc(payload)

        if (actualCrc != expectedCrc) {
            throw IOException(
                "V2 CRC16 錯誤，預期 $expectedCrc，實際 $actualCrc。"
            )
        }

        if (type !in PACKET_ACK..PACKET_DATA) {
            throw IOException("未知 V2 Packet Type：$type。")
        }

        return Packet(
            type = type,
            sequence = sequence,
            payload = payload
        )
    }

    fun decodeDataMessage(packet: Packet): DataMessage {

        if (packet.type != PACKET_DATA) {
            throw IOException("目前封包不是 Data Packet。")
        }

        if (packet.payload.size < 2) {
            throw IOException("V2 Data Payload 長度不足。")
        }

        val channel =
            packet.payload[0].toInt() and 0x0F

        val opcode =
            packet.payload[1].toInt() and 0xFF

        val body = packet.payload.copyOfRange(
            2,
            packet.payload.size
        )

        return when (opcode) {

            OPCODE_PLAINTEXT -> {
                DataMessage(
                    channel = channel,
                    opcode = opcode,
                    body = body,
                    encrypted = false
                )
            }

            OPCODE_ENCRYPTED -> {
                val plaintext =
                    authenticator.decryptV2Message(body)

                DataMessage(
                    channel = channel,
                    opcode = opcode,
                    body = plaintext,
                    encrypted = true
                )
            }

            else -> {
                throw IOException(
                    "不支援的 V2 Data Opcode：$opcode。"
                )
            }
        }
    }

    private fun sendDataPacket(
        channel: Int,
        opcode: Int,
        body: ByteArray
    ): Int {

        if (body.size + 2 > MAX_PAYLOAD_SIZE) {
            throw IOException("V2 Data Payload 超過長度限制。")
        }

        val payload = byteArrayOf(
            channel.toByte(),
            opcode.toByte()
        ) + body

        val sequence = allocateSequence()

        writeFrame(
            type = PACKET_DATA,
            sequence = sequence,
            payload = payload
        )

        return sequence
    }

    private fun writeFrame(
        type: Int,
        sequence: Int,
        payload: ByteArray
    ) {

        val frame = encodeFrame(
            type,
            sequence,
            payload
        )

        output.write(frame)
        output.flush()
    }

    private fun allocateSequence(): Int {
        val result = nextSequence
        nextSequence = (nextSequence + 1) and 0xFF
        return result
    }

    private fun validateChannel(channel: Int) {
        require(channel in 0..15) {
            "V2 Channel 必須介於 0 到 15。"
        }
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

        val frame = ByteArray(
            HEADER_SIZE + payload.size
        )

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
}
