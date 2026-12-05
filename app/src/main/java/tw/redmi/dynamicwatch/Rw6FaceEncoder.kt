package tw.redmi.dynamicwatch

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * 產生 REDMI Watch 6 Lite 可用的 .face 錶盤檔（lqsw 容器 + wfxm 資源）。
 *
 * 格式依照 /mnt/project-files/specs/watch6lite-face-format.md 的整理：
 * - 圖片：256 色 BGRA 調色盤 + 每像素 1 byte 索引，再以 LZ4 block 壓縮
 * - resource.bin：64 bytes wfxm 標頭 + protobuf 版面 + 圖片表 + 圖片資料
 * - .face：36 bytes lqsw 標頭 + 44 bytes 索引表 + 47 個語言名稱項目 + resource.bin
 *
 * 目前只產生「整面一張靜態背景圖」的最小錶盤，用來驗證格式與安裝流程。
 */
internal object Rw6FaceEncoder {

    const val SCREEN_WIDTH = 410
    const val SCREEN_HEIGHT = 502

    /** Watch 6 Lite 自訂錶盤 ID 範圍。 */
    const val CUSTOM_ID_MIN = 30000L
    const val CUSTOM_ID_MAX = 30999L

    /**
     * 免簽章完整錶盤安裝測試用的 ID。小米韌體在 type 4/sub 4 安裝請求就會檢查 ID，
     * 只接受 9 或 12 位英數（開源 AstroBox resutils：VALID_WATCHFACE_ID_LENGTHS=[9,12]），
     * 之前用的 5 位「30000」會被回 status 3。這裡用一個不太會撞到商店錶盤的 9 位數字。
     */
    const val FACE_TEST_ID = 900000001L

    private const val THEME_COUNT = 5
    private const val IMAGE_RECORD_FLAG = 261
    private const val EMPTY_RECORD_FLAG = 256

    private val WFXM_TEMPLATE = hex(
        "77 66 78 6d f6 ec bd 69 33 30 32 34 35 00 00 00 00 00 00 00 00 00 00 00 " +
            "32 2e 30 00 00 00 00 00 07 00 00 00 00 01 00 01 ea 05 00 00 40 0a 00 00 " +
            "73 a4 02 00 00 00 00 00 00 00 00 00 00 00 00 00"
    )

    private val LANG_NAMES = listOf(
        "ZH_CN", "ZH_HK", "EN_GB", "FR_FR", "DE_DE", "RU_RU", "IT_IT", "ES_ES",
        "HI_IN", "JA_JP", "CS_CZ", "RO_RO", "LT_LT", "NL_NL", "SL_SI", "HU_HU",
        "PL_PL", "UK_UA", "SK_SK", "DA_DK", "ID_ID", "KO_KR", "PT_PT", "TR_TR",
        "TH_TH", "VI_VN", "EN_PH", "EL_GR", "AR_SA", "SV_SE", "FI_FI", "FA_IR",
        "NB_NO", "HR_HR", "MY_MY", "HE_IL", "MN_MN", "SA_IN", "AR_AR", "KM_KM",
        "BN_BN", "BM_BM", "BG_BG", "PT_BR", "IN_ID", "SR_RS", "ZH_TW"
    )

    /**
     * @param argb 410×502 的 ARGB 像素（Android Bitmap.getPixels 的格式）
     */
    fun buildStaticFace(
        watchfaceId: Long,
        name: String,
        argb: IntArray,
        width: Int = SCREEN_WIDTH,
        height: Int = SCREEN_HEIGHT
    ): ByteArray {
        val idLen = watchfaceId.toString().length
        require(watchfaceId in CUSTOM_ID_MIN..CUSTOM_ID_MAX || idLen == 9 || idLen == 12) {
            "錶盤 ID 必須在 $CUSTOM_ID_MIN–$CUSTOM_ID_MAX 之間，或為 9/12 位數字"
        }
        require(argb.size == width * height) { "像素數量與尺寸不符" }

        // 索引 0 保留，1..5 是預覽圖位置（不放），背景圖用 6，與 EasyFace 一致。
        val backgroundIndex = THEME_COUNT + 1
        val image = encodeImage(argb, width, height, backgroundIndex)

        val layout = buildLayout(backgroundIndex)
        val resource = buildResource(
            watchfaceId,
            layout,
            mapOf(backgroundIndex to EncodedImage(width, height, image))
        )
        return buildLqsw(watchfaceId, name, resource)
    }

    /**
     * 自訂照片（相簿背景）用的 raw RGB565 LE 影格。
     *
     * 這是 Mi Fitness「自訂照片」錶盤實際上傳的格式：
     * 410×502×2 = 411,640 bytes，沒有任何標頭或壓縮，低位元組在前。
     * 每個像素兩個 byte：R 取高 5 bit、G 取高 6 bit、B 取高 5 bit，
     * 組成 0bRRRRRGGGGGGBBBBB 後以 little-endian 寫出。
     *
     * @param argb 410×502 的 ARGB 像素（Android Bitmap.getPixels 的格式）
     */
    fun encodeAlbumRgb565(
        argb: IntArray,
        width: Int = SCREEN_WIDTH,
        height: Int = SCREEN_HEIGHT
    ): ByteArray {
        require(argb.size == width * height) { "像素數量與尺寸不符" }
        val out = ByteArray(width * height * 2)
        for (i in argb.indices) {
            val p = argb[i]
            val r = (p ushr 19) and 0x1F   // 取紅色高 5 bit
            val g = (p ushr 10) and 0x3F   // 取綠色高 6 bit
            val b = (p ushr 3) and 0x1F    // 取藍色高 5 bit
            val rgb565 = (r shl 11) or (g shl 5) or b
            out[i * 2] = (rgb565 and 0xFF).toByte()
            out[i * 2 + 1] = ((rgb565 ushr 8) and 0xFF).toByte()
        }
        return out
    }

    class EncodedImage(val width: Int, val height: Int, val data: ByteArray)

    // ---------------- 圖片 ----------------

    /** 回傳 12 bytes 標頭 + LZ4 資料；標頭第一個 u16 是圖片索引。 */
    fun encodeImage(argb: IntArray, width: Int, height: Int, index: Int): ByteArray {
        val palette = buildPalette(argb)
        val indices = mapToPalette(argb, palette)

        val raw = ByteArray(1024 + indices.size)
        for (i in palette.indices) {
            val c = palette[i]
            raw[i * 4] = (c and 0xFF).toByte()             // B
            raw[i * 4 + 1] = ((c ushr 8) and 0xFF).toByte()  // G
            raw[i * 4 + 2] = ((c ushr 16) and 0xFF).toByte() // R
            raw[i * 4 + 3] = ((c ushr 24) and 0xFF).toByte() // A
        }
        System.arraycopy(indices, 0, raw, 1024, indices.size)

        val compressed = Lz4Block.compress(raw)

        val out = ByteArray(12 + compressed.size)
        putU16(out, 0, index)
        putU16(out, 2, width)
        putU16(out, 4, height)
        out[6] = 5
        out[7] = 1
        putU32(out, 8, raw.size.toLong())
        System.arraycopy(compressed, 0, out, 12, compressed.size)
        return out
    }

    /**
     * 選出最多 256 色：先把顏色量化到每通道 4 bits 統計出現次數，
     * 取最常出現的 256 組，再用各組的平均色當調色盤。
     */
    private fun buildPalette(argb: IntArray): IntArray {
        val counts = IntArray(1 shl 16)
        val sumA = LongArray(1 shl 16)
        val sumR = LongArray(1 shl 16)
        val sumG = LongArray(1 shl 16)
        val sumB = LongArray(1 shl 16)

        for (c in argb) {
            val key = bucket(c)
            counts[key]++
            sumA[key] += ((c ushr 24) and 0xFF).toLong()
            sumR[key] += ((c ushr 16) and 0xFF).toLong()
            sumG[key] += ((c ushr 8) and 0xFF).toLong()
            sumB[key] += (c and 0xFF).toLong()
        }

        val top = counts.indices
            .filter { counts[it] > 0 }
            .sortedByDescending { counts[it] }
            .take(256)

        return IntArray(256) { i ->
            if (i >= top.size) {
                0
            } else {
                val k = top[i]
                val n = counts[k]
                val a = (sumA[k] / n).toInt()
                val r = (sumR[k] / n).toInt()
                val g = (sumG[k] / n).toInt()
                val b = (sumB[k] / n).toInt()
                (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    private fun mapToPalette(argb: IntArray, palette: IntArray): ByteArray {
        val cache = HashMap<Int, Int>()
        val used = palette.indices.filter { it == 0 || palette[it] != 0 }

        return ByteArray(argb.size) { p ->
            val c = argb[p]
            val idx = cache.getOrPut(c) {
                var best = 0
                var bestDist = Long.MAX_VALUE
                for (i in used) {
                    val d = distance(c, palette[i])
                    if (d < bestDist) {
                        bestDist = d
                        best = i
                    }
                }
                best
            }
            idx.toByte()
        }
    }

    private fun bucket(c: Int): Int =
        (((c ushr 28) and 0xF) shl 12) or
            (((c ushr 20) and 0xF) shl 8) or
            (((c ushr 12) and 0xF) shl 4) or
            ((c ushr 4) and 0xF)

    private fun distance(a: Int, b: Int): Long {
        var sum = 0L
        for (shift in intArrayOf(0, 8, 16, 24)) {
            val d = ((a ushr shift) and 0xFF) - ((b ushr shift) and 0xFF)
            sum += (d * d).toLong()
        }
        return sum
    }

    // ---------------- 版面（protobuf） ----------------

    /** 5 個主題，每個主題一個左上角 (0,0) 的靜態圖片元件。 */
    fun buildLayout(imageIndex: Int): ByteArray {
        val layout = Proto()
        for (theme in 0 until THEME_COUNT) {
            val body = Proto()
                .varint(1, 0)
                .varint(2, 0) // 非 AOD
                .varint(3, 0)
                .bytes(4, Proto().varint(1, 0).varint(2, 0).build())
                .varint(5, 0)
                .varint(6, imageIndex.toLong())
                .bytes(7, Proto().varint(1, 0).varint(2, 0).varint(3, 0).varint(4, 0).build())
                .build()

            val record = Proto()
                .varint(1, 0) // 每個主題內的元件流水號
                .varint(2, 1) // kind 1 = 靜態圖片
                .bytes(4, body) // kind 1 的內容放在 field 4
                .build()

            val screen = Proto()
                .varint(1, theme.toLong())
                .varint(2, 0)
                .varint(3, 0)
                .bytes(5, record)
                .build()

            layout.bytes(2, screen)
        }
        return layout.build()
    }

    // ---------------- resource.bin（wfxm） ----------------

    fun buildResource(
        watchfaceId: Long,
        layout: ByteArray,
        images: Map<Int, EncodedImage>
    ): ByteArray {
        val maxIndex = images.keys.maxOrNull() ?: 0
        val table = ByteArray((maxIndex + 1) * 16)
        val data = ByteArrayOutputStream()

        var offset = 64L + layout.size + table.size
        for (index in 0..maxIndex) {
            val base = index * 16
            putU16(table, base + 12, EMPTY_RECORD_FLAG)
            val image = images[index] ?: continue
            if (image.data.isEmpty()) continue

            putU32(table, base, offset)
            putU32(table, base + 4, image.data.size.toLong())
            putU16(table, base + 8, image.width)
            putU16(table, base + 10, image.height)
            putU16(table, base + 12, IMAGE_RECORD_FLAG)
            data.write(image.data)
            offset += image.data.size
        }
        val imageData = data.toByteArray()

        val header = WFXM_TEMPLATE.copyOf()
        header[39] = (header[39].toInt() or 0x02).toByte()
        val idAscii = watchfaceId.toString().toByteArray(Charsets.US_ASCII)
        java.util.Arrays.fill(header, 8, 8 + 15, 0)
        System.arraycopy(idAscii, 0, header, 8, minOf(15, idAscii.size))
        putU32(header, 40, layout.size.toLong())
        putU32(header, 44, table.size.toLong())
        putU32(header, 48, imageData.size.toLong())

        return header + layout + table + imageData
    }

    // ---------------- .face（lqsw） ----------------

    fun buildLqsw(watchfaceId: Long, name: String, resource: ByteArray): ByteArray {
        val items = mutableListOf<Pair<String, ByteArray>>()
        LANG_NAMES.forEachIndexed { i, lang ->
            items += String.format(java.util.Locale.ROOT, ".//entry_%02d_%s.bin", i, lang) to
                buildNameEntry(name, i)
        }
        items += ".//resource.bin" to resource

        val headerSize = 36
        val indexSize = items.size * 44
        val index = ByteArray(indexSize)
        val body = ByteArrayOutputStream()
        var offset = (headerSize + indexSize).toLong()

        items.forEachIndexed { i, (itemName, bytes) ->
            val nameBytes = itemName.toByteArray(Charsets.US_ASCII)
            require(nameBytes.size <= 31) { "項目名稱過長：$itemName" }
            val base = i * 44
            System.arraycopy(nameBytes, 0, index, base, nameBytes.size)
            putU32(index, base + 32, offset)
            putU32(index, base + 36, bytes.size.toLong())
            putU32(index, base + 40, crc32(bytes))
            body.write(bytes)
            offset += bytes.size
        }

        val header = ByteArray(headerSize)
        header[0] = 'l'.code.toByte()
        header[1] = 'q'.code.toByte()
        header[2] = 's'.code.toByte()
        header[3] = 'w'.code.toByte()
        putU32(header, 4, readU32(resource, 32))
        putU32(header, 8, watchfaceId)
        putU32(header, 12, offset - headerSize)
        putU32(header, 16, items.size.toLong())
        putU32(header, 20, crc32(header.copyOfRange(0, 20) + index))

        return header + index + body.toByteArray()
    }

    private fun buildNameEntry(name: String, langIndex: Int): ByteArray {
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        val len = nameBytes.size + 1
        val out = ByteArray(4 + 4 + 4 + 4 + 16 + 4 + 4 + len)
        putU32(out, 4, langIndex.toLong())
        putU32(out, 8, 8)
        putU32(out, 12, len.toLong())
        putU32(out, 32, 0)
        putU32(out, 36, len.toLong())
        System.arraycopy(nameBytes, 0, out, 40, nameBytes.size)
        putU32(out, 0, crc32(out.copyOfRange(4, out.size)))
        return out
    }

    // ---------------- 工具 ----------------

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

    fun crc32(data: ByteArray): Long = CRC32().apply { update(data) }.value

    private fun putU16(buf: ByteArray, at: Int, value: Int) {
        buf[at] = (value and 0xFF).toByte()
        buf[at + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putU32(buf: ByteArray, at: Int, value: Long) {
        buf[at] = (value and 0xFF).toByte()
        buf[at + 1] = ((value ushr 8) and 0xFF).toByte()
        buf[at + 2] = ((value ushr 16) and 0xFF).toByte()
        buf[at + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readU32(buf: ByteArray, at: Int): Long =
        (buf[at].toLong() and 0xFF) or
            ((buf[at + 1].toLong() and 0xFF) shl 8) or
            ((buf[at + 2].toLong() and 0xFF) shl 16) or
            ((buf[at + 3].toLong() and 0xFF) shl 24)

    private fun hex(s: String): ByteArray =
        s.trim().split(" ").map { it.toInt(16).toByte() }.toByteArray()
}
