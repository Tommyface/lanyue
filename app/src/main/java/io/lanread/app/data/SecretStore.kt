package io.lanread.app.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * v0.4.65：敏感字符串（WebDAV 密码）本地加密存储。
 *
 * 旧实现直接把密码明文写进 SharedPreferences，root 设备或 adb backup 可直接读走。
 * 这里用 Android Keystore 里的 AES-256-GCM 密钥加密，密文以 `enc:v1:` 前缀落盘；
 * Keystore 不可用（单元测试 / 极少数定制 ROM）时降级为明文，保证功能不中断，
 * 迁移逻辑在原字段上就地完成：读到旧明文照常可用，下次保存时自动变成密文。
 */
object SecretStore {

    private const val KEY_ALIAS = "lanread_secret_v1"
    private const val PREFIX = "enc:v1:"
    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val GCM_TAG_BITS = 128

    fun encrypt(context: Context, plain: String?): String? {
        if (plain.isNullOrEmpty()) return plain
        if (plain.startsWith(PREFIX)) return plain
        return runCatching { PREFIX + Base64.encodeToString(aes(true, plain.toByteArray()), Base64.NO_WRAP) }
            .getOrElse { plain }
    }

    fun decrypt(context: Context, stored: String?): String? {
        if (stored.isNullOrEmpty()) return stored
        if (!stored.startsWith(PREFIX)) return stored // 旧明文，兼容读
        val payload = stored.removePrefix(PREFIX)
        return runCatching {
            String(aes(false, Base64.decode(payload, Base64.NO_WRAP)), Charsets.UTF_8)
        }.getOrElse { "" }
    }

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    /** 密文格式：12 字节 IV + GCM 密文（含 tag） */
    private fun aes(encrypt: Boolean, input: ByteArray): ByteArray {
        val key = secretKey()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        return if (encrypt) {
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            iv + cipher.doFinal(input)
        } else {
            require(input.size > 12) { "密文长度异常" }
            val iv = input.copyOfRange(0, 12)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.doFinal(input, 12, input.size - 12)
        }
    }
}
