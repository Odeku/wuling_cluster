package org.wulingcluster.hub.music.online

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import kotlin.math.abs

data class OnlineLyricsResult(
    val lines: List<TimedLyricLine>,
    val provider: String,
    val matchedTitle: String,
    val matchedArtist: String,
    val coverUrl: String = "",
    val coverBytes: ByteArray? = null,
)

data class HttpReply(val status: Int, val body: ByteArray) {
    fun text(): String = body.toString(Charsets.UTF_8)
}

interface HttpTransport {
    fun get(url: String, headers: Map<String, String> = emptyMap()): HttpReply
}

/** Standard JVM TLS only: HTTPS uses the platform trust store, redirects stay in HTTPS. */
class UrlConnectionTransport(
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val connectTimeoutMs: Int = 8_000,
    private val readTimeoutMs: Int = 10_000,
) : HttpTransport {
    override fun get(url: String, headers: Map<String, String>): HttpReply {
        val target = URL(url)
        require(target.protocol == "https") { "Only HTTPS lyric endpoints are allowed" }
        val connection = (target.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = true
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "application/json,text/plain,*/*")
            for ((name, value) in headers) setRequestProperty(name, value)
        }
        try {
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val bytes = stream?.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(16_384)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > MAX_RESPONSE_BYTES) throw IllegalStateException("Response too large")
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            } ?: ByteArray(0)
            if (status !in 200..299) throw IllegalStateException("HTTP $status")
            return HttpReply(status, bytes)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36"
        private const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024
    }
}

interface LyricsProvider {
    val id: String
    val displayName: String
    fun resolve(track: ObservedTrack): OnlineLyricsResult?
}

private fun encoded(value: String): String = URLEncoder.encode(value, "UTF-8")

private fun query(vararg values: Pair<String, Any?>): String = values.joinToString("&") {
    val raw = it.second?.toString().orEmpty()
    encoded(it.first) + "=" + encoded(raw)
}

private fun validateCover(url: String): String? {
    if (url.isBlank()) return null
    val secure = when {
        url.startsWith("https://") -> url
        url.startsWith("http://") -> "https://" + url.removePrefix("http://")
        else -> return null
    }
    return secure.takeIf { it.length <= 2048 }
}

private fun fetchCover(transport: HttpTransport, url: String?): Pair<String, ByteArray?> {
    if (url.isNullOrBlank()) return "" to null
    return runCatching {
        val reply = transport.get(url)
        if (reply.body.size in 16..MAX_COVER_BYTES) url to reply.body else "" to null
    }.getOrElse { "" to null }
}

/** KuGou: exact recording selected by title/duration/hash, official LRC, 480px cover. */
class KugouLyricsProvider(private val transport: HttpTransport) : LyricsProvider {
    override val id = "kugou"
    override val displayName = "酷狗"

    override fun resolve(track: ObservedTrack): OnlineLyricsResult? {
        val keyword = listOf(track.title.trim(), track.artist.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        if (keyword.isEmpty()) return null
        val searchUrl = SEARCH + "?" + query(
            "format" to "json", "keyword" to keyword, "page" to 1, "pagesize" to 30, "showtype" to 1,
        )
        val root = JSONObject(transport.get(searchUrl).text())
        val info = root.optJSONObject("data")?.optJSONArray("info") ?: return null
        val candidates = ArrayList<TrackCandidate>(info.length())
        for (i in 0 until info.length()) {
            val item = info.optJSONObject(i) ?: continue
            val rawTitle = item.optString("songname")
            val title = if (" - " in rawTitle) rawTitle.substringBefore(" - ") else rawTitle
            val template = item.optJSONObject("trans_param")?.optString("union_cover").orEmpty()
            val cover = validateCover(template.replace("{size}", "480"))
            candidates += TrackCandidate(
                title = title,
                artist = item.optString("singername"),
                album = item.optString("album_name"),
                durationMs = item.optLong("duration", 0L) * 1000L,
                id = item.optString("filename"),
                hash = item.optString("hash").lowercase(Locale.ROOT),
                coverUrl = cover.orEmpty(),
            )
        }
        val best = TrackMatcher.choose(track, candidates) ?: return null
        val lyricSearch = LYRICS_SEARCH + "?" + query(
            "ver" to 1, "man" to "yes", "client" to "pc",
            "keyword" to (best.title + " " + best.artist),
            "duration" to track.durationMs.coerceAtLeast(best.durationMs),
            "hash" to best.hash,
        )
        val lyricReply = JSONObject(transport.get(lyricSearch).text())
        val lyricCandidates = lyricReply.optJSONArray("candidates") ?: return null
        val ordered = (0 until lyricCandidates.length()).mapNotNull { lyricCandidates.optJSONObject(it) }
            .sortedWith(compareBy<JSONObject> {
                val d = it.optLong("duration", best.durationMs)
                if (d > 0 && track.durationMs > 0) abs(d - track.durationMs) else Long.MAX_VALUE / 4
            }.thenByDescending { it.optInt("score", 0) })
        for (candidate in ordered.take(3)) {
            val download = LYRICS_DOWNLOAD + "?" + query(
                "ver" to 1, "client" to "pc", "id" to candidate.optString("id"),
                "accesskey" to candidate.optString("accesskey"), "fmt" to "lrc", "charset" to "utf8",
            )
            val encoded = JSONObject(transport.get(download).text()).optString("content")
            if (encoded.isBlank()) continue
            val raw = runCatching { String(Base64.getDecoder().decode(encoded), Charsets.UTF_8) }.getOrNull() ?: continue
            val lines = LyricsParser.parse(raw)
            if (lines.isNotEmpty()) {
                val (coverUrl, cover) = fetchCover(transport, validateCover(best.coverUrl))
                return OnlineLyricsResult(lines, displayName, best.title, best.artist, coverUrl, cover)
            }
        }
        return null
    }

    companion object {
        private const val SEARCH = "https://msearch.kugou.com/api/v3/search/song"
        private const val LYRICS_SEARCH = "https://lyrics.kugou.com/search"
        private const val LYRICS_DOWNLOAD = "https://lyrics.kugou.com/download"
    }
}

/** NetEase Cloud Music: alternate provider with its own timing; used only if KuGou misses. */
class NeteaseLyricsProvider(private val transport: HttpTransport) : LyricsProvider {
    override val id = "netease"
    override val displayName = "网易云"

    private fun api(pathAndQuery: String): JSONObject = JSONObject(
        transport.get(API_BASE + pathAndQuery, mapOf("Referer" to "https://music.163.com/")).text()
    )

    override fun resolve(track: ObservedTrack): OnlineLyricsResult? {
        val keyword = listOf(track.title.trim(), track.artist.trim()).filter { it.isNotEmpty() }.joinToString(" ")
        if (keyword.isEmpty()) return null
        val root = api("/api/search/get/web?" + query(
            "csrf_token" to "", "s" to keyword, "type" to 1, "offset" to 0, "total" to "true", "limit" to 30,
        ))
        val songs = root.optJSONObject("result")?.optJSONArray("songs") ?: return null
        val candidates = ArrayList<TrackCandidate>(songs.length())
        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val artists = song.optJSONArray("artists")
            val names = ArrayList<String>()
            if (artists != null) for (n in 0 until artists.length()) {
                artists.optJSONObject(n)?.optString("name")?.takeIf { it.isNotBlank() }?.let { names += it }
            }
            candidates += TrackCandidate(
                title = song.optString("name"),
                artist = names.joinToString("/"),
                album = song.optJSONObject("album")?.optString("name").orEmpty(),
                durationMs = song.optLong("duration", 0L),
                id = song.optString("id"),
            )
        }
        val best = TrackMatcher.choose(track, candidates) ?: return null
        val lyric = api("/api/song/lyric?" + query("id" to best.id, "lv" to 1, "kv" to 1, "tv" to -1))
            .optJSONObject("lrc")?.optString("lyric").orEmpty()
        val lines = LyricsParser.parse(lyric)
        if (lines.isEmpty()) return null
        val cover = runCatching {
            val detail = api("/api/song/detail/?" + query("id" to best.id, "ids" to "[${best.id}]"))
            validateCover(detail.optJSONArray("songs")?.optJSONObject(0)?.optJSONObject("album")?.optString("picUrl").orEmpty())
        }.getOrNull()
        val (coverUrl, coverBytes) = fetchCover(transport, cover)
        return OnlineLyricsResult(lines, displayName, best.title, best.artist, coverUrl, coverBytes)
    }

    companion object {
        private const val API_BASE = "https://music.163.com"
    }
}

private const val MAX_COVER_BYTES = 3 * 1024 * 1024

/** Small persistent LRU credential-free cache. One file holds one track's LRC + cover bytes. */
class OnlineLyricsDiskCache(
    private val directory: File,
    private val maxBytes: Long = 24L * 1024L * 1024L,
) {
    init {
        if (!directory.exists()) directory.mkdirs()
    }

    @Synchronized
    fun get(track: ObservedTrack): OnlineLyricsResult? {
        val file = File(directory, key(track) + ".json")
        if (!file.isFile) return null
        return runCatching {
            val root = JSONObject(file.readText(Charsets.UTF_8))
            val arr = root.getJSONArray("lines")
            val lines = ArrayList<TimedLyricLine>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                lines += TimedLyricLine(item.getLong("t"), item.getString("x"))
            }
            if (lines.isEmpty()) return@runCatching null
            val coverText = root.optString("cover")
            val cover = if (coverText.isBlank()) null else Base64.getDecoder().decode(coverText)
            file.setLastModified(System.currentTimeMillis())
            OnlineLyricsResult(
                lines = lines,
                provider = root.optString("provider"),
                matchedTitle = root.optString("matchedTitle"),
                matchedArtist = root.optString("matchedArtist"),
                coverUrl = root.optString("coverUrl"),
                coverBytes = cover,
            )
        }.getOrNull()
    }

    @Synchronized
    fun put(track: ObservedTrack, value: OnlineLyricsResult) {
        runCatching {
            if (!directory.exists()) directory.mkdirs()
            val arr = JSONArray()
            for (line in value.lines) arr.put(JSONObject().put("t", line.timeMs).put("x", line.text))
            val root = JSONObject()
                .put("provider", value.provider)
                .put("matchedTitle", value.matchedTitle)
                .put("matchedArtist", value.matchedArtist)
                .put("coverUrl", value.coverUrl)
                .put("lines", arr)
            if (value.coverBytes != null) root.put("cover", Base64.getEncoder().encodeToString(value.coverBytes))
            val target = File(directory, key(track) + ".json")
            val temporary = File(directory, target.name + ".tmp")
            FileOutputStream(temporary).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (target.exists()) target.delete()
            if (!temporary.renameTo(target)) temporary.delete()
            prune()
        }
    }

    private fun prune() {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(".json") }?.toMutableList() ?: return
        var total = files.sumOf { it.length() }
        files.sortBy { it.lastModified() }
        var index = 0
        while (total > maxBytes && index < files.size) {
            val victim = files[index++]
            val size = victim.length()
            if (victim.delete()) total -= size
        }
    }

    companion object {
        fun key(track: ObservedTrack): String {
            val seconds = if (track.durationMs > 0) (track.durationMs + 500L) / 1000L else 0L
            val material = "v1\u0001" + TrackMatcher.normalize(track.title) + "\u0001" +
                TrackMatcher.normalize(track.artist) + "\u0001" + seconds
            return MessageDigest.getInstance("SHA-256").digest(material.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }
}

sealed interface LyricsLookupOutcome {
    data class Found(val result: OnlineLyricsResult, val fromCache: Boolean) : LyricsLookupOutcome
    data object NotFound : LyricsLookupOutcome
    data class Failed(val reasons: List<String>) : LyricsLookupOutcome
}

class OnlineLyricsEngine(
    private val providers: List<LyricsProvider>,
    private val cache: OnlineLyricsDiskCache,
    private val artworkTransport: HttpTransport = UrlConnectionTransport(),
) {
    /**
     * Downloads an HTTPS artwork URL supplied by a music source, such as the head unit's own
     * media metadata. This is separate from lyric matching: a song can have official album art
     * even when no timed online lyric is available.
     */
    fun fetchArtwork(url: String?): ByteArray? {
        val secure = validateCover(url.orEmpty()) ?: return null
        return fetchCover(artworkTransport, secure).second
    }

    fun lookup(track: ObservedTrack): LyricsLookupOutcome {
        cache.get(track)?.let { return LyricsLookupOutcome.Found(it, true) }
        val errors = ArrayList<String>()
        var cleanMiss = false
        for (provider in providers) {
            try {
                val found = provider.resolve(track)
                if (found != null && found.lines.isNotEmpty()) {
                    cache.put(track, found)
                    return LyricsLookupOutcome.Found(found, false)
                }
                cleanMiss = true
            } catch (e: Exception) {
                errors += provider.displayName + "：" + (e.message ?: e.javaClass.simpleName).take(80)
            }
        }
        return if (errors.isNotEmpty() && !cleanMiss) LyricsLookupOutcome.Failed(errors)
        else LyricsLookupOutcome.NotFound
    }

    companion object {
        fun production(cacheDir: File): OnlineLyricsEngine {
            val transport = UrlConnectionTransport()
            return OnlineLyricsEngine(
                providers = listOf(KugouLyricsProvider(transport), NeteaseLyricsProvider(transport)),
                cache = OnlineLyricsDiskCache(File(cacheDir, "online_lyrics")),
            )
        }
    }
}
