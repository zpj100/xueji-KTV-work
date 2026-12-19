package com.local.ktv

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import android.os.Build
import java.util.regex.Pattern

object LiveCatalog {
    private const val UA = "Mozilla/5.0 (Linux; Android 4.4) MaidongKTV/2.1.1"
    private const val KEEP = 3
    /** 播放失败时最多从其他开源源补试的地址条数（用户选定 8）。 */
    const val CROSS_LIMIT = 8
    /** 跨源索引有效期：12 小时内不重复重拉。 */
    private const val INDEX_TTL = 12 * 60 * 60 * 1000L
    /** 在线源清单：托管在本仓库，后期源失效只需更新仓库 JSON，无需发版。 */
    private const val MANIFEST_URL = "https://gitee.com/zpj100/xueji-KTV-work/raw/main/live_sources.json"
    private const val INDEX_FILE = "live_cross_index.json"
    private const val MANIFEST_FILE = "live_manifest.json"
    private const val TAG = "LiveCatalog"

    private val ATTR = Pattern.compile("([A-Za-z0-9\\-]+)=\"([^\"]*)\"")
    private val STRIP = Pattern.compile("（[^）]*）|\\([^)]*\\)|【[^】]*】|\\[[^]]*\\]")
    private val QUAL = Pattern.compile("1080p|720p|480p|4k|8k|fhd|uhd|hdr|超高清|超清|高清|蓝光|标清", Pattern.CASE_INSENSITIVE)
    private val KEEP_CHARS = Pattern.compile("[^a-z0-9\\u4e00-\\u9fa5]+")
    private val TAIWAN = Pattern.compile("[{(]台[)}]|·台|台·")

    /**
     * 内置源池（2026-12-19 实测可用，均已验证 HTTP 200 且能解析出频道）。
     * 已移除失效源：fanmingming 直连、jsdelivr 版 zbefine/YueChan、iptv-org raw。
     * 可用的 GitHub 源统一走 gh-proxy 镜像（4.4 机顶盒直连 raw.githubusercontent 常失败）。
     */
    private val BUILTIN_SOURCES: Array<Array<String>> = arrayOf(
        arrayOf("live-snap", "预过滤快照·即开", "asset://live/live_filtered.m3u"),
        arrayOf("live-vbsky", "开源·vbskycn(329)", "https://live.zbds.top/tv/iptv4.m3u"),
        arrayOf("live-vbsky-gh", "开源·vbskycn镜像(277)", "https://gh-proxy.com/https://raw.githubusercontent.com/vbskycn/iptv/master/tv/iptv4.m3u"),
        arrayOf("live-iptvorg-cn", "开源·iptv-org中国(164)", "https://iptv-org.github.io/iptv/countries/cn.m3u"),
        arrayOf("live-iptvorg-zho", "中文·iptv-org(238)", "https://iptv-org.github.io/iptv/languages/zho.m3u"),
        arrayOf("live-wwb", "开源·wwb521(140)", "https://gh-proxy.com/https://raw.githubusercontent.com/wwb521/live/main/tv.m3u"),
        arrayOf("live-zbefine", "开源·zbefine(1286)", "https://gh-proxy.com/https://raw.githubusercontent.com/zbefine/iptv/main/iptv.m3u"),
        arrayOf("live-aptv", "开源·aptv(122)", "https://gh-proxy.com/https://raw.githubusercontent.com/Kimentanm/aptv/master/m3u/iptv.m3u"),
        arrayOf("live-yuechan", "开源·YueChan(96)", "https://gh-proxy.com/https://raw.githubusercontent.com/YueChan/Live/main/IPTV.m3u"),
        arrayOf("live-fanmingming", "央视卫视·范明明(82)", "https://gh-proxy.com/https://raw.githubusercontent.com/fanmingming/live/main/tv/m3u/ipv6.m3u"),
        arrayOf("live-gather", "国内综合·YanG(123)", "https://gh-proxy.com/https://raw.githubusercontent.com/YanG-1989/m3u/main/Gather.m3u"),
    )

    /** 运行时源列表：优先用在线清单覆盖，失败则用内置。 */
    @Volatile private var sources: Array<Array<String>> = BUILTIN_SOURCES

    /**
     * 跨源频道索引：规范化频道名 -> 各源地址列表（本地已持久化）。
     * 只存内存，查询 O(1)；不阻塞播放，后台异步重建。
     */
    private val crossIndex = ConcurrentHashMap<String, MutableList<String>>()
    @Volatile private var indexLoadedAt = 0L

    fun payload(ctx: Context, sourceId: String?): JSONObject {
        var src = sources[0]
        val sid = sourceId?.trim().orEmpty().ifBlank { sources[0][0] }
        for (row in sources) if (row[0] == sid) src = row
        val parsed: List<JSONObject>
        val kind: String
        if (src[0] == "live-snap" || src[2].startsWith("asset://")) {
            parsed = readAssetChannels(ctx, "live/live_filtered.m3u") +
                readAssetChannels(ctx, "live/live_intl.m3u")
            kind = "snap"
        } else {
            parsed = parseM3u(httpGet(src[2]))
            kind = "remote"
        }
        val channels = onePerChannel(parsed)
        val sourceList = JSONArray()
        for (row in sources) {
            sourceList.put(JSONObject().put("id", row[0]).put("name", row[1]).put("url", row[2]))
        }
        val source = JSONObject().put("id", src[0]).put("name", src[1]).put("url", src[2])
        var alts = 0
        for (i in 0 until channels.length()) {
            val arr = channels.getJSONObject(i).optJSONArray("alts")
            if (arr != null && arr.length() > 0) alts++
        }
        return JSONObject()
            .put("source", source)
            .put("sources", sourceList)
            .put("kind", kind)
            .put("channels", channels)
            .put("count", channels.length())
            .put("alts", alts)
    }

    fun playableChannels(payload: JSONObject): JSONArray {
        val out = JSONArray()
        val channels = payload.optJSONArray("channels") ?: return out
        for (i in 0 until channels.length()) {
            val ch = channels.optJSONObject(i) ?: continue
            val url = ch.optString("url")
            if (url.isBlank()) continue
            val alts = JSONArray()
            val raw = ch.optJSONArray("alts")
            if (raw != null) {
                for (j in 0 until raw.length()) {
                    val obj = raw.optJSONObject(j)
                    val u = obj?.optString("url").orEmpty().ifBlank { raw.optString(j) }
                    if (u.isNotBlank() && u != url) alts.put(u)
                }
            }
            out.put(
                JSONObject()
                    .put("name", ch.optString("name", "频道"))
                    .put("url", url)
                    .put("group", ch.optString("group", "未分组"))
                    .put("bucket", ch.optString("bucket", "地方"))
                    .put("alts", alts),
            )
        }
        return out
    }

    // ===================== 跨源自动替换 =====================

    /**
     * 确保跨源索引就绪：先同步读本地缓存（重启免拉取），
     * 再异步拉取在线清单与各源 m3u 重建。可在进入直播页时调用，不阻塞 UI。
     */
    fun ensureIndex(ctx: Context) {
        if (indexLoadedAt > 0L && System.currentTimeMillis() - indexLoadedAt < INDEX_TTL) return
        readIndexCache(ctx)
        Thread {
            refreshManifest(ctx)
            rebuildIndex(ctx)
        }.apply { isDaemon = true; name = "live-index"; start() }
    }

    /**
     * 查询同名频道的跨源备用地址。匹配用与列表相同的 normalizeKey，
     * 排除已尝试过的地址，最多返回 CROSS_LIMIT 条。
     */
    fun alternatesFor(name: String, exclude: Collection<String>): List<String> {
        val key = normalizeKey(name)
        if (key.isEmpty()) return emptyList()
        val list = crossIndex[key] ?: return emptyList()
        val out = ArrayList<String>()
        for (u in list) {
            if (u.isBlank() || u in exclude || out.contains(u)) continue
            out += u
            if (out.size >= CROSS_LIMIT) break
        }
        return out
    }

    /** 本地缓存：读取已持久化的跨源索引。 */
    private fun readIndexCache(ctx: Context) {
        synchronized(crossIndex) {
            try {
                val f = File(ctx.filesDir, INDEX_FILE)
                if (!f.exists()) return
                val o = JSONObject(f.readText(Charsets.UTF_8))
                val ts = o.optLong("ts", 0L)
                if (ts <= 0L || System.currentTimeMillis() - ts > INDEX_TTL * 3) return
                val map = o.optJSONObject("map") ?: return
                crossIndex.clear()
                val it = map.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val arr = map.optJSONArray(k) ?: continue
                    val list = ArrayList<String>()
                    for (i in 0 until arr.length()) list += arr.optString(i)
                    crossIndex[k] = list
                }
                indexLoadedAt = ts
                android.util.Log.d(TAG, "跨源索引本地缓存载入：${crossIndex.size} 个频道")
            } catch (e: Exception) {
                android.util.Log.w(TAG, "读取跨源索引缓存失败：${e.message}")
            }
        }
    }

    /** 本地缓存：写入跨源索引。 */
    private fun writeIndexCache(ctx: Context) {
        synchronized(crossIndex) {
            try {
                val map = JSONObject()
                for ((k, v) in crossIndex) {
                    val arr = JSONArray()
                    for (u in v) arr.put(u)
                    map.put(k, arr)
                }
                val o = JSONObject().put("ts", System.currentTimeMillis()).put("map", map)
                File(ctx.filesDir, INDEX_FILE).writeText(o.toString(), Charsets.UTF_8)
            } catch (e: Exception) {
                android.util.Log.w(TAG, "写入跨源索引缓存失败：${e.message}")
            }
        }
    }

    /**
     * 拉取在线清单更新源列表：先读本地清单缓存，再异步拉远端覆盖。
     * 清单托管在本仓库 raw，后期源失效只改仓库 JSON 即可，无需发版。
     */
    private fun refreshManifest(ctx: Context) {
        try {
            val f = File(ctx.filesDir, MANIFEST_FILE)
            if (f.exists()) {
                val arr = JSONObject(f.readText(Charsets.UTF_8)).optJSONArray("sources")
                val parsed = parseSources(arr)
                if (parsed.isNotEmpty()) sources = parsed
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "读取本地源清单失败：${e.message}")
        }
        try {
            val txt = httpGet(MANIFEST_URL)
            val arr = JSONObject(txt).optJSONArray("sources")
            val parsed = parseSources(arr)
            if (parsed.isNotEmpty()) {
                sources = parsed
                File(ctx.filesDir, MANIFEST_FILE).writeText(
                    JSONObject().put("sources", arr ?: JSONArray()).toString(), Charsets.UTF_8,
                )
                android.util.Log.d(TAG, "在线源清单已更新：${parsed.size} 个源")
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "拉取在线源清单失败（用内置）：${e.message}")
        }
    }

    private fun parseSources(arr: JSONArray?): Array<Array<String>> {
        if (arr == null || arr.length() == 0) return emptyArray()
        val out = ArrayList<Array<String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            val name = o.optString("name")
            val url = o.optString("url")
            if (id.isNotBlank() && url.isNotBlank()) out += arrayOf(id, name, url)
        }
        return out.toTypedArray()
    }

    /** 后台并行拉取各源 m3u，重建「频道名 -> 多源地址」索引。 */
    private fun rebuildIndex(ctx: Context) {
        val remote = sources.filter { !it[2].startsWith("asset://") }
        val pool = Executors.newFixedThreadPool(3)
        try {
            for (row in remote) {
                pool.execute {
                    try {
                        val rows = parseM3u(httpGet(row[2]))
                        for (ch in rows) {
                            val key = normalizeKey(ch.optString("name"))
                            if (key.isEmpty() || key.matches(Regex("\\d+"))) continue
                            val url = ch.optString("url")
                            if (url.isBlank()) continue
                            // 每个频道最多留 12 条候选，足够 8 条探测 + 冗余。
                            synchronized(crossIndex) {
                                val list = crossIndex.getOrPut(key) { ArrayList() }
                                if (list.size < 12 && !list.contains(url)) list += url
                            }
                        }
                    } catch (e: Exception) {
                        android.util.Log.w(TAG, "重建索引拉取 ${row[1]} 失败：${e.message}")
                    }
                }
            }
            pool.shutdown()
            if (!pool.awaitTermination(150, TimeUnit.SECONDS)) {
                pool.shutdownNow()
            }
        } catch (e: Exception) {
            pool.shutdownNow()
        }
        indexLoadedAt = System.currentTimeMillis()
        writeIndexCache(ctx)
        android.util.Log.d(TAG, "跨源索引重建完成：${crossIndex.size} 个频道")
    }

    private fun readAssetChannels(ctx: Context, name: String): List<JSONObject> =
        runCatching { parseM3u(ctx.assets.open(name).use { it.readBytes().toString(Charsets.UTF_8) }) }
            .getOrDefault(emptyList())

    private fun httpGet(url: String): String = try {
        httpGetOnce(url)
    } catch (e: Exception) {
        if (url.startsWith("https://")) httpGetOnce("http://" + url.substring("https://".length)) else throw e
    }

    private fun httpGetOnce(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 25000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Accept", "*/*")
            setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            runCatching {
                val u = URL(url)
                setRequestProperty("Referer", "${u.protocol}://${u.host}/")
            }
            // Android 4.4 默认未启用 TLSv1.2，注入兼容工厂才能连 https 源。
            if (this is HttpsURLConnection && Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
                runCatching {
                    val context = SSLContext.getInstance("TLSv1.2")
                    context.init(null, null, null)
                    sslSocketFactory = Tls12Factory(context.socketFactory)
                }
            }
        }
        return try {
            conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } finally {
            conn.disconnect()
        }
    }

    /** 包装 SSLSocketFactory，在 4.x 上强制启用 TLSv1.1/1.2。 */
    private class Tls12Factory(private val delegate: SSLSocketFactory) : SSLSocketFactory() {
        private fun enable(socket: java.net.Socket): java.net.Socket {
            if (socket is SSLSocket) {
                runCatching { socket.enabledProtocols = arrayOf("TLSv1.2", "TLSv1.1", "TLSv1") }
            }
            return socket
        }
        override fun createSocket(s: java.net.Socket?, host: String?, port: Int, autoClose: Boolean) =
            enable(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String?, port: Int) = enable(delegate.createSocket(host, port))
        override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int) =
            enable(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: java.net.InetAddress?, port: Int) = enable(delegate.createSocket(host, port))
        override fun createSocket(host: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int) =
            enable(delegate.createSocket(host, port, localAddress, localPort))
        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
    }

    private fun extract(line: String, key: String): String {
        val m = ATTR.matcher(line)
        while (m.find()) if (m.group(1).equals(key, true)) return m.group(2)
        return ""
    }

    private fun parseM3u(raw: String?): List<JSONObject> {
        var text = raw.orEmpty()
        if (text.startsWith("\uFEFF")) text = text.substring(1)
        text = text.replace("\r\n", "\n").replace('\r', '\n')
        val out = ArrayList<JSONObject>()
        var name = ""
        var group = ""
        var logo = ""
        for (rawLine in text.split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val upper = line.uppercase(Locale.ROOT)
            when {
                upper.startsWith("#EXTINF") -> {
                    extract(line, "group-title").takeIf { it.isNotEmpty() }?.let { group = it }
                    extract(line, "tvg-logo").takeIf { it.isNotEmpty() }?.let { logo = it }
                    val comma = line.lastIndexOf(',')
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    if (name.isEmpty()) name = extract(line, "tvg-name")
                }
                upper.startsWith("#EXTGRP") -> {
                    val c = line.indexOf(':')
                    group = if (c >= 0) line.substring(c + 1).trim() else ""
                }
                line.startsWith("#") -> Unit
                else -> {
                    if (name.isEmpty()) name = extract(line, "tvg-name").ifEmpty { "频道" }
                    out += JSONObject()
                        .put("name", name)
                        .put("url", line)
                        .put("group", group.ifEmpty { "未分组" })
                        .put("logo", logo)
                        .put("alts", JSONArray())
                    name = ""; group = ""; logo = ""
                }
            }
        }
        return out
    }

    private fun normalizeKey(name: String?): String {
        var key = (name ?: "").lowercase(Locale.ROOT)
        key = STRIP.matcher(key).replaceAll("")
        key = QUAL.matcher(key).replaceAll("")
        key = KEEP_CHARS.matcher(key).replaceAll("")
        return key.ifEmpty { name ?: "" }
    }

    private fun bucketOf(ch: JSONObject): String {
        val t = ch.optString("group") + " " + ch.optString("name")
        val low = t.lowercase(Locale.ROOT)
        return when {
            t.contains("央视") || low.contains("cctv") || low.contains("cgtn") -> "央视"
            t.contains("卫视") -> "卫视"
            t.contains("国际") -> "国际"
            t.contains("港") || t.contains("澳") || t.contains("台湾") || t.contains("TVB") || TAIWAN.matcher(t).find() -> "港澳台"
            t.contains("电影") || t.contains("纪录") || t.contains("体育") || t.contains("音乐") ||
                t.contains("儿童") || t.contains("剧场") || t.contains("春晚") || t.contains("教育") ||
                t.contains("购物") || t.contains("赛事") -> "专题"
            else -> "地方"
        }
    }

    private fun onePerChannel(rows: List<JSONObject>): JSONArray {
        val order = ArrayList<String>()
        val mapped = LinkedHashMap<String, JSONObject>()
        val seen = HashSet<String>()
        for (ch in rows) {
            val url = ch.optString("url").trim()
            if (url.isEmpty() || !seen.add(url)) continue
            val key = normalizeKey(ch.optString("name"))
            if (key.matches(Regex("\\d+"))) continue
            val item = JSONObject()
                .put("name", ch.optString("name", "频道"))
                .put("url", url)
                .put("group", ch.optString("group", "未分组"))
                .put("logo", ch.optString("logo"))
                .put("alts", JSONArray())
            val primary = mapped[key]
            if (primary == null) {
                mapped[key] = item
                order += key
            } else if (primary.getJSONArray("alts").length() < KEEP - 1) {
                primary.getJSONArray("alts").put(item)
            }
        }
        val out = JSONArray()
        for (key in order) {
            val ch = mapped[key] ?: continue
            ch.put("bucket", bucketOf(ch))
            out.put(ch)
        }
        return out
    }
}
