package com.local.ktv

import org.json.JSONArray
import java.util.Locale

object VoiceCommander {
    private val COMMANDS = arrayOf(
        "小K小K", "小k小k", "来一首", "来一首歌", "唱一首", "唱一首歌", "点一首", "点一首歌", "来一曲",
        "小微小微", "小美小美", "我想听", "点歌",
        "第一首", "第二首", "第三首", "第四首", "第五首",
        "切歌", "重唱", "暂停", "停止", "播放", "继续", "伴唱", "伴奏", "原唱",
    )
    // 唤醒/前缀：以「小K小K」为首选唤醒词，其余常见说法兼容保留。
    // stripWake / hasWake 对大小写不敏感，识别引擎可能返回「小k小k」。
    private val WAKES = arrayOf(
        "小K小K", "小k小k", "小微小微", "小美小美", "小薇小薇", "小为小为",
        "唱一首", "来一首", "点一首", "来一曲", "唱首", "来首",
        "我想听", "点歌", "唱一首歌", "来一首歌", "点一首歌",
    )

    data class Match(val hit: Boolean, val query: String, val songs: List<Song>)

    fun compact(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        val b = StringBuilder()
        for (c in text) {
            if (c.code <= 32) continue
            if (c in ".,-_/\\，。、！？!?·~～") continue
            b.append(c)
        }
        return b.toString()
    }

    fun stripWake(text: String?): String {
        var t = compact(text)
        for (w in WAKES) {
            // 大小写不敏感移除（识别引擎对「小K小K」可能输出「小k小k」）。
            val lower = t.lowercase(Locale.ROOT)
            var at = lower.indexOf(w.lowercase(Locale.ROOT))
            while (at >= 0) {
                t = t.removeRange(at, at + w.length)
                val l = t.lowercase(Locale.ROOT)
                at = l.indexOf(w.lowercase(Locale.ROOT), at)
            }
        }
        return t
    }

    fun hasWake(text: String?): Boolean {
        val t = compact(text).lowercase(Locale.ROOT)
        return WAKES.any { t.contains(it.lowercase(Locale.ROOT)) }
    }

    /**
     * 解析「第N首 / 第N个 / 来第N首」中的序号，返回 1 基索引；无匹配返回 -1。
     * 同时支持中文数字（一二三四五六七八九十）与阿拉伯数字。
     */
    fun pickIndex(text: String?): Int {
        val t = compact(text)
        val cn = mapOf('一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5,
            '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        val re = Regex("第([0-9]{1,2}|[一二两三四五六七八九十]{1,3})(首|个|曲|首歌)?")
        val m = re.find(t) ?: return -1
        val raw = m.groupValues[1]
        val n = if (raw.all { it.isDigit() }) raw.toIntOrNull() ?: -1
        else if (raw == "十") 10
        else if (raw.startsWith("十")) 10 + (cn[raw.getOrNull(1)] ?: 0)
        else if (raw.endsWith("十")) (cn[raw[0]] ?: 0) * 10
        else cn[raw.getOrNull(0)] ?: -1
        return if (n in 1..20) n else -1
    }

    fun phrases(titles: List<String>): JSONArray {
        val arr = JSONArray()
        for (c in COMMANDS) arr.put(c)
        titles.distinct().take(400).forEach { raw ->
            val t = compact(raw)
            if (t.isEmpty()) return@forEach
            arr.put(t)
            arr.put("来一首$t")
            arr.put("唱一首$t")
        }
        return arr
    }

    fun match(spoken: String?, songs: List<Song>): Match {
        val raw = compact(spoken)
        val q = stripWake(raw).ifEmpty { raw }
        if (q.isEmpty()) return Match(false, raw, emptyList())
        var bestTitle = q
        var best = 0
        for (song in songs.take(3000)) {
            val title = compact(song.title)
            val artist = compact(song.singer)
            val py = compact(song.pinyin).lowercase(Locale.ROOT)
            var s = score(q, title)
            val sa = score(q, artist)
            if (sa > s) s = sa
            val ql = q.lowercase(Locale.ROOT)
            if (py.isNotEmpty() && (py.contains(ql) || ql.contains(py))) {
                val ps = 600 + minOf(q.length, py.length) * 8
                if (ps > s) s = ps
            }
            if (s > best) {
                best = s
                bestTitle = song.title.orEmpty()
            }
        }
        val hit = best >= 120 && bestTitle.isNotEmpty()
        val query = if (hit) bestTitle else q
        // 本地（已下载/本机文件）优先排列，网络曲库结果紧随其后。
        val matched = songs.filter { SongSearch.matches(it, query) }
            .sortedByDescending { it.hasLocalFile() }
            .take(20)
        return Match(hit, query, matched)
    }

    private fun score(spoken: String, title: String): Int {
        if (spoken.isEmpty() || title.isEmpty()) return 0
        if (spoken == title) return 1000
        if (title.contains(spoken)) return 800 + spoken.length * 10
        if (spoken.contains(title) && title.length >= 2) return 700 + title.length * 10
        var best = 0
        val n = spoken.length
        val m = title.length
        if (n < 2 || m < 2) return 0
        for (i in 0 until n) {
            for (j in i + 2..n) {
                val part = spoken.substring(i, j)
                if (title.contains(part)) best = maxOf(best, 80 + part.length * 12)
            }
        }
        return best
    }
}
