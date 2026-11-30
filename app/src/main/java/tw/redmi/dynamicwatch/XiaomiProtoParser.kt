
package tw.redmi.dynamicwatch

import java.io.IOException

internal object XiaomiProtoParser {

    private const val MAX_NESTING_DEPTH = 4
    private const val MAX_INPUT_BYTES = 1024 * 1024

    data class Field(
        val number: Int,
        val wireType: Int,
        val varint: Long? = null,
        val bytes: ByteArray? = null,
        val nestedFields: List<Field>? = null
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

        return Command(
            type = type,
            subtype = subtype,
            status = status,
            fields = fields
        )
    }

    fun parseFields(data: ByteArray): List<Field> {
        if (data.size > MAX_INPUT_BYTES) {
            throw IOException("Protobuf 資料超過安全解析上限。")
        }

        return parseFieldsInternal(data, 0)
    }

    private fun parseFieldsInternal(
        data: ByteArray,
        depth: Int
    ): List<Field> {

        if (depth > MAX_NESTING_DEPTH) {
            throw IOException("Protobuf 巢狀深度超過限制。")
        }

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

                if (shift == 63 && b > 1) {
                    throw IOException("Protobuf Varint 超出 64 位元範圍。")
                }

                value = value or (
                    (b and 0x7F).toLong() shl shift
                )

                if ((b and 0x80) == 0) {
                    return value
                }

                shift += 7
            }

            throw IOException("Protobuf Varint 過長。")
        }

        while (offset < data.size) {

            if (result.size >= 512) {
                throw IOException("Protobuf 欄位數量超過限制。")
            }

            val tagValue = readVarint()

            if (tagValue <= 0 || tagValue > Int.MAX_VALUE) {
                throw IOException("Protobuf Tag 無效。")
            }

            val tag = tagValue.toInt()
            val number = tag ushr 3
            val wireType = tag and 7

            if (number <= 0) {
                throw IOException("Protobuf Field Number 無效。")
            }

            when (wireType) {

                // Varint
                0 -> {
                    result += Field(
                        number = number,
                        wireType = wireType,
                        varint = readVarint()
                    )
                }

                // Fixed64
                1 -> {
                    if (data.size - offset < 8) {
                        throw IOException("Protobuf Fixed64 不完整。")
                    }

                    val value = data.copyOfRange(
                        offset,
                        offset + 8
                    )

                    offset += 8

                    result += Field(
                        number = number,
                        wireType = wireType,
                        bytes = value
                    )
                }

                // Length-delimited
                2 -> {
                    val length = readVarint()

                    if (
                        length < 0 ||
                        length > data.size - offset
                    ) {
                        throw IOException("Protobuf Bytes 長度錯誤。")
                    }

                    val end = offset + length.toInt()

                    val value = data.copyOfRange(
                        offset,
                        end
                    )

                    offset = end

                    // 嘗試解析下一層 Protobuf。
                    // 失敗時保留原始 Bytes，不影響外層解析。
                    val nested = if (
                        value.isNotEmpty() &&
                        depth < MAX_NESTING_DEPTH
                    ) {
                        try {
                            parseFieldsInternal(
                                value,
                                depth + 1
                            ).takeIf { it.isNotEmpty() }
                        } catch (_: Exception) {
                            null
                        }
                    } else {
                        null
                    }

                    result += Field(
                        number = number,
                        wireType = wireType,
                        bytes = value,
                        nestedFields = nested
                    )
                }

                // Fixed32
                5 -> {
                    if (data.size - offset < 4) {
                        throw IOException("Protobuf Fixed32 不完整。")
                    }

                    val value = data.copyOfRange(
                        offset,
                        offset + 4
                    )

                    offset += 4

                    result += Field(
                        number = number,
                        wireType = wireType,
                        bytes = value
                    )
                }

                else -> {
                    throw IOException(
                        "不支援的 Protobuf Wire Type：$wireType。"
                    )
                }
            }
        }

        return result
    }
}
