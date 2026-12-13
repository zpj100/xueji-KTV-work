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
 *
 * 2026-12-13：内置一组加密密钥（密文常量，非明文）。[load] 优先读用户手填的本地配置，
 * 未配置时才解密内置密钥。注意：任何内置密钥随 APK 分发理论上都可被逆向提取，
 * 仅用于降低明文泄露风险，切勿视为安全凭据。
 */
internal object BaiduAsrConfig {
    private const val FILE = "baidu-asr.cfg"
    private const val PASSPHRASE = "xueji.ktv.baidu.asr.v1"

    // 内置密钥密文（AES-128/CBC/PKCS5Padding，与 key()/解密逻辑完全一致）。
    // 明文不出现在源码；如需更换，用同短语重新加密后替换这两个常量。
    private const val BUILTIN_IV = "U5qRz8MYAI3BtvOuhiI5ng=="
    private const val BUILTIN_DATA = "gJ+XrpxHxOa1oXatDPc2uz5R7fO9UL/XlkHP3rhk2FMivfsbSIrx7q6styQfCXbAnIZaRI8iBKRBx125OUiV8yHRnj3EBeAoUxRalG9AC3+PkJu3a+ATRXt2Bhq6HqwfMf/5n+mMXrZYkLbdRXkYZg=="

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

    private fun decrypt(iv: String, data: String): Credentials? = runCatching {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, key(), IvParameterSpec(Base64.decode(iv, Base64.NO_WRAP)))
        val json = JSONObject(String(cipher.doFinal(Base64.decode(data, Base64.NO_WRAP)), Charsets.UTF_8))
        Credentials(
            json.optString("appId"),
            json.optString("apiKey"),
            json.optString("secretKey"),
        ).takeIf { it.complete() }
    }.getOrNull()

    /** 是否正在使用用户手填的本地密钥（设置页用于区分「内置 / 自定义」）。 */
    fun isCustom(context: Context): Boolean {
        val raw = AtomicFileCompat.readText(file(context)) ?: return false
        return runCatching {
            val wrapper = JSONObject(raw)
            wrapper.optInt("v", -1) == 1 &&
                decrypt(wrapper.getString("iv"), wrapper.getString("d"))?.complete() == true
        }.getOrDefault(false)
    }

    /** 优先读用户手填的本地配置，未配置时回退到内置密钥。 */
    fun load(context: Context): Credentials? {
        val custom = AtomicFileCompat.readText(file(context))?.let { raw ->
            runCatching {
                val wrapper = JSONObject(raw)
                if (wrapper.optInt("v", -1) != 1) null
                else decrypt(wrapper.getString("iv"), wrapper.getString("d"))
            }.getOrNull()
        }
        return custom ?: decrypt(BUILTIN_IV, BUILTIN_DATA)
    }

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
