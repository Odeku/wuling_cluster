package org.wulingcluster.protocol

import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test
import org.wulingcluster.sdk.ClusterTopics
import org.wulingcluster.sdk.StandardVehicleState

class ClientWriterTest {
    @Test
    fun oneWriterKeepsLatestStateBetweenOrderedEvents() {
        val scheduled = mutableListOf<Runnable>()
        val writer = ClientWriter(Executor { scheduled.add(it) }) { fail("unexpected disconnect") }
        val history = mutableListOf<Int>()
        repeat(50) { value -> writer.post(snapshot = true) { history.add(value) } }
        writer.post { history.add(-1) }
        repeat(60) { value -> writer.post(snapshot = true) { history.add(value) } }
        assertEquals(1, scheduled.size)
        assertTrue(history.isEmpty())
        scheduled.single().run()
        assertEquals(listOf(49, -1, 59), history)
        writer.post { fail() }
        writer.close()
        scheduled.last().run()
    }

    @Test
    fun slowPeerIsBoundedAndOtherPeersMakeProgress() {
        val pending = mutableListOf<Runnable>()
        var closed = 0
        val blocked = ClientWriter(Executor { pending.add(it) }) { closed++ }
        val live = ClientWriter(Executor { it.run() }) { fail() }
        var count = 0
        repeat(50) {
            blocked.post { fail() }
            live.post(snapshot = true) { count++ }
        }
        assertEquals(50, count)
        assertEquals(2, pending.size)
        pending.forEach { it.run() }
        assertEquals(1, closed)
    }

    @Test
    fun rateLimitUsesLastDeliveryAndPartialSubscriptionsIgnoreOtherTopics() {
        val s = StandardVehicleState()
        val sub = TopicFilter(ClusterTopics.LAMPS, 10)
        assertTrue(sub.accepts(s, 0))
        val changed = s.copy(activeLamps = listOf("turn_left"))
        assertFalse(sub.accepts(changed, 40))
        assertTrue(sub.accepts(changed, 100))
        assertFalse(sub.accepts(changed.copy(uptimeMs = 2010, speedKmh = 42), 2010))
        assertTrue(sub.accepts(changed.copy(faultPopupId = 1), 2110))
        val tires = TopicFilter(ClusterTopics.TPMS, 20)
        assertTrue(tires.accepts(s, 0))
        assertFalse(tires.accepts(s.copy(tireKpa = s.tireKpa.copyOf()), 60))
        assertTrue(tires.accepts(s.copy(tireKpa = intArrayOf(204, 200, 200, 210)), 70))
        val all = TopicFilter(ClusterTopics.ALL, 20)
        assertTrue(all.accepts(s, 0))
        assertFalse(all.accepts(s.copy(uptimeMs = 100), 100))
        assertTrue(all.accepts(s.copy(uptimeMs = 1000), 1000))
        all.reset()
        assertTrue(all.accepts(s, 1001))
    }
}
