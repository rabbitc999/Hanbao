package com.rabbitc.hanbao.core.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

// ---- 密钥容器 ----
/**
 * 语音服务 API Key 的本地加密存储。
 *
 * 密钥本体只存在 Android Keystore 里且不可导出，SharedPreferences 仅保存
 * AES-GCM 加密后的密文与 IV；因此 Key 不会出现在源码、日志、自动备份或明文配置里。
 * 在线 ASR 与在线 TTS 共用这一份 Key，避免用户填两遍。
 */
object VoiceSecrets {

    private const val KEYSTORE_TYPE = "AndroidKeyStore"
    private const val ALIAS = "companion_voice_api_key"
    private const val PREFS = "voice_secrets"
    private const val KEY_CIPHER = "deepseek_key"
    private const val GCM_TAG_BITS = 128
    private const val IV_BYTES = 12

    /**
     * 是否已有可用的语音服务 Key。
     * @param context 上下文
     */
    fun hasKey(context: Context): Boolean = read(context).isNotBlank()

    /**
     * 读取明文 Key；没有配置或解密失败时返回空串，绝不把异常文本当 Key 返回。
     * @param context 上下文
     */
    fun read(context: Context): String {
        val packed = prefs(context).getString(KEY_CIPHER, null) ?: return ""
        return runCatching {
            val bytes = Base64.decode(packed, Base64.DEFAULT)
            if (bytes.size <= IV_BYTES) return ""
            val iv = bytes.copyOfRange(0, IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            String(cipher.doFinal(bytes, IV_BYTES, bytes.size - IV_BYTES), Charsets.UTF_8)
        }.getOrDefault("")
    }

    /**
     * 保存 Key；传入空串等同于清除，避免留下一份失效密文。
     * @param context 上下文
     * @param raw 用户输入的 Key
     */
    fun save(context: Context, raw: String) {
        val key = raw.trim()
        if (key.isEmpty()) {
            clear(context)
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(key.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + encrypted.size).also {
            System.arraycopy(iv, 0, it, 0, iv.size)
            System.arraycopy(encrypted, 0, it, iv.size, encrypted.size)
        }
        prefs(context).edit().putString(KEY_CIPHER, Base64.encodeToString(packed, Base64.DEFAULT)).apply()
    }

    /**
     * 清除密文与 Keystore 条目，让旧设备凭据彻底失效。
     * @param context 上下文
     */
    fun clear(context: Context) {
        prefs(context).edit().remove(KEY_CIPHER).apply()
        runCatching { keyStore().deleteEntry(ALIAS) }
    }

    // ---- Keystore 与偏好 ----
    /** 取语音凭据专用的 SharedPreferences。 */
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 加载 AndroidKeyStore 实例。 */
    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_TYPE).also { it.load(null) }

    /** 取已有密钥，不存在时当场生成；Keystore 不可用时抛出由调用方兜底。 */
    private fun secretKey(): SecretKey {
        val store = keyStore()
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_TYPE)
        val spec = KeyGenParameterSpec.Builder(
            ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }
}
