package com.local.ktv

import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * 百度短语音识别 REST 客户端（HttpURLConnection 直连，不依赖任何 SDK / 原生库，Android 4.4 可用）。
 *
 * 流程：
 *  1) 用 apiKey + secretKey 调 oauth/2.0/token 换 access_token（内存缓存，过期前复用）；
 *  2) 将 16k/16bit/mono 的 PCM 以 Base64 POST 到 vop.baidu.com/server_api（dev_pid=1537 普通话）；
 *  3) 解析 result 数组，返回合并后的识别文本。
 */
internal object BaiduAsrClient {
    private const val TAG = "BaiduAsrClient"
    private const val TOKEN_URL = "https://aip.baidubce.com/oauth/2.0/token"
    // 2026-12：老接口 server_api(1537) 对部分应用返回 3302 无权限；增强版 pro_api(80001) 实测可用。
    private const val ASR_URL = "https://vop.baidu.com/pro_api"
    private const val DEV_PID = 80001 // 增强版普通话（自带标点），点歌场景再由 VoiceCommander 清洗
    private const val CUID_PREFIX = "xueji-ktv-"

    @Volatile private var cachedToken: String? = null
    @Volatile private var tokenExpireAt = 0L

    /**
     * 真发一次识别请求校验密钥与接口权限（用于配置页「测试」按钮）。
     * 只换 token 无法发现 3302（应用未开通对应接口），必须用一段真实 PCM 打到识别接口。
     * 返回识别到的文本（静音通常为空或「我不知道。」），异常即代表不可用。
     */
    fun verify(cred: BaiduAsrConfig.Credentials): String {
        require(cred.complete()) { "请填写完整的 AppID / API Key / Secret Key" }
        val token = fetchToken(cred.apiKey, cred.secretKey)
        if (token.isEmpty()) throw IOException("密钥无效或网络不可用")
        return recognize(ByteArray(3200), cred, token) // 0.1s 静音探测，足以触发接口权限校验
    }

    /** 识别指定 token（供 verify 复用，避免重复换 token）。 */
    private fun recognize(pcm: ByteArray, cred: BaiduAsrConfig.Credentials, token: String): String {
        if (pcm.isEmpty()) return ""
        val body = JSONObject()
            .put("format", "pcm")
            .put("rate", 16000)
            .put("channel", 1)
            .put("cuid", CUID_PREFIX + android.os.Build.MODEL.hashCode().toString().replace("-", ""))
            .put("token", token)
            .put("dev_pid", DEV_PID)
            .put("len", pcm.size)
            .put("speech", Base64.encodeToString(pcm, Base64.NO_WRAP))
            .toString()
            .toByteArray(Charsets.UTF_8)
        val conn = open(ASR_URL)
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 12_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) throw IOException("语音识别服务 HTTP $code ${text.take(120)}")
            val json = JSONObject(text)
            val err = json.optInt("err_no", -1)
            if (err != 0) {
                if (err == 110 || err == 111 || err == 6 || err == 3301 || err == 3302 || err == 32768) {
                    invalidateToken()
                }
                val hint = if (err == 3302 || err == 6) "（请在百度控制台为该应用开通「短语音识别增强版」接口）" else ""
                throw IOException("识别失败($err)：${json.optString("err_msg").take(80)}$hint")
            }
            val result = json.optJSONArray("result") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until result.length()) sb.append(result.optString(i))
            return sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    /** 识别一段 PCM（16k/16bit/mono），抛出可读异常。 */
    fun recognize(pcm: ByteArray, cred: BaiduAsrConfig.Credentials): String {
        if (pcm.isEmpty()) return ""
        return recognize(pcm, cred, token(cred))
    }

    private fun token(cred: BaiduAsrConfig.Credentials): String {
        val now = System.currentTimeMillis()
        cachedToken?.let { if (now < tokenExpireAt - 60_000L) return it }
        val value = fetchToken(cred.apiKey, cred.secretKey)
        if (value.isEmpty()) throw IOException("百度鉴权失败，请检查 API Key / Secret Key")
        return value
    }

    private fun fetchToken(apiKey: String, secretKey: String): String = try {
        val url = "$TOKEN_URL?grant_type=client_credentials" +
            "&client_id=${encode(apiKey)}&client_secret=${encode(secretKey)}"
        val conn = open(url)
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = 12_000
            conn.readTimeout = 15_000
            val code = conn.responseCode
            val text = readBody(conn)
            if (code !in 200..299) throw IOException("百度鉴权 HTTP $code ${text.take(120)}")
            val json = JSONObject(text)
            val value = json.optString("access_token", "")
            if (value.isNotEmpty()) {
                val seconds = json.optLong("expires_in", 2_592_000L)
                cachedToken = value
                tokenExpireAt = System.currentTimeMillis() + seconds.coerceIn(60L, 2_592_000L) * 1000L
            } else {
                android.util.Log.w(TAG, "获取 token 失败：${json.optString("error_description").take(120)}")
            }
            value
        } finally {
            conn.disconnect()
        }
    } catch (e: IOException) {
        throw e
    } catch (t: Throwable) {
        throw IOException("无法连接百度语音服务：${t.message ?: t.javaClass.simpleName}")
    }

    private fun invalidateToken() {
        cachedToken = null
        tokenExpireAt = 0L
    }

    private fun encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

    private fun readBody(conn: HttpURLConnection): String {
        val stream: InputStream = try {
            conn.inputStream
        } catch (_: Throwable) {
            conn.errorStream ?: return ""
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        stream.close()
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        // 关键：Android 4.4 (API 19) 的 HttpsURLConnection 默认未启用 TLSv1.2，
        // 而百度 API 要求 TLSv1.2，直接连会握手失败。注入兼容工厂。
        if (conn is HttpsURLConnection && Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            try {
                val context = SSLContext.getInstance("TLSv1.2")
                context.init(null, null, null)
                conn.sslSocketFactory = Tls12Factory(context.socketFactory)
                conn.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, session ->
                    session.peerHost == host || host.equals("aip.baidubce.com", true) ||
                        host.equals("vop.baidu.com", true)
                }
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "TLSv1.2 注入失败：${t.message}")
            }
        }
        return conn
    }

    /** 包装 SSLSocketFactory，在 4.x 上强制启用 TLSv1.1/1.2。 */
    private class Tls12Factory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun enable(socket: java.net.Socket): java.net.Socket {
            if (socket is SSLSocket) {
                runCatching {
                    socket.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.1", "TLSv1")
                }
            }
            return socket
        }

        override fun createSocket(s: java.net.Socket?, host: String?, port: Int, autoClose: Boolean) =
            enable(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int) = enable(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int) =
            enable(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress?, port: Int) = enable(delegate.createSocket(host, port))
        override fun createSocket(
            host: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int,
        ) = enable(delegate.createSocket(host, port, localAddress, localPort))
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    }
}
