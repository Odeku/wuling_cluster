package org.wulingcluster.hub.music

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherMusicBridgePolicyTest {

    @Test
    fun notFoundEntersSilentStandbyWithoutSchedulingReconnectAndLogsOncePerCycle() {
        val policy = MusicBridgeReconnectPolicy()

        val first = policy.onFailure(MusicBridgeFailureKind.NOT_FOUND)
        assertFalse(first.shouldScheduleReconnect)
        assertNull(first.delayMs)
        assertTrue(first.shouldLog)
        assertEquals("info", first.logLevel)
        assertTrue(first.waitForPackageInstall)

        // 同一未安装待机周期内不再重复刷日志，也不调度定时重连
        val second = policy.onFailure(MusicBridgeFailureKind.NOT_FOUND)
        assertFalse(second.shouldScheduleReconnect)
        assertNull(second.delayMs)
        assertFalse(second.shouldLog)
        assertTrue(second.waitForPackageInstall)

        // 显式重试或重启复位后，若仍未安装仅再记录一次静默待机日志
        policy.reset()
        val afterReset = policy.onFailure(MusicBridgeFailureKind.NOT_FOUND)
        assertFalse(afterReset.shouldScheduleReconnect)
        assertNull(afterReset.delayMs)
        assertTrue(afterReset.shouldLog)
        assertTrue(afterReset.waitForPackageInstall)
    }

    @Test
    fun bindFailedAndDisconnectedPreserveExponentialBackoffAndResetOnConnect() {
        val policy = MusicBridgeReconnectPolicy()

        val d1 = policy.onFailure(MusicBridgeFailureKind.BIND_FAILED)
        assertTrue(d1.shouldScheduleReconnect)
        assertEquals(2_000L, d1.delayMs)
        assertTrue(d1.shouldLog)
        assertFalse(d1.waitForPackageInstall)

        val d2 = policy.onFailure(MusicBridgeFailureKind.DISCONNECTED)
        assertTrue(d2.shouldScheduleReconnect)
        assertEquals(5_000L, d2.delayMs)

        val d3 = policy.onFailure(MusicBridgeFailureKind.DISCONNECTED)
        assertTrue(d3.shouldScheduleReconnect)
        assertEquals(15_000L, d3.delayMs)

        // 上限封顶在 15s
        val d4 = policy.onFailure(MusicBridgeFailureKind.BIND_FAILED)
        assertTrue(d4.shouldScheduleReconnect)
        assertEquals(15_000L, d4.delayMs)

        // 连接成功后退避归零
        policy.onConnected()
        val afterConnect = policy.onFailure(MusicBridgeFailureKind.DISCONNECTED)
        assertTrue(afterConnect.shouldScheduleReconnect)
        assertEquals(2_000L, afterConnect.delayMs)
    }

    @Test
    fun notFoundAfterTransientDisconnectStopsLoopAndResetsBackoff() {
        val policy = MusicBridgeReconnectPolicy()

        assertEquals(2_000L, policy.onFailure(MusicBridgeFailureKind.DISCONNECTED).delayMs)
        assertEquals(5_000L, policy.onFailure(MusicBridgeFailureKind.DISCONNECTED).delayMs)

        // 宿主桌面在断连期间被卸载 -> 立即停掉重连循环，仅记一次静默待机日志
        val notFound = policy.onFailure(MusicBridgeFailureKind.NOT_FOUND)
        assertFalse(notFound.shouldScheduleReconnect)
        assertNull(notFound.delayMs)
        assertTrue(notFound.shouldLog)
        assertTrue(notFound.waitForPackageInstall)

        // 后续重新安装后若遇临时绑定失败，从 2s 重新起算退避
        val retryBind = policy.onFailure(MusicBridgeFailureKind.BIND_FAILED)
        assertTrue(retryBind.shouldScheduleReconnect)
        assertEquals(2_000L, retryBind.delayMs)
    }

    @Test
    fun terminalMismatchAndPermissionFailuresDoNotSchedulePeriodicReconnect() {
        val policy = MusicBridgeReconnectPolicy()

        val sig = policy.onFailure(MusicBridgeFailureKind.SIGNATURE_MISMATCH)
        assertFalse(sig.shouldScheduleReconnect)
        assertNull(sig.delayMs)
        assertEquals("warn", sig.logLevel)
        assertTrue(sig.waitForPackageInstall)

        val proto = policy.onFailure(MusicBridgeFailureKind.PROTOCOL_MISMATCH)
        assertFalse(proto.shouldScheduleReconnect)
        assertNull(proto.delayMs)
        assertEquals("warn", proto.logLevel)
        assertTrue(proto.waitForPackageInstall)

        val perm = policy.onFailure(MusicBridgeFailureKind.PERMISSION_DENIED)
        assertFalse(perm.shouldScheduleReconnect)
        assertNull(perm.delayMs)
        assertEquals("warn", perm.logLevel)
        assertFalse(perm.waitForPackageInstall)
    }

    @Test
    fun packageBroadcastFilterMatchesOnlyTargetLaunchersAndInstallOrReplaceActions() {
        assertTrue(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(
                MusicBridgeReconnectPolicy.ACTION_PACKAGE_ADDED,
                "com.zzh.launcher50s.alpha",
            ),
        )
        assertTrue(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(
                MusicBridgeReconnectPolicy.ACTION_PACKAGE_REPLACED,
                "com.zzh.launcher50s",
            ),
        )
        assertFalse(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(
                MusicBridgeReconnectPolicy.ACTION_PACKAGE_ADDED,
                "com.other.launcher",
            ),
        )
        assertFalse(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(
                "android.intent.action.PACKAGE_REMOVED",
                "com.zzh.launcher50s",
            ),
        )
        assertFalse(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(null, "com.zzh.launcher50s"),
        )
        assertFalse(
            MusicBridgeReconnectPolicy.shouldTriggerReprobeForPackageEvent(
                MusicBridgeReconnectPolicy.ACTION_PACKAGE_ADDED,
                null,
            ),
        )
    }
}
