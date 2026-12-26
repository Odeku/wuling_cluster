package org.wulingcluster.hub.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.wulingcluster.sdk.L31MusicSnapshot

class LauncherMusicStateGuardTest {

    private fun snap(
        epoch: Long,
        track: Long,
        seq: Long,
        title: String,
        coverRev: Long = 1L,
        lyricsRev: Long = 1L,
        hasTrack: Boolean = true,
        state: Int = L31MusicSnapshot.PLAYBACK_PLAYING,
    ) = L31MusicSnapshot(
        sourceEpoch = epoch,
        trackRevision = track,
        seq = seq,
        title = title,
        artist = "Artist-$title",
        playbackState = state,
        coverRevision = coverRev,
        lyricsRevision = lyricsRev,
        hasTrack = hasTrack,
    )

    @Test
    fun tripleKeyPreventsABAStaleMixup() {
        val guard = LauncherMusicStateGuard()

        val dA1 = guard.applySnapshot(snap(epoch = 1, track = 1, seq = 1, title = "SongA", coverRev = 1, lyricsRev = 1))
        assertTrue(dA1.accepted)
        assertEquals(MusicContentKey(1, 1, 1), dA1.coverKeyToFetch)
        assertTrue(guard.commitCover(MusicContentKey(1, 1, 1)).accepted)
        assertTrue(guard.applyLyrics(1, 1, 1, longArrayOf(0L), arrayOf("A-line-1")).accepted)

        // 切歌到 B（即使 coverRev / lyricsRev 同样为 1，旧曲资产也必须立即清空）
        val dB = guard.applySnapshot(snap(epoch = 1, track = 2, seq = 2, title = "SongB", coverRev = 1, lyricsRev = 1))
        assertTrue(dB.accepted)
        assertTrue(dB.clearOldCover)
        assertTrue(guard.lyrics.isEmpty())
        assertNull(guard.appliedCoverKey)
        assertEquals(MusicContentKey(1, 2, 1), dB.coverKeyToFetch)

        // A 的晚到快照与歌词必须被丢弃
        assertFalse(guard.applySnapshot(snap(epoch = 1, track = 1, seq = 99, title = "SongA-late")).accepted)
        assertFalse(guard.applyLyrics(1, 1, 99, longArrayOf(0L), arrayOf("A-stale")).accepted)

        // 再次切回 A（新 trackRevision = 3）：旧 A(track=1) 的晚到封面与歌词仍被拦截
        val dA2 = guard.applySnapshot(snap(epoch = 1, track = 3, seq = 3, title = "SongA", coverRev = 1, lyricsRev = 1))
        assertTrue(dA2.accepted)
        assertFalse(guard.commitCover(MusicContentKey(1, 1, 1)).accepted)
        assertFalse(guard.applyLyrics(1, 1, 10, longArrayOf(0L), arrayOf("A-old-epoch-track")).accepted)
        assertTrue(guard.commitCover(MusicContentKey(1, 3, 1)).accepted)
        assertEquals(MusicContentKey(1, 3, 1), guard.appliedCoverKey)
        assertTrue(guard.applyLyrics(1, 3, 1, longArrayOf(0L), arrayOf("A-new-line")).accepted)
        assertEquals("A-new-line", guard.lyrics.single().text)
    }

    @Test
    fun lateCoverIsRejectedAfterTrackOrRevisionChange() {
        val guard = LauncherMusicStateGuard()

        val first = guard.applySnapshot(snap(epoch = 2, track = 10, seq = 1, title = "T1", coverRev = 1))
        val keyOld = first.coverKeyToFetch!!
        assertTrue(guard.markCoverFetchStarted(keyOld))

        // 同曲封面版本升级到 2，旧版本 1 返回后必须丢弃
        val second = guard.applySnapshot(snap(epoch = 2, track = 10, seq = 2, title = "T1", coverRev = 2))
        assertTrue(second.accepted)
        assertFalse(guard.commitCover(keyOld).accepted)
        assertNull(guard.appliedCoverKey)

        // 新版本 2 可以正常写入，随后同曲仅进度更新（seq=3）应保留已有封面
        val keyNew = second.coverKeyToFetch!!
        assertTrue(guard.commitCover(keyNew).accepted)
        val progress = guard.applySnapshot(snap(epoch = 2, track = 10, seq = 3, title = "T1", coverRev = 2))
        assertTrue(progress.accepted)
        assertFalse(progress.clearOldCover)
        assertNull(progress.coverKeyToFetch)
        assertEquals(keyNew, guard.appliedCoverKey)
    }

    @Test
    fun sourceEpochSwitchClearsOldAssetsAndHandlesRestartReset() {
        val guard = LauncherMusicStateGuard()

        guard.applySnapshot(snap(epoch = 10, track = 50, seq = 120, title = "OldProc", coverRev = 5, lyricsRev = 4))
        assertTrue(guard.commitCover(MusicContentKey(10, 50, 5)).accepted)
        assertTrue(guard.applyLyrics(10, 50, 4, longArrayOf(1000L), arrayOf("old lyric")).accepted)

        // 较旧 sourceEpoch 必须拒收
        assertFalse(guard.applySnapshot(snap(epoch = 9, track = 999, seq = 999, title = "Ancient")).accepted)
        assertEquals("OldProc", guard.snapshot.title)

        // 新 sourceEpoch=11 即使 track/seq 重置为 1，也必须接受并立即清掉旧进程封面与歌词
        val restarted = guard.applySnapshot(snap(epoch = 11, track = 1, seq = 1, title = "NewProc", coverRev = 1, lyricsRev = 1))
        assertTrue(restarted.accepted)
        assertTrue(restarted.clearOldCover)
        assertTrue(guard.lyrics.isEmpty())
        assertNull(guard.appliedCoverKey)
        assertEquals("NewProc", guard.snapshot.title)
        assertFalse(guard.commitCover(MusicContentKey(10, 50, 5)).accepted)
    }

    @Test
    fun disconnectClearsAllSlotsAndAllowsFreshSession() {
        val guard = LauncherMusicStateGuard()

        guard.applySnapshot(snap(epoch = 5, track = 8, seq = 9, title = "PlayingNow", coverRev = 2, lyricsRev = 3))
        assertTrue(guard.commitCover(MusicContentKey(5, 8, 2)).accepted)
        assertTrue(guard.applyLyrics(5, 8, 3, longArrayOf(0L), arrayOf("line")).accepted)
        val versionBefore = guard.stateVersion

        val reset = guard.resetOnDisconnect("binder_died")
        assertTrue(reset.clearOldCover)
        assertTrue(reset.stateVersion > versionBefore)
        assertFalse(guard.snapshot.bridgeAvailable)
        assertEquals("binder_died", guard.snapshot.unavailableReason)
        assertFalse(guard.snapshot.hasTrack)
        assertTrue(guard.lyrics.isEmpty())
        assertNull(guard.appliedCoverKey)

        // 断连后旧歌词/封面回调不得写入
        assertFalse(guard.applyLyrics(5, 8, 4, longArrayOf(0L), arrayOf("stale")).accepted)
        assertFalse(guard.commitCover(MusicContentKey(5, 8, 2)).accepted)

        // 重连后哪怕桌面重启导致 epoch 更小也能重新建链
        val reconnected = guard.applySnapshot(snap(epoch = 1, track = 1, seq = 1, title = "AfterReconnect"))
        assertTrue(reconnected.accepted)
        assertTrue(guard.snapshot.bridgeAvailable)
        assertEquals("AfterReconnect", guard.snapshot.title)
    }

    @Test
    fun lyricsBoundaryTruncationCapsLinesAndChars() {
        val times = LongArray(300) { idx -> (300 - idx).toLong() * 100L }
        val texts = Array(300) { idx ->
            when (idx) {
                0 -> "  " // 空白行跳过
                1 -> "A".repeat(140) + "\nLineBreak"
                else -> "L$idx-" + "字".repeat(120)
            }
        }
        val guard = LauncherMusicStateGuard()
        guard.applySnapshot(snap(epoch = 1, track = 1, seq = 1, title = "LongLyrics", lyricsRev = 1))
        val res = guard.applyLyrics(1, 1, 1, times, texts)
        assertTrue(res.accepted)
        assertEquals(LauncherMusicStateGuard.MAX_LYRIC_LINES, guard.lyrics.size)
        for (i in 0 until guard.lyrics.size) {
            val line = guard.lyrics[i]
            assertTrue("Line length exceeded 96: ${line.text.length}", line.text.length <= LauncherMusicStateGuard.MAX_LYRIC_LINE_CHARS)
            assertFalse(line.text.contains('\n'))
            assertFalse(line.text.contains('\r'))
            if (i > 0) {
                assertTrue(guard.lyrics[i - 1].timeMs <= line.timeMs)
            }
        }
    }

    @Test
    fun lyricsArrivingBeforeSnapshotUpdatePreservesMatchingRevision() {
        val guard = LauncherMusicStateGuard()
        guard.applySnapshot(snap(epoch = 1, track = 2, seq = 1, title = "T", lyricsRev = 1))
        assertTrue(guard.applyLyrics(1, 2, 2, longArrayOf(0L), arrayOf("v2-lyric")).accepted)
        val syncSnap = guard.applySnapshot(snap(epoch = 1, track = 2, seq = 2, title = "T", lyricsRev = 2))
        assertTrue(syncSnap.accepted)
        assertEquals(1, guard.lyrics.size)
        assertEquals("v2-lyric", guard.lyrics.first().text)

        // 若快照推进到更高版本 3，则清空旧版本 2 歌词
        val nextSnap = guard.applySnapshot(snap(epoch = 1, track = 2, seq = 3, title = "T", lyricsRev = 3))
        assertTrue(nextSnap.accepted)
        assertTrue(guard.lyrics.isEmpty())
    }
}
