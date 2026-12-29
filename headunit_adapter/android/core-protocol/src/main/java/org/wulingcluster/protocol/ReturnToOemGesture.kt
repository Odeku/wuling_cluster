package org.wulingcluster.protocol

/**
 * 只补三页 F510C 的双向切换。普通分页仍由 InstrumentPageTracker 负责。
 * 0→1→2→0→1→2（或反向）已包含三页回绕，不能等普通分页学习满两圈再开始计数。
 * 与 VehicleFreshness 一样，由适配器锁保护。
 */
internal class ReturnToOemGesture {
    private var previous: VehicleSample? = null
    private var device: AdapterDeviceInfo? = null
    private var session: Int? = null
    private var extended = false
    private var direction = 0
    private val ticks = LongArray(5)
    private var count = 0
    private var firedSession: Int? = null
    private var firedAtMs: Long? = null

    fun disconnect() {
        extended = false
        resetSequence()
    }

    fun resetSequence() {
        previous = null
        count = 0
    }

    /** fullSession 仅在全屏会话已确认、显示许可和动画状态均就绪时非空。 */
    fun observe(
        sample: VehicleSample,
        info: AdapterDeviceInfo,
        fullSession: Int?,
        savedExtendedCycle: Boolean,
        fromOem: Boolean = false,
    ): Boolean {
        val state = sample.state
        val page = state.curPage
        // 原车界面或启动阶段看到的扩展页也有效，不能在短暂超时、换档案或切主题后遗忘。
        if (savedExtendedCycle || page in 3..15) extended = true
        val eligible = if (fromOem) {
            fullSession == null && !state.allowDisp && state.dispMode == 0
        } else {
            fullSession != null && fullSession != firedSession && state.animDone && state.allowDisp && state.dispMode == 2
        }
        if (extended || !eligible || page !in 0..2 ||
            state.modelId != "F510C" || info.modelId != state.modelId ||
            (state.powertrainCode != 0 && state.powertrainCode != 1)
        ) {
            resetSequence()
            return false
        }

        val old = previous
        previous = sample
        if (old == null || old.generation != sample.generation || fullSession != session ||
            device != info || old.state.swVersion != state.swVersion ||
            old.state.powertrainCode != state.powertrainCode
        ) {
            device = info
            session = fullSession
            count = 0
            return false
        }
        if (old.state.curPage == page) return false
        val step = TargetRegistry.pageDirection(old.state.curPage, page, threePages = true)
        if (step == null || !confirmedModel(info, state.swVersion) ||
            firedAtMs?.let { sample.receivedAtMs - it < COOLDOWN_MS } == true
        ) {
            count = 0
            return false
        }
        if (direction != step) {
            direction = step
            count = 0
        }
        // 仪表的无符号毫秒计数可回绕；用原始时间避免 TCP 积压后集中到达造成误判。
        if (count == ticks.size) {
            ticks.copyInto(ticks, startIndex = 1)
            count--
        }
        ticks[count++] = state.uptimeMs
        if (count < ticks.size || ((state.uptimeMs - ticks[0]) and 0xffffffffL) > WINDOW_MS) return false
        firedSession = fullSession
        firedAtMs = sample.receivedAtMs
        resetSequence()
        return true
    }

    /** 单靠用户选择 F510C 不足以启用手势，声明和软件号冲突时也禁用。 */
    private fun confirmedModel(info: AdapterDeviceInfo, software: String): Boolean {
        val model = TargetRegistry.detectBySw(software)
        if (model != null && model != InstrumentTarget.F510C) return false
        if (info.detectedBy != DEVICE_INFO_SOURCE) return model == InstrumentTarget.F510C
        val declared = TargetRegistry.detectBySw(info.swVersion)
        return declared == null || declared == InstrumentTarget.F510C
    }

    private companion object {
        const val WINDOW_MS = 2500L
        const val COOLDOWN_MS = 1000L
    }
}
