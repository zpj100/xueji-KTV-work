package com.local.ktv

import android.content.Context
import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 百度语音识别密钥的本地加密存储（Android 4.4+ 均可用）。
 *
 * - AES-128/CBC/PKCS5Padding，密钥由应用内固定短语派生，IV 每次随机并随密文存储；
 * - 存于应用私有目录（5.0+ 用 noBackupFilesDir 避免被云备份带走的旧 bug 机型）；
 * - 属于应用级加密（避免明文泄露），非硬件级 Keystore 保护；密钥不上传、不入库。
 */
internal object BaiduAsrConfig {
    private const val FILE = "baidu-asr.cfg"
    private const val PASSPHRASE = "xueji.ktv.baidu.asr.v1"

    data class Credentials(val appId: String, val apiKey: String, val secretKey: String) {
        fun complete(): Boolean = appId.isNotBlank() && apiKey.isNotBlank() && secretKey.isNotBlank()
    }

    private fun file(context: Context): File = File(
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) context.noBackupFilesDir else context.filesDir,
        FILE,
    )

    private fun key(): SecretKeySpec {
        val digest = MessageDigest.getInstance("SHA-256").digest(PASSPHRASE.toByteArray(Charsets.UTF_8))
        return SecretKeySpec(digest.copyOf(16), "AES")
    }

    fun load(context: Context): Credentials? = runCatching {
        val raw = AtomicFileCompat.readText(file(context)) ?: return null
        val wrapper = JSONObject(raw)
        if (wrapper.optInt("v", -1) != 1) return null
        val iv = Base64.decode(wrapper.getString("iv"), Base64.NO_WRAP)
        val data = Base64.decode(wrapper.getString("d"), Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, key(), IvParameterSpec(iv))
        val json = JSONObject(String(cipher.doFinal(data), Charsets.UTF_8))
        Credentials(
            json.optString("appId"),
            json.optString("apiKey"),
            json.optString("secretKey"),
        ).takeIf { it.complete() }
    }.getOrNull()

    fun save(context: Context, value: Credentials) {
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, key(), IvParameterSpec(iv))
        val sealed = cipher.doFinal(
            JSONObject()
                .put("appId", value.appId.trim())
                .put("apiKey", value.apiKey.trim())
                .put("secretKey", value.secretKey.trim())
                .toString().toByteArray(Charsets.UTF_8),
        )
        val record = JSONObject()
            .put("v", 1)
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("d", Base64.encodeToString(sealed, Base64.NO_WRAP))
        AtomicFileCompat.writeText(file(context), record.toString())
    }

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }

    fun isConfigured(context: Context): Boolean = load(context) != null
}
