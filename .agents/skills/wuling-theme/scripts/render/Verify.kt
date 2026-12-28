package local

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import org.wulingcluster.protocol.TargetRegistry
import org.wulingcluster.sdk.*
import org.wulingcluster.theme.*
import java.io.File

/** Simulated inputs for the actual project renderer. No vehicle or device connection. */
object Verify {
    private const val WIDTH = 1280
    private const val HEIGHT = 480
    private val models = listOf("MULTI_XG10", "F510C", "F510S")
    private fun profile(model: String) = TargetProfile(
        model, WIDTH, HEIGHT, TargetRegistry.pages(TargetRegistry.byId(model)), TargetRegistry.lampLabels()
    )

    private fun property(key: String) = requireNotNull(System.getProperty(key)) { "Missing property $key" }
    private val output = File(property("shots"))
    private val icons = object : ClusterIconProvider {
        private val root = File(property("icons")).canonicalFile
        override fun loadIcon(fileName: String): Bitmap? {
            val icon = File(root, fileName).canonicalFile
            return if (icon.startsWith(root) && icon.isFile) BitmapFactory.decodeFile(icon.path) else null
        }
    }

    private val playback = L31MusicRenderState(
        snapshot = L31MusicSnapshot(
            title = "沿江的风", artist = "本地演示", playbackState = L31MusicSnapshot.PLAYBACK_PLAYING,
            hasTrack = true, bridgeAvailable = true, durationMs = 189000, positionMs = 56000,
            positionCapturedElapsedMs = 1000, lyricsRevision = 1
        ),
        lyrics = listOf(
            L31LyricLine(48000, "橙色的天桥在身后"),
            L31LyricLine(55000, "风把云吹向了远方"),
            L31LyricLine(65000, "落日倒映在江面上")
        ),
        stateVersion = 1
    )
    private val source = object : L31MusicDataSource {
        override fun snapshotMusic() = playback
        override fun musicStateVersion() = 1L
    }
    private val guide = NavGuideData(
        curRoadName = "云杉路", nextRoadName = "银杏大道", turnIcon = 2, segRemainDis = 320,
        limitedSpeed = 80, routeRemainDis = 7300, routeRemainTime = 780, etaText = "16:56"
    )
    private val route = ClusterNavSnapshot(mode = NavMode.NAVIGATING, guide = guide)
    private val normal = StandardVehicleState(
        gear = "D", gearValid = true, speedKmh = 67, clockText = "16:43",
        powerKw = 12, powerPct = 18, soc = 74, powertrain = "PHEV", powertrainCode = 1,
        fuelBars = 43, fuelRangeKm = 315, evRangeKm = 86, odoKm = 23456, tripKm = 66.7, driveMode = "E",
        tireKpa = intArrayOf(235, 240, 238, 239), tireTempC = intArrayOf(29, 29, 28, 28),
        activeLamps = listOf("hv_ready"), lampWord1 = 1L
    )

    // See DriverAssistState for ACC, set speed, time gap, working indicator and lane display bits.
    private fun cruise(speed: Long) = DriverAssistState(
        (1L shl 5) or (speed shl 8) or (3L shl 16) or (4L shl 19),
        (1L shl 2) or (1L shl 5) or (2L shl 8) or (1L shl 11) or (3L shl 16) or (1L shl 20)
    )
    private val assist = cruise(75)
    private val warning = DriverAssistState(assist.word60 or (2L shl 22) or 8L, assist.word64 or (1L shl 28))

    private fun draw(pkg: ThemePackage, model: String) {
        val base = normal.copy(modelId = model, themeDark = true)
        fun shot(
            name: String, state: StandardVehicleState, nav: ClusterNavSnapshot = route,
            mode: L31SubPanelMode = L31SubPanelMode.MUSIC
        ) {
            val renderer = ThemeCanvasRenderer()
            val bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888)
            try {
                renderer.setIconProvider(icons)
                renderer.setL31VisualPrefs(L31VisualPrefs(
                    colorTone = L31ColorTone.BLUE, followVehicleDayNight = true, subPanelMode = mode
                ))
                renderer.setL31MusicDataSource(source)
                renderer.syncMusicSignals(3000L)
                renderer.preview(
                    Canvas(bitmap), pkg, state, elapsedMs = 3000L, navSnapshot = nav,
                    navRoadFrozenPhase = 0f, fixedDateText = "12/28"
                )
                val pixels = IntArray(WIDTH * HEIGHT)
                bitmap.getPixels(pixels, 0, WIDTH, 0, 0, WIDTH, HEIGHT)
                check(pixels.any { it != pixels[0] }) { "Blank frame: $model/$name" }
                File(output, "$model-$name.png").outputStream().use {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
            } finally {
                renderer.clearCache()
                bitmap.recycle()
            }
        }

        shot("day", base.copy(themeDark = false))
        shot("night", base)
        shot("adas", base.copy(driverAssist = assist))
        val acc = cruise(120)
        check(acc.accState == 1 && acc.setSpeedKmh == 120)
        shot("acc120", base.copy(speedKmh = 120, driverAssist = acc), route.copy(guide = guide.copy(limitedSpeed = 120)))
        shot("alert", base.copy(adasPopupId = 5, driverAssist = warning), mode = L31SubPanelMode.TPMS)
        shot("ev", base.copy(
            themeDark = false, powertrain = "EV", powertrainCode = 0, fuelBars = 0, fuelRangeKm = 0, evRangeKm = 318
        ), mode = L31SubPanelMode.TRIP)
        val parked = base.copy(gear = "P", speedKmh = 0, powerKw = 0, powerPct = 0)
        shot("idle", parked, ClusterNavSnapshot.EMPTY, L31SubPanelMode.TPMS)
        shot("door", parked.copy(
            carBodyWord = NavCarSignals.LEFT_FRONT or NavCarSignals.LOW_BEAM,
            lampWord1 = (1L shl 2) or (1L shl 8) or (1L shl 20),
            activeLamps = listOf("low_beam", "door_open", "epb_work")
        ), ClusterNavSnapshot.EMPTY, L31SubPanelMode.TPMS)
        pkg.widgets.map { it.pageFilter }.filter { it >= 0 }.distinct().forEach { page ->
            shot("p$page", base.copy(curPage = page))
        }
    }

    fun verify(ctx: Context) {
        val addAssetPath = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
        check(addAssetPath.invoke(ctx.assets, property("apk")) as Int != 0) { "APK assets unavailable" }
        NavFullBleedVisual.register()
        val input = File(property("themeZip"))
        check(input.isFile && input.length() > 0)
        val repo = ThemeRepository(ctx, profile(models.first()))
        val original = input.inputStream().use { repo.importThemeZip(it) }
        val manifest = original.manifest
        check(!manifest.builtIn && manifest.schemaVersion == 2)
        println("IMPORTED ${manifest.id}, ${original.widgets.size} nodes, ${manifest.variants.size} variants")

        val round = File(output, "roundtrip.wctheme.zip")
        repo.exportThemeZip(manifest.id, round)
        val back = round.inputStream().use { repo.importThemeZip(it) }
        check(back.manifest.id != manifest.id)
        check(back.manifest.name == manifest.name && back.manifest.variants == manifest.variants)
        check(back.widgets == original.widgets) { "Widget changes after reimport" }
        println("EXPORT+REIMPORT MATCH")
        for (model in models) {
            val target = profile(model)
            val store = ThemeRepository(ctx, target)
            val pkg = store.getTheme(manifest.id).forDisplay(target)
            val reloaded = store.getTheme(back.manifest.id).forDisplay(target)
            store.check(pkg)
            store.check(reloaded)
            check(pkg.widgets == reloaded.widgets)
            store.activate(manifest.id)
            val live = store.loadActiveTheme { throw it }
            check(live.manifest.id == manifest.id)
            println("DISPLAY+CHECK+ACTIVATE OK: $model ${pkg.widgets.size} nodes")
            if (model != models.first()) draw(live, model)
        }
        println("RENDER COMPLETE F510C,F510S 1280x480")
    }
}
