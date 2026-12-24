package org.wulingcluster.hub

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File
import org.wulingcluster.protocol.*
import org.wulingcluster.theme.TargetProfile

interface PlatformAdapter {
    val profile: TargetProfile

    fun connect(listener: VehicleAdapterListener): VehicleAdapter

    fun folders(kind: String): List<File>

    val leftOverlayDp: Int
    val topOverlayDp: Int
}

class AndroidHeadUnit(private val context: Context) : PlatformAdapter {
    override val profile =
        TargetProfile(
            "F510S",
            1280,
            480,
            listOf(0, 1, 2, 4, 5),
            Xg10Protocol.F510S_LAMP_TABLE.associate { it.key to it.label },
        )

    override fun connect(listener: VehicleAdapterListener) = F510sAdapter(listener = listener, elapsedMs = android.os.SystemClock::elapsedRealtime)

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
