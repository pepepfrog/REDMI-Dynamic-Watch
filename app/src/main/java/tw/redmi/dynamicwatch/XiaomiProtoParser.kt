
package tw.redmi.dynamicwatch

import java.io.IOException

internal object XiaomiProtoParser {

    data class Field(
        val number: Int,
        val wireType: Int,
        val varint: Long? = null,
        val bytes: ByteArray? = null
    )

    data class Command(
        val type: Int,
        val subtype: Int?,
        val status: Long?,
        val fields: List<Field>
    )

    fun parseCommand(data: ByteArray): Command {
        val fields = parseFields(data)

        val type = fields.firstOrNull {
            it.number == 1 && it.wireType == 0
        }?.varint?.toInt()
            ?: throw IOException("Protobuf Command 缺少 Type。")

        val subtype = fields.firstOrNull {
            it.number == 2 && it.wireType == 0
        }?.varint?.toInt()

        val status = fields.firstOrNull {
            it.number == 100 && it.wireType == 0
        }?.varint

        return Command(type, subtype, status, fields)
    }

    fun parseFields(data: ByteArray): List<Field> {
        val result = mutableListOf<Field>()
        var offset = 0

        fun readVarint(): Long {
            var value = 0L
            var shift = 0

            while (shift < 64) {
                if (offset >= data.size) {
                    throw IOException("Protobuf Varint 不完整。")
                }

                val b = data[offset++].toInt() and 0xFF
                value = value or ((b and 0x7F).toLong() shl shift)

                if ((b and 0x80) == 0) return value
                shift += 7
            }

            throw IOException("Protobuf Varint 過長。")
        }

        while (offset < data.size) {
            val tagValue = readVarint()
            if (tagValue > Int.MAX_VALUE) {
                throw IOException("Protobuf Tag 超出範圍。")
            }

            val tag = tagValue.toInt()
            val number = tag ushr 3
            val wireType = tag and 7

            if (number <= 0) {
                throw IOException("Protobuf Field Number 無效。")
            }

            when (wireType) {
                0 -> result += Field(number, wireType, varint = readVarint())

                1 -> {
                    if (data.size - offset < 8) {
                        throw IOException("Protobuf Fixed64 不完整。")
                    }
                    val value = data.copyOfRange(offset, offset + 8)
                    offset += 8
                    result += Field(number, wireType, bytes = value)
                }

                2 -> {
                    val length = readVarint()
                    if (length < 0 || length > data.size - offset) {
                        throw IOException("Protobuf Bytes 長度錯誤。")
                    }
                    val end = offset + length.toInt()
                    val value = data.copyOfRange(offset, end)
                    offset = end
                    result += Field(number, wireType, bytes = value)
                }

                5 -> {
                    if (data.size - offset < 4) {
                        throw IOException("Protobuf Fixed32 不完整。")
                    }
                    val value = data.copyOfRange(offset, offset + 4)
                    offset += 4
                    result += Field(number, wireType, bytes = value)
                }

                else -> throw IOException("不支援的 Protobuf Wire Type：$wireType。")
            }
        }

        return result
    }
}
