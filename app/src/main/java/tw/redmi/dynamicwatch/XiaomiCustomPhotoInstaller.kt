package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 「自訂照片」錶盤安裝流程（免小米伺服器簽章）。
 *
 * 這組指令是從 Mi Fitness 實際安裝自訂照片的藍牙記錄逆向出來的，和商店錶盤
 * （type 4 / subtype 4，需要伺服器 RSA 簽章）不同，完全不帶簽章欄位：
 *
 * 1. Command type 4 / subtype 11：watchface(6).field12 {
 *        id(1), 2 = 1, md5Hex(4), size(5), name(6), 13 = FF FF FF FF
 *    }
 *    手錶回 watchface(6).field13 { id(1), status(2) }，status 2 欄位 = 0 代表可以上傳。
 *
 * 2. Command type 22 / subtype 0：dataUpload.dataUploadRequest {
 *        type = 48, md5(16 bytes), size
 *    }
 *    手錶回 dataUpload.dataUploadAck { md5, unknown2, resumePosition, chunkSize }。
 *
 * 3. 在明文資料通道（raw channel 2）分塊傳送，格式和一般上傳一樣：
 *    payload = [0x00, 48] + md5(16) + u32 size + 檔案 + crc32(前面全部)，
 *    每塊 = u16 總塊數 + u16 第幾塊（從 1 起）+ 內容。
 *
 * 4. 傳完後手錶主動回 Command type 4 / subtype 12：watchface(6).field14 {
 *        0(1), id(2), "<id>_album_bg.bin"(3)
 *    }，代表已存成相簿背景。
 *
 * 上傳內容是 410×502 的 raw RGB565 LE（411,640 bytes），由
 * [Rw6FaceEncoder.encodeAlbumRgb565] 產生。
 */
internal object XiaomiCustomPhotoInstaller {

    const val CHANNEL_FILE_DATA = XiaomiV2Transport.CHANNEL_DATA

    const val COMMAND_TYPE_DATA_UPLOAD = 22
    const val SUBTYPE_UPLOAD_START = 0
    const val SUBTYPE_CUSTOM_PREPARE = 11
    const val SUBTYPE_CUSTOM_FINISH = 12
    const val UPLOAD_TYPE_ALBUM = 48
    const val DEFAULT_CHUNK_SIZE = 2048

    /** Mi Fitness 自訂照片用的「相簿」錶盤槽位 ID。 */
    const val ALBUM_WATCHFACE_ID = "20230"

    /** type 4 / subtype 11 精簡版：Mi Fitness 在正式準備前會先送一次（只帶 id）。 */
    fun buildPrepareLight(watchfaceId: String): ByteArray {
        val prepare = Proto()
            .string(1, watchfaceId)
            .varint(2, 1)
            .bytes(13, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            .build()
        val watchface = Proto().bytes(12, prepare).build()
        return Proto()
            .varint(1, XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE.toLong())
            .varint(2, SUBTYPE_CUSTOM_PREPARE.toLong())
            .bytes(6, watchface)
            .build()
    }

    /**
     * type 2 / subtype 67：system(4).field46 { 1 = 5 }。
     * Mi Fitness 在兩次 subtype 11 之間送出，用途未知，照抄以符合原流程。
     */
    fun buildSystem67(): ByteArray {
        val inner = Proto().varint(1, 5).build()
        val system = Proto().bytes(46, inner).build()
        return Proto()
            .varint(1, 2)
            .varint(2, 67)
            .bytes(4, system)
            .build()
    }

    /** type 4 / subtype 11：準備上傳自訂照片。 */
    fun buildPrepare(watchfaceId: String, file: ByteArray, name: String): ByteArray {
        val md5Hex = md5(file).joinToString("") { "%02x".format(it) }
        val prepare = Proto()
            .string(1, watchfaceId)
            .varint(2, 1)
            .string(4, md5Hex)
            .varint(5, file.size.toLong())
            .bytes(6, name.toByteArray(Charsets.UTF_8))
            .bytes(13, byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
            .build()
        val watchface = Proto().bytes(12, prepare).build()
        return Proto()
            .varint(1, XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE.toLong())
            .varint(2, SUBTYPE_CUSTOM_PREPARE.toLong())
            .bytes(6, watchface)
            .build()
    }

    /** type 22 / subtype 0，檔案類型 48。 */
    fun buildUploadRequest(file: ByteArray): ByteArray {
        val request = Proto()
            .varint(1, UPLOAD_TYPE_ALBUM.toLong())
            .bytes(2, md5(file))
            .varint(3, file.size.toLong())
            .build()
        val dataUpload = Proto().bytes(1, request).build()
        return Proto()
            .varint(1, COMMAND_TYPE_DATA_UPLOAD.toLong())
            .varint(2, SUBTYPE_UPLOAD_START.toLong())
            .bytes(24, dataUpload)
            .build()
    }

    fun isPrepareResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE &&
            command.subtype == SUBTYPE_CUSTOM_PREPARE

    fun isFinishResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE &&
            command.subtype == SUBTYPE_CUSTOM_FINISH

    fun isUploadResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == COMMAND_TYPE_DATA_UPLOAD &&
            (command.subtype ?: 0) == SUBTYPE_UPLOAD_START

    /** 回傳 watchface.field13.status（欄位 2）；沒有這個欄位時回傳 null。 */
    fun parsePrepareStatus(command: XiaomiProtoParser.Command): Long? {
        val watchface = command.fields.firstOrNull { it.number == 6 }?.bytes ?: return null
        val field13 = XiaomiProtoParser.parseFields(watchface)
            .firstOrNull { it.number == 13 }?.bytes ?: return null
        return XiaomiProtoParser.parseFields(field13)
            .firstOrNull { it.number == 2 && it.varint != null }
            ?.varint
    }

    /** 回傳手錶存檔的檔名（watchface.field14.field3），例如 20230_album_bg.bin。 */
    fun parseFinishName(command: XiaomiProtoParser.Command): String? {
        val watchface = command.fields.firstOrNull { it.number == 6 }?.bytes ?: return null
        val field14 = XiaomiProtoParser.parseFields(watchface)
            .firstOrNull { it.number == 14 }?.bytes ?: return null
        return XiaomiProtoParser.parseFields(field14)
            .firstOrNull { it.number == 3 && it.bytes != null }
            ?.bytes?.toString(Charsets.UTF_8)
    }

    data class UploadAck(
        val unknown2: Long,
        val resumePosition: Long,
        val chunkSize: Int?
    )

    fun parseUploadAck(command: XiaomiProtoParser.Command): UploadAck? {
        val dataUpload = command.fields.firstOrNull { it.number == 24 }?.bytes ?: return null
        val ack = XiaomiProtoParser.parseFields(dataUpload)
            .firstOrNull { it.number == 2 }?.bytes ?: return null
        val fields = XiaomiProtoParser.parseFields(ack)
        fun varint(n: Int) = fields.firstOrNull { it.number == n && it.varint != null }?.varint
        return UploadAck(
            unknown2 = varint(2) ?: 0L,
            resumePosition = varint(4) ?: 0L,
            chunkSize = varint(5)?.toInt()
        )
    }

    /** 依 chunkSize 切好每一塊（含 4 bytes 塊號標頭），檔案類型標成 48。 */
    fun buildChunks(file: ByteArray, chunkSize: Int): List<ByteArray> {
        require(chunkSize > 4) { "chunkSize 太小：$chunkSize" }

        val md5 = md5(file)
        val body = ByteArrayOutputStream()
        body.write(0)
        body.write(UPLOAD_TYPE_ALBUM)
        body.write(md5)
        body.write(u32(file.size.toLong()))
        body.write(file)
        val withoutCrc = body.toByteArray()
        val payload = withoutCrc + u32(Rw6FaceEncoder.crc32(withoutCrc))

        val partSize = chunkSize - 4
        val total = (payload.size + partSize - 1) / partSize
        require(total <= 0xFFFF) { "檔案太大，分塊數超過上限" }

        return (0 until total).map { i ->
            val start = i * partSize
            val end = minOf(start + partSize, payload.size)
            val chunk = ByteArray(4 + end - start)
            chunk[0] = (total and 0xFF).toByte()
            chunk[1] = ((total ushr 8) and 0xFF).toByte()
            chunk[2] = ((i + 1) and 0xFF).toByte()
            chunk[3] = (((i + 1) ushr 8) and 0xFF).toByte()
            System.arraycopy(payload, start, chunk, 4, end - start)
            chunk
        }
    }

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    private fun u32(v: Long) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte()
    )

    private class Proto {
        private val out = ByteArrayOutputStream()

        fun varint(field: Int, value: Long): Proto {
            writeVarint((field shl 3).toLong())
            writeVarint(value)
            return this
        }

        fun bytes(field: Int, value: ByteArray): Proto {
            writeVarint(((field shl 3) or 2).toLong())
            writeVarint(value.size.toLong())
            out.write(value)
            return this
        }

        fun string(field: Int, value: String) = bytes(field, value.toByteArray(Charsets.UTF_8))

        fun build(): ByteArray = out.toByteArray()

        private fun writeVarint(value: Long) {
            var v = value
            while (v >= 0x80) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }
    }
}
