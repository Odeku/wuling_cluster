package org.wulingcluster.protocol

/** 平台仅存取已确认的循环；候选页码和按键历史都不跨连接。 */
interface PageCycleStore {
    fun read(key: String): String?
    fun write(key: String, value: String)
}

/** XG10 只上报四位页码，没有方向或总页数。 */
internal class InstrumentPageTracker(private val store: PageCycleStore? = null) {
    private var cycle = TargetRegistry.pageCycle
    private var activeKey: String? = null
    private var saved: List<Int>? = null
    private val history = ArrayList<Int>(2 * PAGE_COUNT)

    // 默认五页只是方向推断的初值。只有已确认的缓存才能作为扩展页证据。
    val hasSavedExtendedCycle: Boolean
        get() = saved != null && saved != TargetRegistry.f510cEvPages

    /** 仅在建立起点时读取当前车型、动力、软件号对应的缓存。 */
    fun observe(previous: Int?, current: Int, threePages: Boolean, cacheKey: String? = null): Int? {
        if (previous == null) {
            history.clear()
            activeKey = cacheKey
            saved = cacheKey?.let(::readCycle)
            cycle = saved ?: if (threePages) TargetRegistry.f510cEvPages else TargetRegistry.pageCycle
        }
        if (current == previous) return null
        if (current !in 0 until PAGE_COUNT) {
            history.clear()
            return null
        }

        confirmedCycle(current)?.let {
            cycle = it
            if (it != saved) activeKey?.let { key -> saveCycle(key, cycle) }
        }
        if (history.size == 2 * PAGE_COUNT) history.removeAt(0)
        history.add(current)
        if (previous == null) return null

        val direction = TargetRegistry.pageDirection(previous, current, cycle)
        if (direction != null || !threePages || cycle != TargetRegistry.f510cEvPages) return direction

        // 同为纯电 F510C 的五页版本，首次经过已知扩展页即生效，不用等两轮。
        return TargetRegistry.pageDirection(previous, current)?.also { cycle = TargetRegistry.pageCycle }
    }

    private fun readCycle(key: String): List<Int>? {
        val raw = try {
            store?.read(key) ?: return null
        } catch (_: RuntimeException) {
            return null
        }
        if (raw.length > 3 * PAGE_COUNT) return null
        val pages = raw.split(',').map { it.toIntOrNull() ?: return null }
        if (pages.size !in 3..PAGE_COUNT || pages.any { it !in 0 until PAGE_COUNT }) return null
        return canonicalCycle(pages)?.takeIf { it.joinToString(",") == raw }
    }

    private fun saveCycle(key: String, pages: List<Int>) {
        try {
            store?.write(key, pages.joinToString(",")) ?: return
            saved = pages
        } catch (_: RuntimeException) {
            // 保留本次学习结果。存储不可用时不要中断车况或在每次按键时重试。
            activeKey = null
        }
    }

    /** 连续两次完整同向绕行才接受新顺序。跳帧、临时页面和折返不构成有效循环。 */
    private fun confirmedCycle(current: Int): List<Int>? {
        val start = history.lastIndexOf(current)
        val size = history.size - start
        if (size < 3 || start < size) return null
        val lap = history.subList(start, history.size)
        if (lap != history.subList(start - size, start)) return null
        return canonicalCycle(lap)
    }

    private fun canonicalCycle(lap: List<Int>): List<Int>? {
        val size = lap.size
        if (lap.distinct().size != size) return null
        // 新增页码可以插在任意位置。至少三个已知页面按原来的相对顺序出现，才可区分正反。
        val known = TargetRegistry.pageCycle
        val anchors = known.filter { it in lap }
        if (anchors.size < 3) return null
        val origin = lap.indexOf(anchors.first())
        for (step in listOf(1, -1)) {
            val ordered = List(size) { lap[(origin + it * step + size) % size] }
            if (ordered.filter { it in known } == anchors) return ordered
        }
        return null
    }

    companion object {
        private const val PAGE_COUNT = 16
        private val versionPattern = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,18}")

        fun cacheKey(modelId: String, powertrainCode: Int, swVersion: String): String? {
            val target = TargetRegistry.byId(modelId) ?: return null
            val version = swVersion.trim(' ')
            if (powertrainCode !in 0..1 || !versionPattern.matches(version)) return null
            if (version.none(Char::isDigit) || version.all { it == '0' || it == '.' }) return null
            val detected = TargetRegistry.detectBySw(version)
            if (detected != null && detected != target) return null
            return "page_cycle_v1_${target.id}_${powertrainCode}_$version"
        }
    }
}
