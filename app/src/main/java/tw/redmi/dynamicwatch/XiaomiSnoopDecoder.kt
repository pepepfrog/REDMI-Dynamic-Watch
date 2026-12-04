package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 解析 Android 藍牙 HCI 記錄（btsnoop_hci.log，或含有它的錯誤報告 zip），
 * 找出手機與小米手錶之間的 SPP V2 封包，用 Auth Key 在手機上解密，
 * 並把用 channel 2 上傳的檔案（例如錶盤）還原出來。
 *
 * Auth Key 只在本機使用，不會寫進報告。
 */
internal object XiaomiSnoopDecoder {

    class Result(
        val report: String,
        val summary: String,
        val uploadedFiles: List<ByteArray>
    )

    private class Frame(
        val fromPhone: Boolean,
        val timestampUs: Long,
        val type: Int,
        val sequence: Int,
        val payload: ByteArray
    )

    fun decode(input: InputStream, fileName: String, authKey: ByteArray): Result {
        val snoop = if (fileName.endsWith(".zip", ignoreCase = true)) {
            extractSnoopFromZip(input)
        } else {
            input.readBytes()
        }

        val frames = extractV2Frames(snoop)
        return decodeFrames(frames, authKey)
    }

    // ---------------- btsnoop → RFCOMM 資料流 ----------------

    private fun extractSnoopFromZip(input: InputStream): ByteArray {
        val found = mutableListOf<Pair<String, ByteArray>>()
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name
                if (!entry.isDirectory && name.contains("btsnoop", ignoreCase = true) &&
                    !name.contains("..")
                ) {
                    found += name to zip.readBytes()
                } else if (!entry.isDirectory && name.endsWith(".zip", ignoreCase = true)) {
                    // 有些手機把記錄再包一層 zip
                    try {
                        val inner = extractSnoopFromZip(zip.readBytes().inputStream())
                        found += name to inner
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return found
            .filter { it.second.size > 16 && String(it.second, 0, 7, Charsets.US_ASCII) == "btsnoop" }
            .maxByOrNull { it.second.size }
            ?.second
            ?: throw IllegalArgumentException("zip 裡找不到 btsnoop 記錄")
    }

    private class Stream {
        val data = ByteArrayOutputStream()
        val times = mutableListOf<Pair<Int, Long>>() // 資料位移 → 時間
    }

    private fun extractV2Frames(snoop: ByteArray): List<Frame> {
        require(snoop.size > 16 && String(snoop, 0, 7, Charsets.US_ASCII) == "btsnoop") {
            "不是 btsnoop 記錄檔"
        }

        // key: 方向 + ACL handle
        val l2capBuffers = HashMap<String, ByteArrayOutputStream>()
        val l2capExpected = HashMap<String, Int>()
        // key: 方向 + handle + CID + DLCI
        val streams = LinkedHashMap<String, Stream>()

        var pos = 16
        while (pos + 24 <= snoop.size) {
            val included = be32(snoop, pos + 4)
            val flags = be32(snoop, pos + 8)
            val ts = be64(snoop, pos + 16)
            val start = pos + 24
            pos = start + included
            if (included <= 0 || pos > snoop.size) break

            val received = (flags and 1) == 1
            var p = start
            if (snoop[p].toInt() != 0x02) continue // 只看 ACL
            p++
            if (included < 5) continue
            val handleField = le16(snoop, p)
            val aclLen = le16(snoop, p + 2)
            p += 4
            val handle = handleField and 0x0FFF
            val pb = (handleField ushr 12) and 0x3
            val aclData = snoop.copyOfRange(p, minOf(p + aclLen, start + included))

            val key = "${if (received) "W" else "P"}:$handle"
            if (pb == 0x1) {
                l2capBuffers[key]?.write(aclData) ?: continue
            } else {
                if (aclData.size < 4) continue
                l2capBuffers[key] = ByteArrayOutputStream().apply { write(aclData) }
                l2capExpected[key] = le16(aclData, 0) + 4
            }

            val buffer = l2capBuffers[key] ?: continue
            val expected = l2capExpected[key] ?: continue
            if (buffer.size() < expected) continue

            val l2cap = buffer.toByteArray().copyOf(expected)
            l2capBuffers.remove(key)
            val cid = le16(l2cap, 2)
            if (cid < 0x40) continue // 跳過信令通道

            val rfcomm = l2cap.copyOfRange(4, l2cap.size)
            val info = rfcommInfo(rfcomm) ?: continue
            if (info.second.isEmpty()) continue

            val streamKey = "$key:$cid:${info.first}"
            val stream = streams.getOrPut(streamKey) { Stream() }
            stream.times += stream.data.size() to ts
            stream.data.write(info.second)
        }

        val frames = mutableListOf<Frame>()
        for ((key, stream) in streams) {
            val fromPhone = key.startsWith("P")
            frames += parseV2Stream(stream, fromPhone)
        }
        return frames.sortedBy { it.timestampUs }
    }

    /** 回傳 (DLCI, 資料)；不是 UIH 資料框或 DLCI 0 回傳 null。 */
    private fun rfcommInfo(frame: ByteArray): Pair<Int, ByteArray>? {
        if (frame.size < 4) return null
        val dlci = (frame[0].toInt() and 0xFF) ushr 2
        if (dlci == 0) return null
        val control = frame[1].toInt() and 0xFF
        if (control and 0xEF != 0xEF) return null // 只要 UIH
        var p = 2
        val l1 = frame[p++].toInt() and 0xFF
        val length = if (l1 and 1 == 1) {
            l1 ushr 1
        } else {
            if (p >= frame.size) return null
            (l1 ushr 1) or ((frame[p++].toInt() and 0xFF) shl 7)
        }
        if (control == 0xFF) p++ // 帶 credit 的 UIH
        if (p + length > frame.size) return null
        return dlci to frame.copyOfRange(p, p + length)
    }

    private fun parseV2Stream(stream: Stream, fromPhone: Boolean): List<Frame> {
        val data = stream.data.toByteArray()
        val result = mutableListOf<Frame>()
        var i = 0
        while (i + 8 <= data.size) {
            if (data[i] != 0xA5.toByte() || data[i + 1] != 0xA5.toByte()) {
                i++
                continue
            }
            val len = le16(data, i + 4)
            if (i + 8 + len > data.size) break
            val payload = data.copyOfRange(i + 8, i + 8 + len)
            val crc = le16(data, i + 6)
            if (crc16Arc(payload) != crc) {
                i++
                continue
            }
            val ts = stream.times.lastOrNull { it.first <= i }?.second ?: 0L
            result += Frame(
                fromPhone = fromPhone,
                timestampUs = ts,
                type = data[i + 2].toInt() and 0x0F,
                sequence = data[i + 3].toInt() and 0xFF,
                payload = payload
            )
            i += 8 + len
        }
        return result
    }

    // ---------------- 解密與報告 ----------------

    private fun decodeFrames(frames: List<Frame>, authKey: ByteArray): Result {
        val report = StringBuilder()
        val auth = XiaomiAuthProtocol(authKey, "", 0, "")
        var phoneToWatchKey: ByteArray? = null
        var watchToPhoneKey: ByteArray? = null
        var phoneNonce: ByteArray? = null
        var sessions = 0
        var badKey = 0
        var commandCount = 0
        val chunks = mutableListOf<ByteArray>()
        val files = mutableListOf<ByteArray>()

        report.appendLine("V2 封包數：${frames.size}")
        report.appendLine()

        for (f in frames) {
            if (f.type != 3 || f.payload.size < 2) continue
            val channel = f.payload[0].toInt() and 0x0F
            val opcode = f.payload[1].toInt() and 0xFF
            var body = f.payload.copyOfRange(2, f.payload.size)
            val dir = if (f.fromPhone) "手機→手錶" else "手錶→手機"

            if (opcode == 1 && channel == 1) {
                // 認證：抓 nonce
                val fields = protoFields(body)
                val authMsg = fields.firstOrNull { it.first == 3 }?.second as? ByteArray
                val authFields = authMsg?.let { protoFields(it) } ?: emptyList()
                val pn = (authFields.firstOrNull { it.first == 30 }?.second as? ByteArray)
                    ?.let { protoFields(it).firstOrNull { x -> x.first == 1 }?.second as? ByteArray }
                val wn = authFields.firstOrNull { it.first == 31 }?.second as? ByteArray
                if (pn != null && f.fromPhone) phoneNonce = pn
                if (wn != null && !f.fromPhone && phoneNonce != null) {
                    val wf = protoFields(wn)
                    val nonce = wf.firstOrNull { it.first == 1 }?.second as? ByteArray
                    val hmac = wf.firstOrNull { it.first == 2 }?.second as? ByteArray
                    if (nonce != null) {
                        val keys = auth.deriveCaptureKeys(phoneNonce!!, nonce, hmac)
                        if (keys == null) {
                            badKey++
                            report.appendLine("[認證] HMAC 不符：這段連線不是用這把金鑰（可能是別支手錶或金鑰錯）")
                        } else {
                            watchToPhoneKey = keys.first
                            phoneToWatchKey = keys.second
                            sessions++
                            report.appendLine("[認證] 第 $sessions 段連線，金鑰驗證成功")
                        }
                    }
                }
                continue
            }

            if (channel == 2 && opcode == 1 && f.fromPhone) {
                chunks += body
                continue
            }

            if (opcode == 2) {
                val key = if (f.fromPhone) phoneToWatchKey else watchToPhoneKey
                if (key == null) {
                    report.appendLine("$dir ch$channel 加密資料（尚無金鑰，略過）")
                    continue
                }
                body = auth.ctrWithKey(key, body)
            }

            if (channel != 1) {
                report.appendLine("$dir ch$channel ${body.size} bytes")
                continue
            }

            commandCount++
            val fields = protoFields(body)
            val type = fields.firstOrNull { it.first == 1 }?.second
            val subtype = fields.firstOrNull { it.first == 2 }?.second
            report.appendLine("$dir 指令 type=$type subtype=$subtype（${body.size} bytes）")
            report.appendLine("  ${hex(body, 512)}")
            report.appendLine("  ${describe(fields, "  ")}")
        }

        // 還原 channel 2 上傳的檔案
        var current = ByteArrayOutputStream()
        var expectedTotal = -1
        for (c in chunks) {
            if (c.size < 4) continue
            val total = le16(c, 0)
            val part = le16(c, 2)
            if (part == 1) {
                current = ByteArrayOutputStream()
                expectedTotal = total
            }
            current.write(c, 4, c.size - 4)
            if (part == expectedTotal && expectedTotal > 0) {
                val payload = current.toByteArray()
                // [0, type] md5(16) u32 size + 檔案 + crc32
                if (payload.size > 22 + 4) {
                    val size = le32(payload, 18)
                    if (22 + size <= payload.size) {
                        files += payload.copyOfRange(22, 22 + size)
                        report.appendLine()
                        report.appendLine(
                            "[上傳檔案] 第 ${files.size} 個：類型 ${payload[1].toInt() and 0xFF}，" +
                                "$size bytes，開頭 ${hex(payload.copyOfRange(22, minOf(22 + size, 22 + 16)), 16)}"
                        )
                    }
                }
                expectedTotal = -1
            }
        }

        val summary = buildString {
            appendLine("V2 封包：${frames.size}")
            appendLine("驗證成功的連線：$sessions" + if (badKey > 0) "（另有 $badKey 段金鑰不符）" else "")
            appendLine("解出的指令：$commandCount")
            append("還原的上傳檔案：${files.size}")
        }

        return Result(report.toString(), summary, files)
    }

    private fun describe(fields: List<Pair<Int, Any>>, indent: String, depth: Int = 0): String {
        if (depth > 4) return ""
        return fields.joinToString("\n$indent") { (n, v) ->
            when (v) {
                is Long -> "$n: $v"
                is ByteArray -> {
                    val nested = try {
                        if (v.isNotEmpty()) protoFields(v) else emptyList()
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val text = v.toString(Charsets.UTF_8)
                    if (nested.isNotEmpty() && depth < 4) {
                        "$n: {\n$indent  " + describe(nested, "$indent  ", depth + 1) + "\n$indent}"
                    } else if (v.isNotEmpty() && text.all { it.code in 0x20..0x7E }) {
                        "$n: \"$text\""
                    } else {
                        "$n: [${hex(v, 64)}]"
                    }
                }
                else -> "$n: $v"
            }
        }
    }

    /** 嚴格的單層 protobuf 解析，格式不合就丟例外。 */
    private fun protoFields(data: ByteArray): List<Pair<Int, Any>> {
        val out = mutableListOf<Pair<Int, Any>>()
        var p = 0
        fun varint(): Long {
            var v = 0L
            var shift = 0
            while (true) {
                require(p < data.size && shift < 64)
                val b = data[p++].toInt() and 0xFF
                v = v or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return v
                shift += 7
            }
        }
        while (p < data.size) {
            val key = varint()
            val num = (key ushr 3).toInt()
            require(num > 0)
            when ((key and 7).toInt()) {
                0 -> out += num to varint()
                2 -> {
                    val len = varint().toInt()
                    require(len >= 0 && p + len <= data.size)
                    out += num to data.copyOfRange(p, p + len)
                    p += len
                }
                5 -> { require(p + 4 <= data.size); out += num to le32(data, p).toLong(); p += 4 }
                1 -> { require(p + 8 <= data.size); p += 8; out += num to 0L }
                else -> throw IllegalArgumentException("wire type")
            }
        }
        return out
    }

    private fun hex(b: ByteArray, limit: Int): String {
        val s = b.take(limit).joinToString(" ") { "%02X".format(it) }
        return if (b.size > limit) "$s …(+${b.size - limit})" else s
    }

    private fun crc16Arc(data: ByteArray): Int {
        var crc = 0
        for (byte in data) {
            crc = crc xor (byte.toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }

    private fun le16(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, i: Int) =
        le16(b, i) or (le16(b, i + 2) shl 16)

    private fun be32(b: ByteArray, i: Int) =
        ((b[i].toInt() and 0xFF) shl 24) or ((b[i + 1].toInt() and 0xFF) shl 16) or
            ((b[i + 2].toInt() and 0xFF) shl 8) or (b[i + 3].toInt() and 0xFF)

    private fun be64(b: ByteArray, i: Int): Long =
        (be32(b, i).toLong() shl 32) or (be32(b, i + 4).toLong() and 0xFFFFFFFFL)
}
