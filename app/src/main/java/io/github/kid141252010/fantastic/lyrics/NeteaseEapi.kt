package io.github.kid141252010.fantastic.lyrics

import io.github.kid141252010.fantastic.data.inflateNeteasePayload
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** 歌词请求与响应的字节编解码；会话由请求方管理。 */
internal object NeteaseEapi {
    private const val KEY = "e82ckenh8dichen8"
    private const val MAGIC = "36cd479b6b5"
    const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024

    fun encrypt(path: String, body: String): String {
        val digest = MessageDigest.getInstance("MD5")
            .digest("nobody${path}use${body}md5forencrypt".toByteArray(Charsets.UTF_8))
            .hex()
        val plain = "$path-$MAGIC-$body-$MAGIC-$digest"
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES"))
        return cipher.doFinal(plain.toByteArray(Charsets.UTF_8)).hex(uppercase = true)
    }

    /** 响应体解密；解密后若为 gzip 则再解压。 */
    fun decrypt(bytes: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(KEY.toByteArray(Charsets.UTF_8), "AES"))
        val decoded = try {
            cipher.doFinal(bytes)
        } catch (error: GeneralSecurityException) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Decode, "响应解密失败")
        }
        return decoded.inflateNeteasePayload(MAX_RESPONSE_BYTES) {
            throw DirectLyricFailure("ncm", "call", DirectLyricFailure.Kind.Oversize, "解密结果超过大小上限")
        }
    }

    private fun ByteArray.hex(uppercase: Boolean = false): String {
        val alphabet = if (uppercase) "0123456789ABCDEF" else "0123456789abcdef"
        val output = CharArray(size * 2)
        for (index in indices) {
            val value = this[index].toInt() and 0xff
            output[index * 2] = alphabet[value ushr 4]
            output[index * 2 + 1] = alphabet[value and 15]
        }
        return output.concatToString()
    }
}
