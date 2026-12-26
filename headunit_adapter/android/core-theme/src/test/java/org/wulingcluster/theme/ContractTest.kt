package org.wulingcluster.theme

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ContractTest {
    @get:Rule val temp = TemporaryFolder()
    private val docs = File("../../docs/theme-v2")
    private val catalog = JSONObject(File(docs, "signals.json").readText())

    @Test
    fun publishedSignalsMatchRuntime() {
        val entries = catalog.getJSONArray("signals")
        val keys =
            (0 until entries.length()).associate { i ->
                val entry = entries.getJSONObject(i)
                entry.getString("legacy") to entry.getString("id")
            }
        assertEquals(Signals.names.keys.associateWith(Signals::wire), keys)
        assertEquals(
            F510sSafetyOverlayRenderer.F510S_SAFETY_SLOTS.map { it.key }.toSet(),
            catalog.getJSONObject("lamps").keys().asSequence().toSet(),
        )
    }

    @Test
    fun portableExampleImportsWithoutAnyLocalAssets() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { out ->
            for (name in listOf("manifest.json", "layout.json", "resources.json")) {
                out.putNextEntry(ZipEntry(name))
                out.write(File(docs, "example/$name").readBytes())
                out.closeEntry()
            }
        }
        val pkg = ThemeArchive(temp.newFolder()).importZip(bytes.toByteArray().inputStream())
        val display =
            pkg.forDisplay(TargetProfile("demo", 1280, 480, listOf(0, 1, 2, 4, 5), emptyMap()))
        assertEquals(6, display.widgets.size)
        assertEquals(480, display.scene.world.getValue("speed").x)
        assertEquals("speed_kmh", display.scene.nodes.getValue("speed").binding)
        assertTrue(display.assets().isEmpty())
    }
}
