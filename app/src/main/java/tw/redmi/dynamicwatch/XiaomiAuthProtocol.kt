
package tw.redmi.dynamicwatch

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Arrays
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class XiaomiAuthenticationException(message: String) : IOException(message)

internal class XiaomiAuthProtocol(
    authKey: ByteArray,
    private val phoneName: String,
    private val apiLevel: Int,
    private val language: String
) {
    private val secretKey = authKey.copyOf()
    private var sessionKeys: SessionKeys? = null

    private data class SessionKeys(
        val decryptionKey: ByteArray,
        val encryptionKey: ByteArray,
        val decryptionNonce: ByteArray,
        val encryptionNonce: ByteArray
    ) {
        fun clear() {
            decryptionKey.fill(0)
            encryptionKey.fill(0)
            decryptionNonce.fill(0)
            encryptionNonce.fill(0)
        }
    }

    init {
        require(secretKey.size == 16) {
            "Auth Key 必須是 16 bytes。"
        }
    }

    fun createPhoneNonce(): ByteArray {
        return ByteArray(16).also {
            SecureRandom().nextBytes(it)
        }
    }

    fun buildPhoneNonceCommand(phoneNonce: ByteArray): ByteArray {
        require(phoneNonce.size == 16)
        return XiaomiProtoCodec.buildPhoneNonceCommand(phoneNonce)
    }

    fun isWatchNonceReply(command: ByteArray): Boolean {
        return try {
            val parsed = XiaomiProtoCodec.parseCommand(command)
            parsed.type == 1 &&
                parsed.subtype == 26 &&
                parsed.watchNonce?.size == 16 &&
                parsed.watchHmac?.size == 32
        } catch (_: Exception) {
            false
        }
    }

    fun buildAuthConfirmation(
        phoneNonce: ByteArray,
        watchNonceCommand: ByteArray
    ): ByteArray {
        val response = XiaomiProtoCodec.parseCommand(watchNonceCommand)

        if (response.type != 1 || response.subtype != 26) {
            throw XiaomiAuthenticationException(
                "手錶回覆的認證封包類型不正確。"
            )
        }

        val watchNonce = response.watchNonce
            ?: throw XiaomiAuthenticationException(
                "手錶沒有提供 Watch Nonce。"
            )

        val watchHmac = response.watchHmac
            ?: throw XiaomiAuthenticationException(
                "手錶沒有提供 HMAC。"
            )

        if (
            phoneNonce.size != 16 ||
            watchNonce.size != 16 ||
            watchHmac.size != 32
        ) {
            throw XiaomiAuthenticationException(
                "認證資料長度不正確。"
            )
        }

        val derived = deriveSessionKeys(
            secretKey,
            phoneNonce,
            watchNonce
        )

        val expectedHmac = hmacSha256(
            derived.decryptionKey,
            concatenate(watchNonce, phoneNonce)
        )

        if (!MessageDigest.isEqual(expectedHmac, watchHmac)) {
            derived.clear()
            throw XiaomiAuthenticationException(
                "Watch HMAC 驗證失敗。Auth Key 不正確，或手錶不相容。"
            )
        }

        sessionKeys?.clear()
        sessionKeys = derived

        val encryptedNonces = hmacSha256(
            derived.encryptionKey,
            concatenate(phoneNonce, watchNonce)
        )

        val encryptedDeviceInfo = encryptAesCcm(
            derived.encryptionKey,
            derived.encryptionNonce,
            0,
            buildDeviceInfo()
        )

        return XiaomiProtoCodec.buildAuthConfirmCommand(
            encryptedNonces,
            encryptedDeviceInfo
        )
    }

    fun isAuthSuccessReply(command: ByteArray): Boolean {
        return try {
            val parsed = XiaomiProtoCodec.parseCommand(command)

            // CMD_AUTH (27) 本身就是認證完成回覆。
            // 另外也接受 Auth.Status = 1 的成功狀態。
            parsed.type == 1 &&
                (parsed.subtype == 27 || parsed.authStatus == 1L)
        } catch (_: Exception) {
            false
        }
    }

    fun isAuthFailureReply(command: ByteArray): Boolean {
        return try {
            val parsed = XiaomiProtoCodec.parseCommand(command)

            parsed.type == 1 &&
                parsed.subtype != 27 &&
                parsed.authStatus == 0L
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 給藍牙記錄解析用：由 Auth Key 與記錄中的兩個 nonce 算出雙向金鑰，
     * 並用手錶的 HMAC 驗證金鑰是否正確。
     * 回傳 (手錶→手機 金鑰, 手機→手錶 金鑰)；HMAC 不符回傳 null。
     */
    internal fun deriveCaptureKeys(
        phoneNonce: ByteArray,
        watchNonce: ByteArray,
        watchHmac: ByteArray?
    ): Pair<ByteArray, ByteArray>? {
        val derived = deriveSessionKeys(secretKey, phoneNonce, watchNonce)
        if (watchHmac != null) {
            val expected = hmacSha256(
                derived.decryptionKey,
                concatenate(watchNonce, phoneNonce)
            )
            if (!MessageDigest.isEqual(expected, watchHmac)) {
                derived.clear()
                return null
            }
        }
        val result = derived.decryptionKey.copyOf() to derived.encryptionKey.copyOf()
        derived.clear()
        return result
    }

    internal fun ctrWithKey(key: ByteArray, data: ByteArray): ByteArray =
        aesCtrCrypt(key, data)

    fun decryptV2Message(ciphertext: ByteArray): ByteArray {
        val keys = sessionKeys
            ?: throw IOException("尚未建立 V2 加密金鑰。")

        return aesCtrCrypt(keys.decryptionKey, ciphertext)
    }

    fun encryptV2Message(plaintext: ByteArray): ByteArray {
        val keys = sessionKeys
            ?: throw IOException("尚未建立 V2 加密金鑰。")

        return aesCtrCrypt(keys.encryptionKey, plaintext)
    }

    fun clear() {
        secretKey.fill(0)
        sessionKeys?.clear()
        sessionKeys = null
    }

    private fun buildDeviceInfo(): ByteArray {
        val region = language
            .take(2)
            .uppercase(Locale.ROOT)
            .ifBlank { "EN" }

        return ProtoWriter()
            .uint32(1, 0)
            .fixed32(
                2,
                java.lang.Float.floatToIntBits(apiLevel.toFloat())
            )
            .string(3, phoneName)
            .uint32(4, 224)
            .string(5, region)
            .build()
    }

    private fun deriveSessionKeys(
        secret: ByteArray,
        phoneNonce: ByteArray,
        watchNonce: ByteArray
    ): SessionKeys {
        val salt = concatenate(phoneNonce, watchNonce)
        val pseudoRandomKey = hmacSha256(salt, secret)
        val info = "miwear-auth".toByteArray(Charsets.UTF_8)

        val firstBlock = hmacSha256(
            pseudoRandomKey,
            concatenate(info, byteArrayOf(1))
        )

        val secondBlock = hmacSha256(
            pseudoRandomKey,
            concatenate(firstBlock, info, byteArrayOf(2))
        )

        val material = concatenate(firstBlock, secondBlock)

        val result = SessionKeys(
            decryptionKey = material.copyOfRange(0, 16),
            encryptionKey = material.copyOfRange(16, 32),
            decryptionNonce = material.copyOfRange(32, 36),
            encryptionNonce = material.copyOfRange(36, 40)
        )

        Arrays.fill(pseudoRandomKey, 0)
        Arrays.fill(material, 0)

        return result
    }

    private fun encryptAesCcm(
        key: ByteArray,
        nonce4: ByteArray,
        counter: Int,
        plaintext: ByteArray
    ): ByteArray {
        val nonce = ByteBuffer.allocate(12)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(nonce4)
            .putInt(0)
            .putInt(counter)
            .array()

        try {
            val cipher = CCMBlockCipher.newInstance(
                AESEngine.newInstance()
            )

            cipher.init(
                true,
                AEADParameters(
                    KeyParameter(key),
                    32,
                    nonce,
                    null
                )
            )

            val output = ByteArray(cipher.getOutputSize(plaintext.size))

            var written = cipher.processBytes(
                plaintext,
                0,
                plaintext.size,
                output,
                0
            )

            written += cipher.doFinal(output, written)
            return output.copyOf(written)
        } catch (e: Exception) {
            throw IOException(
                "AES-CCM 裝置資訊加密失敗：${e.message}",
                e
            )
        }
    }

    private fun aesCtrCrypt(
        key: ByteArray,
        data: ByteArray
    ): ByteArray {
        try {
            val cipher = Cipher.getInstance("AES/CTR/NoPadding")
            cipher.init(
                Cipher.ENCRYPT_MODE,
                SecretKeySpec(key, "AES"),
                IvParameterSpec(key)
            )
            return cipher.doFinal(data)
        } catch (e: Exception) {
            throw IOException(
                "AES-CTR 加解密失敗：${e.message}",
                e
            )
        }
    }

    private fun hmacSha256(
        key: ByteArray,
        data: ByteArray
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun concatenate(vararg arrays: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        arrays.forEach { output.write(it) }
        return output.toByteArray()
    }
}

private object XiaomiProtoCodec {
    data class ParsedCommand(
        val type: Int,
        val subtype: Int?,
        val authStatus: Long?,
        val watchNonce: ByteArray?,
        val watchHmac: ByteArray?
    )

    fun buildPhoneNonceCommand(nonce: ByteArray): ByteArray {
        val phoneNonce = ProtoWriter()
            .bytes(1, nonce)
            .build()

        val auth = ProtoWriter()
            .bytes(30, phoneNonce)
            .build()

        return ProtoWriter()
            .uint32(1, 1)
            .uint32(2, 26)
            .bytes(3, auth)
            .build()
    }

    fun buildAuthConfirmCommand(
        encryptedNonces: ByteArray,
        encryptedDeviceInfo: ByteArray
    ): ByteArray {
        val authStep3 = ProtoWriter()
            .bytes(1, encryptedNonces)
            .bytes(2, encryptedDeviceInfo)
            .build()

        val auth = ProtoWriter()
            .bytes(32, authStep3)
            .build()

        return ProtoWriter()
            .uint32(1, 1)
            .uint32(2, 27)
            .bytes(3, auth)
            .build()
    }

    fun parseCommand(data: ByteArray): ParsedCommand {
        val fields = parseFields(data)

        val type = fields.firstOrNull {
            it.number == 1 && it.wireType == 0
        }?.varint?.toInt()
            ?: throw IOException("Protobuf Command 缺少 Type。")

        val subtype = fields.firstOrNull {
            it.number == 2 && it.wireType == 0
        }?.varint?.toInt()

        val authBytes = fields.firstOrNull {
            it.number == 3 && it.wireType == 2
        }?.bytes

        if (authBytes == null) {
            return ParsedCommand(
                type = type,
                subtype = subtype,
                authStatus = null,
                watchNonce = null,
                watchHmac = null
            )
        }

        val authFields = parseFields(authBytes)

        val authStatus = authFields.firstOrNull {
            it.number == 8 && it.wireType == 0
        }?.varint

        val watchNonceMessage = authFields.firstOrNull {
            it.number == 31 && it.wireType == 2
        }?.bytes

        val watchNonceFields = watchNonceMessage
            ?.let { parseFields(it) }
            ?: emptyList()

        val watchNonce = watchNonceFields.firstOrNull {
            it.number == 1 && it.wireType == 2
        }?.bytes

        val watchHmac = watchNonceFields.firstOrNull {
            it.number == 2 && it.wireType == 2
        }?.bytes

        return ParsedCommand(
            type = type,
            subtype = subtype,
            authStatus = authStatus,
            watchNonce = watchNonce,
            watchHmac = watchHmac
        )
    }

    private data class ProtoField(
        val number: Int,
        val wireType: Int,
        val varint: Long? = null,
        val bytes: ByteArray? = null
    )

    private fun parseFields(data: ByteArray): List<ProtoField> {
        val result = mutableListOf<ProtoField>()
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

                if ((b and 0x80) == 0) {
                    return value
                }

                shift += 7
            }

            throw IOException("Protobuf Varint 過長。")
        }

        while (offset < data.size) {
            val tag = readVarint().toInt()
            val number = tag ushr 3
            val wireType = tag and 0x07

            if (number <= 0) {
                throw IOException("Protobuf Field Number 無效。")
            }

            when (wireType) {
                0 -> {
                    result.add(
                        ProtoField(
                            number,
                            wireType,
                            varint = readVarint()
                        )
                    )
                }

                1 -> {
                    if (data.size - offset < 8) {
                        throw IOException("Protobuf Fixed64 不完整。")
                    }
                    offset += 8
                    result.add(ProtoField(number, wireType))
                }

                2 -> {
                    val length = readVarint()

                    if (length < 0 || length > data.size - offset) {
                        throw IOException("Protobuf Bytes 長度錯誤。")
                    }

                    val value = data.copyOfRange(
                        offset,
                        offset + length.toInt()
                    )

                    offset += length.toInt()
                    result.add(
                        ProtoField(
                            number,
                            wireType,
                            bytes = value
                        )
                    )
                }

                5 -> {
                    if (data.size - offset < 4) {
                        throw IOException("Protobuf Fixed32 不完整。")
                    }
                    offset += 4
                    result.add(ProtoField(number, wireType))
                }

                else -> {
                    throw IOException(
                        "不支援的 Protobuf Wire Type：$wireType"
                    )
                }
            }
        }

        return result
    }
}

private class ProtoWriter {
    private val output = ByteArrayOutputStream()

    fun uint32(field: Int, value: Long): ProtoWriter {
        writeVarint(((field shl 3) or 0).toLong())
        writeVarint(value)
        return this
    }

    fun bytes(field: Int, value: ByteArray): ProtoWriter {
        writeVarint(((field shl 3) or 2).toLong())
        writeVarint(value.size.toLong())
        output.write(value)
        return this
    }

    fun string(field: Int, value: String): ProtoWriter {
        return bytes(field, value.toByteArray(Charsets.UTF_8))
    }

    fun fixed32(field: Int, value: Int): ProtoWriter {
        writeVarint(((field shl 3) or 5).toLong())
        output.write(value and 0xFF)
        output.write((value ushr 8) and 0xFF)
        output.write((value ushr 16) and 0xFF)
        output.write((value ushr 24) and 0xFF)
        return this
    }

    fun build(): ByteArray = output.toByteArray()

    private fun writeVarint(value: Long) {
        var remaining = value

        while ((remaining and -128L) != 0L) {
            output.write((remaining.toInt() and 0x7F) or 0x80)
            remaining = remaining ushr 7
        }

        output.write(remaining.toInt())
    }
}
