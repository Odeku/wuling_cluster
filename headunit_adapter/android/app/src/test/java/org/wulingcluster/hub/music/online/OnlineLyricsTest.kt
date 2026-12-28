package org.wulingcluster.hub.music.online

import android.media.session.PlaybackState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.Base64
import java.util.UUID

class OnlineLyricsTest {
    @Test
    fun parserHandlesMultipleTagsOffsetAndFractionWidths() {
        val raw = "[ar:测试]\n[offset:500]\n[00:03.5]第一句\n[00:10.123][00:20.5]重复行\n[00:00.00]\uFEFF"
        val lines = LyricsParser.parse(raw)
        assertEquals(listOf(3000L to "第一句", 9623L to "重复行", 20000L to "重复行"), lines.map { it.timeMs to it.text })
    }

    @Test
    fun parserCleansTextAndHonorsLimit() {
        val raw = (1..300).joinToString("\n") { "[00:%02d.00]  A &amp; B  测试  ".replace("%02d", (it % 60).toString().padStart(2, '0')) }
        val lines = LyricsParser.parse(raw)
        assertEquals(240, lines.size)
        assertEquals("A & B 测试", lines.first().text)
    }

    @Test
    fun matcherUsesProviderHashToChooseBetweenSameTitleVersions() {
        val observed = ObservedTrack("借二两清风", "", "", 166_584, "kg_ABCDEF", "com.example")
        val live = TrackCandidate("借二两清风", "其他歌手", "Live", 166_500, "live", "otherhash")
        val studio = TrackCandidate("借二两清风", "原唱歌手", "专辑", 166_560, "studio", "abcdef")
        assertEquals(studio, TrackMatcher.choose(observed, listOf(live, studio)))
    }

    @Test
    fun matcherRejectsOtherSongOrWrongDuration() {
        val observed = ObservedTrack("借二两清风", "歌手", durationMs = 166_000)
        assertNull(TrackMatcher.choose(observed, listOf(TrackCandidate("借二两清风 (DJ版)", "歌手", "", 166_000, "1"))))
        assertNull(TrackMatcher.choose(observed, listOf(TrackCandidate("借二两清风", "歌手", "", 180_000, "1"))))
        assertNotNull(TrackMatcher.choose(observed, listOf(TrackCandidate("借二两清风", "歌手", "", 168_000, "1"))))
    }

    @Test
    fun matcherHandlesBluetoothWithoutDurationUsingSinger() {
        val observed = ObservedTrack("行歌", "陈鸿宇", "一如年少模样", durationMs = 0L)
        val other = TrackCandidate("行歌", "其他歌手", "", 287_000, "other")
        val original = TrackCandidate("行歌", "陈鸿宇", "一如年少模样", 287_000, "original")
        assertEquals(original, TrackMatcher.choose(observed, listOf(other, original)))
        assertNotNull(TrackMatcher.choose(observed, listOf(original)))
        assertNull(TrackMatcher.choose(observed, listOf(other)))
        val combinedTitle = ObservedTrack("行歌-陈鸿宇", "", "", durationMs = 0L)
        assertEquals(original, TrackMatcher.choose(combinedTitle, listOf(other, original)))
    }

    @Test
    fun standardSourceDoesNotDependOnVendorLauncher() {
        val bluetooth = StandardSessionCandidate("com.android.bluetooth", "行歌", "陈鸿宇", "", 0L, "", PlaybackState.STATE_PLAYING)
        val local = StandardSessionCandidate("com.sgmw.local.media", "借二两清风", "", "", 166_584L, "", PlaybackState.STATE_PLAYING)
        val pausedOther = StandardSessionCandidate("org.example.music", "其他歌曲", "", "", 200_000L, "", PlaybackState.STATE_PAUSED)
        assertEquals(bluetooth, StandardSessionSelector.choose(listOf(pausedOther, bluetooth)))
        assertEquals(local, StandardSessionSelector.choose(listOf(local)))
    }

    @Test
    fun kugouSelectsOfficialLrcAndCover() {
        val lrc = "[00:01.20]第一句\n[00:05.00]第二句"
        val transport = FakeTransport { url, _ ->
            when {
                url.startsWith("https://msearch.kugou.com/api/v3/search/song") -> HttpReply(200, """
                    {"status":1,"data":{"info":[
                      {"songname":"借二两清风 - 错误标题","singername":"歌手","album_name":"专辑","duration":167,"hash":"OTHER","filename":"other"},
                      {"songname":"借二两清风 - 原唱","singername":"歌手","album_name":"专辑","duration":167,"hash":"ABCDEF","filename":"studio","trans_param":{"union_cover":"http://imge.kugou.com/stdmusic/{size}/cover.jpg"}}
                    ]}}
                """.trimIndent().toByteArray())
                url.startsWith("https://lyrics.kugou.com/search") -> HttpReply(200, """{"candidates":[{"id":"lyr1","accesskey":"key1","duration":166700,"score":100}]}""".toByteArray())
                url.startsWith("https://lyrics.kugou.com/download") -> HttpReply(200, """{"content":"${Base64.getEncoder().encodeToString(lrc.toByteArray())}"}""".toByteArray())
                url == "https://imge.kugou.com/stdmusic/480/cover.jpg" -> HttpReply(200, ByteArray(32) { 7 })
                else -> error("unexpected URL $url")
            }
        }
        val result = KugouLyricsProvider(transport).resolve(ObservedTrack("借二两清风", "", "", 166_584, "kg_abcdef"))
        assertNotNull(result)
        assertEquals("酷狗", result!!.provider)
        assertEquals(listOf(1200L to "第一句", 5000L to "第二句"), result.lines.map { it.timeMs to it.text })
        assertEquals(32, result.coverBytes?.size)
        assertTrue(transport.urls.any { it.contains("fmt=lrc") && it.contains("charset=utf8") })
        assertTrue(transport.urls.any { it.contains("cache=1") || it.startsWith("https://lyrics.kugou.com/download") })
    }

    @Test
    fun neteaseProviderParsesSearchLyricsAndCover() {
        val transport = FakeTransport { url, _ ->
            when {
                url == "https://music.163.com/api/search/get" -> HttpReply(200, """
                    {"result":{"songs":[{"id":42,"name":"借二两清风","duration":166584,"artists":[{"name":"某歌手"}],"album":{"name":"专辑"}}]}}
                """.trimIndent().toByteArray())
                url.startsWith("https://music.163.com/api/song/lyric") -> HttpReply(200, """{"lrc":{"lyric":"[00:02.50]云村歌词"}}""".toByteArray())
                url.startsWith("https://music.163.com/api/song/detail") -> HttpReply(200, """{"songs":[{"album":{"picUrl":"http://p1.music.126.net/cover.jpg"}}]}""".toByteArray())
                url == "https://p1.music.126.net/cover.jpg" -> HttpReply(200, ByteArray(24) { 3 })
                else -> error("unexpected URL $url")
            }
        }
        val result = NeteaseLyricsProvider(transport).resolve(ObservedTrack("借二两清风", "", "", 166_584))
        assertNotNull(result)
        assertEquals("网易云", result!!.provider)
        assertEquals(2500L, result.lines.single().timeMs)
        assertEquals("某歌手", result.matchedArtist)
        assertEquals(24, result.coverBytes?.size)
        assertTrue(transport.posts.any { it.first == "https://music.163.com/api/search/get" && it.second["s"] == "借二两清风" })
        assertFalse(transport.urls.any { it.contains("/api/search/get/web") })
    }

    @Test
    fun qqProviderParsesSearchEncodedLyricsAndCover() {
        val transport = FakeTransport { url, _ ->
            when {
                url.startsWith("https://c.y.qq.com/soso/fcgi-bin/client_search_cp") -> HttpReply(200, """
                    {"data":{"song":{"list":[
                      {"songname":"若月亮没来 (Live)","songmid":"live","albummid":"","interval":213,"singer":[{"name":"王宇宙Leto"}]},
                      {"songname":"若月亮没来","songmid":"mid1","albummid":"alb1","interval":213,"singer":[{"name":"王宇宙Leto"}]}
                    ]}}}
                """.trimIndent().toByteArray())
                url.startsWith("https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg") -> HttpReply(200, """
                    {"retcode":0,"lyric":"[00&#58;01.00]第一句\n[00:02.50]第二句 &amp; 副歌"}
                """.trimIndent().toByteArray())
                url == "https://y.gtimg.cn/music/photo_new/T002R300x300M000alb1.jpg" -> HttpReply(200, ByteArray(20) { 5 })
                else -> error("unexpected URL $url")
            }
        }
        val result = QqLyricsProvider(transport).resolve(ObservedTrack("若月亮没来", "王宇宙Leto", "", 213_000))
        assertNotNull(result)
        assertEquals("QQ音乐", result!!.provider)
        assertEquals(listOf(1000L to "第一句", 2500L to "第二句 & 副歌"), result.lines.map { it.timeMs to it.text })
        assertEquals("王宇宙Leto", result.matchedArtist)
        assertEquals(20, result.coverBytes?.size)
        assertTrue(transport.urls.any { it.contains("songmid=mid1") && it.contains("nobase64=1") })
    }

    @Test
    fun matcherFoldsTraditionalTagsAndLocalFileJunk() {
        assertEquals("余震", TrackMatcher.normalize("餘震"))
        assertEquals("余震", TrackMatcher.normalize(TrackMatcher.cleanTitle("01. 餘震.mp3")))
        assertEquals("张敬轩", TrackMatcher.normalize("張敬軒"))
        val observed = ObservedTrack("01. 餘震.mp3", "張敬軒", durationMs = 225_000)
        val studio = TrackCandidate("余震", "张敬轩", "笑忘书", 225_512, "studio")
        assertEquals(studio, TrackMatcher.choose(observed, listOf(studio)))
        assertEquals("餘震", TrackMatcher.cleanTitle("01. 餘震.mp3"))
        assertEquals("余震", TrackMatcher.baseTitle("余震 (Live)"))
        assertEquals("余震", TrackMatcher.cleanTitle("余震.mp3"))
    }

    @Test
    fun providerLooseFallbackFindsSameSongWithDifferentEditLength() {
        val seen = ArrayList<String>()
        val provider = object : KeywordLyricsProvider(FakeTransport { _, _ -> HttpReply(200, ByteArray(0)) }) {
            override val id = "test"
            override val displayName = "测试"
            override fun search(keyword: String): List<TrackCandidate> {
                seen += keyword
                return listOf(TrackCandidate("余震", "张敬轩", "笑忘书", 225_000, "studio"))
            }
            override fun fetchLyrics(track: ObservedTrack, candidate: TrackCandidate): OnlineLyricsResult? =
                OnlineLyricsResult(listOf(TimedLyricLine(1000, "余震歌词")), displayName, candidate.title, candidate.artist)
        }
        // Concert edit lasting 300s, tagged with Traditional characters and a track prefix.
        val result = provider.resolve(ObservedTrack("03. 餘震", "張敬軒", durationMs = 300_000))
        assertNotNull(result)
        assertEquals("余震歌词", result!!.lines.single().text)
        assertEquals("余震 张敬轩", seen.first())
        // Short clip far from any official recording must still stay unmatched.
        val clip = provider.resolve(ObservedTrack("余震", "张敬轩", durationMs = 40_000))
        assertNull(clip)
    }

    @Test
    fun matcherRelaxedAllowsAlternativeTitleButRejectsVariants() {
        val observed = ObservedTrack("若月亮没来", "王宇宙Leto", durationMs = 213_000)
        val alt = TrackCandidate("若月亮没来 (若是月亮还没来)", "王宇宙Leto", "", 213_000, "alt")
        val live = TrackCandidate("若月亮没来 (Live)", "王宇宙Leto", "", 213_000, "live")
        assertNull(TrackMatcher.choose(observed, listOf(alt, live)))
        assertEquals(alt, TrackMatcher.choose(observed, listOf(alt, live), allowBaseTitle = true))
        assertNull(TrackMatcher.choose(observed, listOf(live), allowBaseTitle = true))
    }

    @Test
    fun providerFallsBackToTitleOnlySearchAndRelaxedMatch() {
        val seen = ArrayList<String>()
        val provider = object : KeywordLyricsProvider(FakeTransport { _, _ -> HttpReply(200, ByteArray(0)) }) {
            override val id = "test"
            override val displayName = "测试"
            override fun search(keyword: String): List<TrackCandidate> {
                seen += keyword
                if (keyword == "若月亮没来") {
                    return listOf(TrackCandidate("若月亮没来 (若是月亮还没来)", "王宇宙Leto", "", 213_000, "alt"))
                }
                return emptyList()
            }
            override fun fetchLyrics(track: ObservedTrack, candidate: TrackCandidate): OnlineLyricsResult? =
                OnlineLyricsResult(listOf(TimedLyricLine(1000, "歌词")), displayName, candidate.title, candidate.artist)
        }
        val result = provider.resolve(ObservedTrack("若月亮没来", "王宇宙Leto", "", 213_000))
        assertNotNull(result)
        assertEquals(listOf("若月亮没来 王宇宙Leto", "若月亮没来"), seen)
    }

    @Test
    fun engineFallsBackCachesAndRejectsLaterErrors() {
        val dir = File(System.getProperty("java.io.tmpdir"), "hub_lyrics_test_" + UUID.randomUUID())
        try {
            var primaryCalls = 0
            var secondaryCalls = 0
            val primary = object : LyricsProvider {
                override val id = "primary"
                override val displayName = "主源"
                override fun resolve(track: ObservedTrack): OnlineLyricsResult? {
                    primaryCalls++
                    throw IOException("offline")
                }
            }
            val secondary = object : LyricsProvider {
                override val id = "secondary"
                override val displayName = "备源"
                override fun resolve(track: ObservedTrack): OnlineLyricsResult? {
                    secondaryCalls++
                    return OnlineLyricsResult(listOf(TimedLyricLine(1000, "缓存歌词")), "备源", track.title, track.artist)
                }
            }
            val engine = OnlineLyricsEngine(listOf(primary, secondary), OnlineLyricsDiskCache(dir))
            val track = ObservedTrack("歌曲", "歌手", durationMs = 123_456)
            val first = engine.lookup(track) as LyricsLookupOutcome.Found
            assertFalse(first.fromCache)
            assertEquals("缓存歌词", first.result.lines.single().text)
            val second = engine.lookup(track) as LyricsLookupOutcome.Found
            assertTrue(second.fromCache)
            assertEquals(1, primaryCalls)
            assertEquals(1, secondaryCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun engineDistinguishesCleanMissFromTotalNetworkFailure() {
        val dir = File(System.getProperty("java.io.tmpdir"), "hub_lyrics_test_" + UUID.randomUUID())
        try {
            val nullProvider = object : LyricsProvider {
                override val id = "null"
                override val displayName = "空结果"
                override fun resolve(track: ObservedTrack): OnlineLyricsResult? = null
            }
            val failing = object : LyricsProvider {
                override val id = "fail"
                override val displayName = "故障源"
                override fun resolve(track: ObservedTrack): OnlineLyricsResult? = throw IOException("http error")
            }
            val track = ObservedTrack("没有这首歌", "未知")
            assertEquals(LyricsLookupOutcome.NotFound, OnlineLyricsEngine(listOf(nullProvider, failing), OnlineLyricsDiskCache(dir)).lookup(track))
            val failed = OnlineLyricsEngine(listOf(failing), OnlineLyricsDiskCache(dir)).lookup(track)
            assertTrue(failed is LyricsLookupOutcome.Failed)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun engineFetchesOfficialVendorArtworkIndependentlyOfLyrics() {
        val dir = File(System.getProperty("java.io.tmpdir"), "hub_artwork_test_" + UUID.randomUUID())
        try {
            val artwork = ByteArray(32) { it.toByte() }
            val transport = FakeTransport { url, headers ->
                assertEquals("https://y.gtimg.cn/music/photo_new/cover.jpg", url)
                assertTrue(headers.isEmpty())
                HttpReply(200, artwork)
            }
            // No lyric providers: artwork must still be downloadable when lyric lookup is absent.
            val engine = OnlineLyricsEngine(emptyList(), OnlineLyricsDiskCache(dir), transport)
            assertArrayEquals(artwork, engine.fetchArtwork("http://y.gtimg.cn/music/photo_new/cover.jpg"))
            assertNull(engine.fetchArtwork("file:///sdcard/private.jpg"))
            assertNull(engine.fetchArtwork(""))
            assertEquals(1, transport.urls.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private class FakeTransport(private val handler: (String, Map<String, String>) -> HttpReply) : HttpTransport {
        val urls = ArrayList<String>()
        val posts = ArrayList<Pair<String, Map<String, String>>>()
        override fun get(url: String, headers: Map<String, String>): HttpReply {
            urls += url
            return handler(url, headers)
        }
        override fun post(url: String, headers: Map<String, String>, form: Map<String, String>): HttpReply {
            urls += url
            posts += url to form
            return handler(url, headers)
        }
    }
}
