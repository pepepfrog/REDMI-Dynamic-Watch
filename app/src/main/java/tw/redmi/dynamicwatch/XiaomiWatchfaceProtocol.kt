package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 小米手錶「錶盤」Protobuf 命令（Command type 4）。
 *
 * 命令編號參考開源專案 Gadgetbridge 的 Xiaomi 協定說明：
 *   type 4 / subtype 0 = 讀取錶盤列表（唯讀）
 *   type 4 / subtype 1 = 切換錶盤
 *   type 4 / subtype 2 = 刪除錶盤
 *   type 4 / subtype 4 = 安裝錶盤
 *
 * 目前只實作唯讀的「讀取錶盤列表」，不會改變手錶狀態。
 */
internal object XiaomiWatchfaceProtocol {

    /** V2 SPP 的 Protobuf 命令通道（認證後加密）。與認證共用 raw channel 1。 */
    const val CHANNEL_PROTOBUF_COMMAND = XiaomiV2Transport.CHANNEL_AUTHENTICATION

    const val COMMAND_TYPE_WATCHFACE = 4
    const val SUBTYPE_WATCHFACE_LIST = 0

    data class WatchfaceInfo(
        val id: String?,
        val name: String?,
        val active: Boolean,
        val canDelete: Boolean,
        val otherFields: Map<Int, Long>
    )

    /** Command { type = 4; subtype = 0 } → 08 04 10 00 */
    fun buildWatchfaceListRequest(): ByteArray {
        val out = ByteArrayOutputStream()
        writeVarint(out, (1 shl 3).toLong())
        writeVarint(out, COMMAND_TYPE_WATCHFACE.toLong())
        writeVarint(out, (2 shl 3).toLong())
        writeVarint(out, SUBTYPE_WATCHFACE_LIST.toLong())
        return out.toByteArray()
    }

    fun isWatchfaceListResponse(command: XiaomiProtoParser.Command): Boolean =
        command.type == COMMAND_TYPE_WATCHFACE &&
            (command.subtype ?: 0) == SUBTYPE_WATCHFACE_LIST

    /**
     * 解析 Command.watchface(6).watchfaceList(1).watchface(1, repeated)。
     * 回傳 null 代表回應裡沒有錶盤列表。
     */
    fun parseWatchfaceList(commandBytes: ByteArray): List<WatchfaceInfo>? {
        val watchface = readFields(commandBytes)
            .firstOrNull { it.number == 6 && it.bytes != null }
            ?.bytes
            ?: return null

        val list = readFields(watchface)
            .firstOrNull { it.number == 1 && it.bytes != null }
            ?.bytes
            ?: return null

        return readFields(list)
            .filter { it.number == 1 && it.bytes != null }
            .map { parseWatchfaceInfo(it.bytes!!) }
    }

    private fun parseWatchfaceInfo(data: ByteArray): WatchfaceInfo {
        var id: String? = null
        var name: String? = null
        var active = false
        var canDelete = false
        val others = linkedMapOf<Int, Long>()

        for (field in readFields(data)) {
            when (field.number) {
                1 -> id = field.bytes?.toString(Charsets.UTF_8)
                2 -> name = field.bytes?.toString(Charsets.UTF_8)
                3 -> active = (field.varint ?: 0L) != 0L
                4 -> canDelete = (field.varint ?: 0L) != 0L
                else -> field.varint?.let { others[field.number] = it }
            }
        }

        return WatchfaceInfo(id, name, active, canDelete, others)
    }

    private class RawField(
        val number: Int,
        val varint: Long? = null,
        val bytes: ByteArray? = null
    )

    /** 只解析單層 Protobuf 欄位，不猜測巢狀結構。 */
    private fun readFields(data: ByteArray): List<RawField> {
        val result = mutableListOf<RawField>()
        var offset = 0

        fun readVarint(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                if (offset >= data.size) throw IOException("Protobuf Varint 不完整。")
                if (shift >= 64) throw IOException("Protobuf Varint 過長。")
                val b = data[offset++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return value
                shift += 7
            }
        }

        while (offset < data.size) {
            val key = readVarint()
            val number = (key ushr 3).toInt()
            when (val wireType = (key and 0x7).toInt()) {
                0 -> result += RawField(number, varint = readVarint())
                1 -> {
                    if (offset + 8 > data.size) throw IOException("Protobuf fixed64 不完整。")
                    offset += 8
                }
                2 -> {
                    val length = readVarint()
                    if (length < 0 || length > data.size - offset) {
                        throw IOException("Protobuf 長度欄位超出範圍。")
                    }
                    val end = offset + length.toInt()
                    result += RawField(number, bytes = data.copyOfRange(offset, end))
                    offset = end
                }
                5 -> {
                    if (offset + 4 > data.size) throw IOException("Protobuf fixed32 不完整。")
                    offset += 4
                }
                else -> throw IOException("不支援的 Protobuf WireType：$wireType")
            }
        }

        return result
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var remaining = value
        while ((remaining and -128L) != 0L) {
            out.write((remaining.toInt() and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }
        out.write(remaining.toInt())
    }
}
