package org.wulingcluster.hub

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import org.wulingcluster.protocol.*
import org.wulingcluster.theme.TargetProfile

interface PlatformAdapter {
    val profile: TargetProfile

    /** 多固件车型档案：TargetRegistry.AUTO 或具体 InstrumentTarget.id。 */
    val targetSelection: String get() = TargetRegistry.AUTO
    fun selectTarget(id: String) {}

    fun connect(listener: VehicleAdapterListener): VehicleAdapter

    fun folders(kind: String): List<File>

    val leftOverlayDp: Int
    val topOverlayDp: Int
}

class AndroidHeadUnit(private val context: Context) : PlatformAdapter {
    private val prefs = context.getSharedPreferences("wuling_hub_multi_target", Context.MODE_PRIVATE)

    override var targetSelection: String
        get() {
            val v = prefs.getString("target_id", TargetRegistry.AUTO) ?: TargetRegistry.AUTO
            return TargetRegistry.byId(v)?.id ?: TargetRegistry.AUTO
        }
        set(value) {
            val normalized = TargetRegistry.byId(value)?.id ?: TargetRegistry.AUTO
            prefs.edit().putString("target_id", normalized).apply()
        }

    override fun selectTarget(id: String) {
        targetSelection = id
    }

    // 一个 App 适配多个 XG10 仪表固件：三款目标同为 1280×480、分页 [0,1,2,4,5]、45 项灯位表。
    override val profile: TargetProfile
        get() {
            val t = TargetRegistry.byId(targetSelection)
            return TargetProfile(
                id = t?.id ?: "MULTI_XG10",
                width = 1280,
                height = 480,
                pages = TargetRegistry.pages(t),
                lamps = TargetRegistry.lampLabels(),
            )
        }

    override fun connect(listener: VehicleAdapterListener) =
        F510sAdapter(
            listener = listener,
            elapsedMs = android.os.SystemClock::elapsedRealtime,
            targetSelection = { targetSelection },
        )

    override val leftOverlayDp: Int
        get() = if (android.os.Build.MODEL == "spm8666p2_64_car") 144 else 0

    override val topOverlayDp: Int
        get() =
            when (android.os.Build.MODEL) {
                "spm8666p2_64_car" -> 96
                "spm8666p2_64_mce" -> 64
                else -> 0
            }

    @Suppress("DEPRECATION")
    override fun folders(kind: String): List<File> {
        val sub = if (kind == "themes") "import_themes" else "import_assets/$kind"
        val dirs = mutableListOf<File>()
        for (base in context.getExternalFilesDirs(null).filterNotNull() + context.filesDir) {
            dirs += File(base, sub).apply { mkdirs() }
        }
        dirs += File(Environment.getExternalStorageDirectory(), "WulingCluster/$kind")
        dirs += Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        context
            .getSystemService(StorageManager::class.java)
            .storageVolumes
            .filter { it.isRemovable }
            .forEach { volume ->
                val root =
                    if (android.os.Build.VERSION.SDK_INT >= 30) volume.directory
                    else volume.uuid?.let { File("/storage", it) }
                if (root != null) {
                    dirs += root
                    dirs += File(root, "WulingCluster/$kind")
                }
            }
        return dirs.distinct()
    }
}
