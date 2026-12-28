package org.wulingcluster.theme

import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.util.UUID
import java.util.zip.ZipInputStream

/** A skin ZIP contains only artwork. Always stage the whole set before exposing it to the editor. */
internal fun importCarSkin(
    project: File, input: InputStream, inspect: (File) -> Pair<Int, Int>,
): CarSkin {
    val folder = "assets/car/${UUID.randomUUID()}"
    val dest = project.child(folder)
    val staging = Files.createTempDirectory(project.toPath(), ".car-").toFile()
    try {
        val images = linkedMapOf<String, String>()
        val sizes = mutableMapOf<String, Pair<Int, Int>>()
        ZipInputStream(input.buffered()).use { zip ->
            var remaining = 88L * 1024 * 1024
            var count = 0
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++count <= 512) { "车模包文件过多" }
                val name = entry.name.trimEnd('/')
                staging.child(name) // Reject invalid paths even though only normalized names are written.
                if (entry.isDirectory) {
                    require(zip.read() == -1) { "车模目录无效" }
                    continue
                }
                if (name.startsWith("__MACOSX/") || name.substringAfterLast('/').startsWith('.')) {
                    val buffer = ByteArray(8192)
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        remaining -= n
                        require(remaining >= 0) { "车模包过大" }
                    }
                    continue
                }
                val fileName = name.substringAfterLast('/').lowercase()
                val ext = fileName.substringAfterLast('.')
                require(ext in themeImageExtensions) { "车模包中请只放图片，发现 $fileName" }
                val key = CarSkin.canonicalKey(fileName.substringBeforeLast('.'))
                require(key !in images) { "车模图层重复 $key" }
                val file = staging.child("$key.$ext")
                remaining -= zip.copyBounded(file, minOf(remaining, 16L * 1024 * 1024))
                val path = "$folder/${file.name}"
                sizes[path] = inspect(file)
                images[key] = path
            }
        }
        val skin = CarSkin.of(images)
        require(!skin.needsBody) { "车模包缺少车身底图 body.png" }
        skin.checkCanvas(sizes::getValue)
        dest.parentFile?.mkdirs()
        Files.move(staging.toPath(), dest.toPath())
        return skin
    } finally {
        if (staging.exists()) staging.deleteRecursively()
    }
}
