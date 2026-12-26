package org.wulingcluster.hub.flyscreen

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

enum class MockOffsetPhase {
    ACQUIRING,
    ACTIVE,
    RESTORING,
}

/**
 * 持久化记录 VIRTUAL_DISPLAY_MOCK_OFFSET 夺权状态，精确区分“原值不存在”与 `"0"` / `"13"`。
 * pendingValue 用于保护重建覆盖 writtenValue 瞬间发生崩溃后的自检恢复。
 */
data class MockOffsetRecord(
    val ownerSession: String,
    val originalPresent: Boolean,
    val originalValue: String?,
    val writtenValue: String,
    val pendingValue: String? = null,
    val displayId: Int,
    val lifecyclePhase: MockOffsetPhase,
) {
    fun matchesCurrentValue(value: String): Boolean =
        value == writtenValue || (pendingValue != null && value == pendingValue)
}

data class SettingReadResult(
    val ok: Boolean,
    val exists: Boolean,
    val value: String?,
)

interface MockOffsetPersistence {
    fun load(): MockOffsetRecord?
    fun save(record: MockOffsetRecord): Boolean
    fun clear(): Boolean
}

interface MockOffsetSettingsGateway {
    fun readGlobal(key: String): SettingReadResult
    fun putGlobal(key: String, value: String): Boolean
    fun deleteGlobal(key: String): Boolean
}

enum class MockOffsetAcquireResult {
    ACQUIRED,
    CONFLICT_EXTERNAL_MODIFICATION,
    ERROR,
}

/**
 * VIRTUAL_DISPLAY_MOCK_OFFSET 所有权与跨死亡恢复治理器：
 * 1) 仅首次夺权记录原值，同会话/重建先复核当前值仍归属本会话，且绝不覆盖 originalPresent/originalValue；
 * 2) 恢复前强制回读当前 settings，仅仍等于本组件 writtenValue/pendingValue 才还原（外部篡改绝不盲覆）；
 * 3) 启动前调用 cleanupStaleOnStartup() 清理上次崩溃残留；空输出/异常输出一律视为读取失败并保留记录。
 */
class MockOffsetOwnershipStore(
    private val persistence: MockOffsetPersistence,
    private val settings: MockOffsetSettingsGateway,
    private val key: String = FlyScreenProtocol.VD_MOCK_OFFSET_KEY,
    private val onLog: (String) -> Unit = {},
) {
    private val lock = Any()

    fun currentRecord(): MockOffsetRecord? = synchronized(lock) { persistence.load() }

    fun hasPendingRecord(): Boolean = synchronized(lock) { persistence.load() != null }

    fun cleanupStaleOnStartup(): Boolean = synchronized(lock) {
        val stale = persistence.load() ?: return true
        onLog(
            "flyscreen: 检测到上次残留 $key 所有权记录(session=${stale.ownerSession}, " +
                "written=${stale.writtenValue}, phase=${stale.lifecyclePhase})，执行启动恢复",
        )
        restoreIfOwnedLocked("startup_recovery")
    }

    fun acquire(ownerSession: String, displayId: Int): Boolean =
        acquireChecked(ownerSession, displayId) == MockOffsetAcquireResult.ACQUIRED

    fun acquireChecked(ownerSession: String, displayId: Int): MockOffsetAcquireResult = synchronized(lock) {
        val offset = displayId - 2
        if (offset < 0 || ownerSession.isBlank()) {
            onLog("flyscreen: 拒绝非法 $key 夺权参数 displayId=$displayId")
            return MockOffsetAcquireResult.ERROR
        }
        val newValue = offset.toString()
        val existing = persistence.load()
        val current = settings.readGlobal(key)
        if (!current.ok) {
            onLog("flyscreen: 读取 $key 当前值失败，中止夺权")
            return MockOffsetAcquireResult.ERROR
        }

        val acquiringRecord = if (existing == null) {
            MockOffsetRecord(
                ownerSession = ownerSession,
                originalPresent = current.exists,
                originalValue = if (current.exists) current.value else null,
                writtenValue = newValue,
                pendingValue = newValue,
                displayId = displayId,
                lifecyclePhase = MockOffsetPhase.ACQUIRING,
            )
        } else {
            // 重建场景：先复核当前全局值仍属于本会话，外部篡改/删除严禁覆盖并立即释放旧记录
            val actualValue = current.value
            val stillOwned = current.exists && actualValue != null && existing.matchesCurrentValue(actualValue)
            if (!stillOwned) {
                onLog(
                    "flyscreen: 重建复核发现 $key 已被外部修改(expected=${existing.writtenValue}" +
                        "${if (existing.pendingValue != null) "/${existing.pendingValue}" else ""}, " +
                        "actual=${formatRead(current)})，拒绝覆盖并释放旧记录",
                )
                persistence.clear()
                return MockOffsetAcquireResult.CONFLICT_EXTERNAL_MODIFICATION
            }
            // 复核通过：保留首次夺权记录的 originalPresent / originalValue
            existing.copy(
                ownerSession = ownerSession,
                pendingValue = newValue,
                displayId = displayId,
                lifecyclePhase = MockOffsetPhase.ACQUIRING,
            )
        }

        if (!persistence.save(acquiringRecord)) {
            onLog("flyscreen: 持久化 $key 所有权记录失败，中止写入")
            return MockOffsetAcquireResult.ERROR
        }

        if (!settings.putGlobal(key, newValue)) {
            onLog("flyscreen: 写入 $key=$newValue 失败，保留所有权记录待恢复校验")
            return MockOffsetAcquireResult.ERROR
        }
        val verify = settings.readGlobal(key)
        if (!verify.ok || !verify.exists || verify.value != newValue) {
            onLog("flyscreen: 回读校验 $key=$newValue 不一致(actual=${formatRead(verify)})")
            return MockOffsetAcquireResult.ERROR
        }

        val activeRecord = acquiringRecord.copy(
            writtenValue = newValue,
            pendingValue = null,
            lifecyclePhase = MockOffsetPhase.ACTIVE,
        )
        if (!persistence.save(activeRecord)) {
            onLog("flyscreen: 更新 $key ACTIVE 状态落盘失败")
            return MockOffsetAcquireResult.ERROR
        }
        onLog(
            "flyscreen: 已夺权 $key=$newValue (displayId=$displayId, " +
                "orig=${if (activeRecord.originalPresent) activeRecord.originalValue else "<absent>"})",
        )
        return MockOffsetAcquireResult.ACQUIRED
    }

    fun restoreIfOwned(reason: String = "stop"): Boolean = synchronized(lock) {
        restoreIfOwnedLocked(reason)
    }

    private fun restoreIfOwnedLocked(reason: String): Boolean {
        val record = persistence.load() ?: return true
        val current = settings.readGlobal(key)
        if (!current.ok) {
            onLog("flyscreen: 恢复 $key($reason) 时读取当前值失败，保留记录待下次重试")
            return false
        }

        val actualValue = current.value
        val stillOwned = current.exists && actualValue != null && record.matchesCurrentValue(actualValue)
        if (!stillOwned) {
            onLog(
                "flyscreen: $key 已被外部变更(expected=${record.writtenValue}" +
                    "${if (record.pendingValue != null) "/${record.pendingValue}" else ""}, " +
                    "actual=${formatRead(current)})，跳过覆盖并释放记录($reason)",
            )
            return persistence.clear()
        }

        persistence.save(record.copy(lifecyclePhase = MockOffsetPhase.RESTORING))

        val restoredOk = if (!record.originalPresent) {
            if (!settings.deleteGlobal(key)) {
                false
            } else {
                val after = settings.readGlobal(key)
                after.ok && !after.exists
            }
        } else {
            val orig = record.originalValue.orEmpty()
            if (!settings.putGlobal(key, orig)) {
                false
            } else {
                val after = settings.readGlobal(key)
                after.ok && after.exists && after.value == orig
            }
        }

        if (!restoredOk) {
            onLog("flyscreen: 恢复 $key($reason) 回读验证失败，保留记录待下次重试")
            return false
        }
        onLog(
            "flyscreen: 已恢复 $key($reason) -> " +
                if (record.originalPresent) record.originalValue else "<absent>",
        )
        return persistence.clear()
    }

    private fun formatRead(res: SettingReadResult): String {
        if (!res.ok) return "<read_error>"
        return if (res.exists) res.value.orEmpty() else "<absent>"
    }

    companion object {
        fun parseSettingsGetOutput(rawOutput: String): SettingReadResult {
            val trimmed = rawOutput.trim()
            if (trimmed.isEmpty() ||
                trimmed.contains('\n') ||
                trimmed.contains('\r') ||
                trimmed.contains("Exception", ignoreCase = true) ||
                trimmed.contains("Error", ignoreCase = true) ||
                trimmed.contains("Failure", ignoreCase = true) ||
                trimmed.contains("Permission Denial", ignoreCase = true) ||
                trimmed.contains("not found", ignoreCase = true)
            ) {
                return SettingReadResult(ok = false, exists = false, value = null)
            }
            if (trimmed == "null") {
                return SettingReadResult(ok = true, exists = false, value = null)
            }
            return SettingReadResult(ok = true, exists = true, value = trimmed)
        }
    }
}

/**
 * 原子文件持久化实现（无 org.json 依赖，真机与纯 JVM 单测行为完全一致）。
 */
class AtomicFileMockOffsetPersistence(
    private val file: File,
) : MockOffsetPersistence {
    override fun load(): MockOffsetRecord? {
        if (!file.isFile) return null
        return try {
            val map = LinkedHashMap<String, String>()
            file.readText(StandardCharsets.UTF_8).lineSequence().forEach { line ->
                val eq = line.indexOf('=')
                if (eq > 0) {
                    map[line.substring(0, eq)] = unescape(line.substring(eq + 1))
                }
            }
            val ownerSession = map["ownerSession"] ?: return null
            val originalPresent = map["originalPresent"]?.toBooleanStrictOrNull() ?: return null
            val originalValue = if (originalPresent) map["originalValue"].orEmpty() else null
            val writtenValue = map["writtenValue"] ?: return null
            val pendingPresent = map["pendingPresent"]?.toBooleanStrictOrNull() ?: false
            val pendingValue = if (pendingPresent) map["pendingValue"] else null
            val displayId = map["displayId"]?.toIntOrNull() ?: return null
            val phase = map["lifecyclePhase"]?.let { runCatching { MockOffsetPhase.valueOf(it) }.getOrNull() }
                ?: return null
            MockOffsetRecord(
                ownerSession = ownerSession,
                originalPresent = originalPresent,
                originalValue = originalValue,
                writtenValue = writtenValue,
                pendingValue = pendingValue,
                displayId = displayId,
                lifecyclePhase = phase,
            )
        } catch (_: Throwable) {
            null
        }
    }

    override fun save(record: MockOffsetRecord): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) return false
        val sb = StringBuilder()
        sb.append("ownerSession=").append(escape(record.ownerSession)).append('\n')
        sb.append("originalPresent=").append(record.originalPresent).append('\n')
        if (record.originalPresent) {
            sb.append("originalValue=").append(escape(record.originalValue.orEmpty())).append('\n')
        }
        sb.append("writtenValue=").append(escape(record.writtenValue)).append('\n')
        sb.append("pendingPresent=").append(record.pendingValue != null).append('\n')
        if (record.pendingValue != null) {
            sb.append("pendingValue=").append(escape(record.pendingValue)).append('\n')
        }
        sb.append("displayId=").append(record.displayId).append('\n')
        sb.append("lifecyclePhase=").append(record.lifecyclePhase.name).append('\n')

        val tmp = File(parent ?: File("."), "${file.name}.tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        } catch (_: Throwable) {
            tmp.delete()
            false
        }
    }

    override fun clear(): Boolean {
        return try {
            !file.exists() || file.delete()
        } catch (_: Throwable) {
            false
        }
    }

    private fun escape(raw: String): String = raw
        .replace("\\", "\\\\")
        .replace("\n", "\\n")
        .replace("\r", "\\r")

    private fun unescape(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                when (raw[i + 1]) {
                    '\\' -> out.append('\\')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    else -> out.append(raw[i + 1])
                }
                i += 2
            } else {
                out.append(ch)
                i++
            }
        }
        return out.toString()
    }
}

/**
 * 基于本机 127.0.0.1:5557 ADB 通道的 global settings 读写网关。
 */
internal class AdbMockOffsetSettingsGateway(
    private val adbClient: LocalAdb5557Client,
) : MockOffsetSettingsGateway {
    override fun readGlobal(key: String): SettingReadResult {
        if (!KEY_REGEX.matches(key)) return SettingReadResult(ok = false, exists = false, value = null)
        return try {
            val out = adbClient.execCommand("settings get global $key", 4_000L)
            MockOffsetOwnershipStore.parseSettingsGetOutput(out)
        } catch (_: Throwable) {
            SettingReadResult(ok = false, exists = false, value = null)
        }
    }

    override fun putGlobal(key: String, value: String): Boolean {
        if (!KEY_REGEX.matches(key) || !VALUE_REGEX.matches(value)) return false
        return try {
            val out = adbClient.execCommand("settings put global $key $value", 4_000L)
            !hasErrorText(out)
        } catch (_: Throwable) {
            false
        }
    }

    override fun deleteGlobal(key: String): Boolean {
        if (!KEY_REGEX.matches(key)) return false
        return try {
            val out = adbClient.execCommand("settings delete global $key", 4_000L)
            !hasErrorText(out)
        } catch (_: Throwable) {
            false
        }
    }

    private fun hasErrorText(out: String): Boolean =
        out.contains("Exception", ignoreCase = true) ||
            out.contains("Error", ignoreCase = true) ||
            out.contains("Failure", ignoreCase = true)

    companion object {
        private val KEY_REGEX = Regex("^[A-Za-z0-9_.-]{1,64}$")
        private val VALUE_REGEX = Regex("^-?[0-9]{1,9}$")
    }
}
