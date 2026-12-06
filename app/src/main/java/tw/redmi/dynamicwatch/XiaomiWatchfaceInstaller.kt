package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * 錶盤安裝流程（參考 Gadgetbridge 公開的 Xiaomi 協定欄位定義，自行實作）：
 *
 * 1. Command type 4 / subtype 4：watchface.watchfaceInstallStart { id, size }
 *    手錶回 watchface.installStatus，0 = 可以安裝，2 = 已安裝過
 * 2. Command type 22 / subtype 0：dataUpload.dataUploadRequest { type = 16, md5, size }
 *    手錶回 dataUpload.dataUploadAck { md5, unknown2, resumePosition, chunkSize }
 * 3. 在明文資料通道（raw channel 2）分塊傳送：
 *    payload = [0x00, type] + md5(16) + u32 size + 檔案 + crc32(前面全部)
 *    每塊 = u16 總塊數 + u16 第幾塊（從 1 起）+ 內容，每塊大小 = chunkSize
 */
internal object XiaomiWatchfaceInstaller {

    const val CHANNEL_FILE_DATA = XiaomiV2Transport.CHANNEL_DATA

    const val COMMAND_TYPE_DATA_UPLOAD = 22
    const val SUBTYPE_UPLOAD_START = 0
    const val SUBTYPE_WATCHFACE_SET = 1
    const val SUBTYPE_WATCHFACE_INSTALL = 4
    const val SUBTYPE_WATCHFACE_INSTALL_RESULT = 5
    const val UPLOAD_TYPE_WATCHFACE = 16
    const val DEFAULT_CHUNK_SIZE = 2048

    /** 免簽章安裝用的版本碼（參考開源 Redmi Watch 5 Active 實測：韌體要求 field 3 = 65536）。 */
    const val DEFAULT_VERSION_CODE = 65536L

    /**
     * type 4 / subtype 4：watchface(6).installStart(6){ 1:id, 2:size, 3:versionCode }。
     * 關鍵差異是補上 field 3 版本碼——Redmi Watch 5 Active 實測沒帶就回 status 6，
     * 帶了就不需要小米伺服器簽章。
     */
    fun buildInstallStart(watchfaceId: String, size: Int, versionCode: Long = DEFAULT_VERSION_CODE): ByteArray {
        val start = Proto()
            .string(1, watchfaceId)
            .varint(2, size.toLong())
            .varint(3, versionCode)
            .build()
        val watchface = Proto().bytes(6, start).build()
        return Proto()
            .varint(1, XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE.toLong())
            .varint(2, SUBTYPE_WATCHFACE_INSTALL.toLong())
            .bytes(6, watchface)
            .build()
    }

    /** type 4 / subtype 1：切換到指定錶盤。watchface(6){ 2:id }。 */
    fun buildActivate(watchfaceId: String): ByteArray {
        val watchface = Proto().string(2, watchfaceId).build()
        return Proto()
            .varint(1, XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE.toLong())
            .varint(2, SUBTYPE_WATCHFACE_SET.toLong())
            .bytes(6, watchface)
            .build()
    }

    /** type 22 / subtype 0 */
    fun buildUploadRequest(file: ByteArray): ByteArray {
        val request = Proto()
            .varint(1, UPLOAD_TYPE_WATCHFACE.toLong())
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

    fun isInstallResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE &&
            command.subtype == SUBTYPE_WATCHFACE_INSTALL

    fun isInstallResultResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == XiaomiWatchfaceProtocol.COMMAND_TYPE_WATCHFACE &&
            command.subtype == SUBTYPE_WATCHFACE_INSTALL_RESULT

    fun isUploadResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == COMMAND_TYPE_DATA_UPLOAD &&
            (command.subtype ?: 0) == SUBTYPE_UPLOAD_START

    /**
     * 解析 type 4/sub 5 的安裝結果碼：watchface(6).installResult(7){ 2:code }。
     * InstallResult.Code：0 VERIFY_FAILED、1 INSTALL_FAILED、2 INSTALL_SUCCESS、3 INSTALL_USED。
     * 2 或 3 代表成功。沒有這個欄位時回傳 null。
     */
    fun parseInstallResultCode(command: XiaomiProtoParser.Command): Long? {
        val watchface = command.fields.firstOrNull { it.number == 6 }?.bytes ?: return null
        val result = XiaomiProtoParser.parseFields(watchface)
            .firstOrNull { it.number == 7 }?.bytes ?: return null
        return XiaomiProtoParser.parseFields(result)
            .firstOrNull { it.number == 2 && it.varint != null }
            ?.varint
    }

    data class PrepareReply(
        /** 0 = 可以上傳；其他值或 null 代表手錶拒絕或沒給狀態。 */
        val prepareStatus: Long?,
        /** 命令層 status（field 100）；非 0 代表命令出錯。 */
        val commandStatus: Long?,
        val expectedSliceLength: Int?
    )

    /**
     * 解析 type 4/sub 4 的回應。手錶可能用兩種格式回：
     *   watchface(6).field5 = installStatus（舊版 / 平鋪）
     *   watchface(6).field9 = Watchface.9{ 2:prepareStatus, 4:expectedSliceLength }（新版巢狀）
     */
    fun parsePrepareReply(command: XiaomiProtoParser.Command): PrepareReply {
        val watchface = command.fields.firstOrNull { it.number == 6 }?.bytes
        val wfFields = watchface?.let { XiaomiProtoParser.parseFields(it) }
        val flatStatus = wfFields?.firstOrNull { it.number == 5 && it.varint != null }?.varint
        val nested = wfFields?.firstOrNull { it.number == 9 }?.bytes
            ?.let { XiaomiProtoParser.parseFields(it) }
        val nestedStatus = nested?.firstOrNull { it.number == 2 && it.varint != null }?.varint
        val slice = nested?.firstOrNull { it.number == 4 && it.varint != null }?.varint?.toInt()
        return PrepareReply(
            prepareStatus = flatStatus ?: nestedStatus,
            commandStatus = command.status,
            expectedSliceLength = slice
        )
    }

    /** 回傳 watchface.installStatus；沒有這個欄位時回傳 null。 */
    fun parseInstallStatus(command: XiaomiProtoParser.Command): Long? =
        parsePrepareReply(command).prepareStatus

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

    /** 依 chunkSize 切好每一塊（含 4 bytes 塊號標頭）。 */
    fun buildChunks(file: ByteArray, chunkSize: Int): List<ByteArray> {
        require(chunkSize > 4) { "chunkSize 太小：$chunkSize" }

        val md5 = md5(file)
        val body = ByteArrayOutputStream()
        body.write(0)
        body.write(UPLOAD_TYPE_WATCHFACE)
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
