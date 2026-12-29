package org.wulingcluster.protocol

/** 五连翻只临时查看原车页。计时使用主机单调时钟，重复上报相同页码不能延长停留。 */
internal class OemPagePause {
    private var lastPage = -1
    private var resumeAt = Long.MAX_VALUE
    private var start: VehicleSample? = null
    val active get() = start != null

    fun begin(sample: VehicleSample, now: Long) {
        start = sample
        lastPage = -1
        resumeAt = Long.MAX_VALUE
        observe(sample, now)
    }

    fun observe(sample: VehicleSample, now: Long) {
        val first = start ?: return
        val s = sample.state
        if (sample.generation != first.generation || s.modelId != first.state.modelId ||
            s.swVersion != first.state.swVersion || s.powertrainCode != first.state.powertrainCode
        ) {
            cancel()
            return
        }
        // 收到实际回到原车的车况后再起计，不把关门握手的耗时算进去。
        if (!s.allowDisp && s.dispMode == 0 && s.curPage in 0..15 && s.curPage != lastPage) {
            lastPage = s.curPage
            resumeAt = now + HOLD_MS
        }
    }

    fun due(now: Long) = active && now >= resumeAt

    fun cancel() {
        start = null
    }

    companion object {
        const val HOLD_MS = 5_000L
    }
}

/** 只识别原生手势的证据，不发送关闭命令。控制和车况各自按顺序观测，避免混合两路乱序样本。 */
internal class NativePageBurst {
    private var lastPage = -1
    private val pages = IntArray(5)
    private val ticks = LongArray(5)
    private var count = 0

    fun reset() {
        lastPage = -1
        count = 0
    }

    fun observe(page: Int, tick: Long) {
        if (page !in 0..15) {
            reset()
            return
        }
        if (page == lastPage) return
        if (lastPage >= 0) {
            if (count == pages.size) {
                pages.copyInto(pages, startIndex = 1)
                ticks.copyInto(ticks, startIndex = 1)
                count--
            }
            pages[count] = page
            ticks[count++] = tick
        }
        lastPage = page
    }

    fun matches(page: Int, tick: Long): Boolean {
        if (count != pages.size || lastPage != page) return false
        // 两个端口使用同一仪表毫秒计数，先后到达可能相差一个采样周期。
        if (((ticks.last() - ticks.first()) and 0xffffffffL) > 2_500L ||
            kotlin.math.abs((tick - ticks.last()).toInt().toLong()) > 500L) return false
        var seen = 0
        for (p in pages) seen = seen or (1 shl p)
        return Integer.bitCount(seen) == pages.size
    }
}
