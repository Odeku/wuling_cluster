package org.wulingcluster.theme

import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.*
import org.json.JSONArray
import org.json.JSONObject

internal fun File.child(path: String): File {
    require(
        path.isNotBlank() &&
            path.length <= 256 &&
            '\\' !in path &&
            path.split('/').none { it.isBlank() || it == "." || it == ".." }
    ) {
        "文件路径无效 $path"
    }
    val result = File(this, path)
    require(result.canonicalFile.toPath().startsWith(canonicalFile.toPath()))
    return result
}

internal fun InputStream.copyBounded(file: File, limit: Long): Long {
    val buffer = ByteArray(16384)
    var count = 0L
    file.parentFile?.mkdirs()
    file.outputStream().use { out ->
        while (true) {
            val n = read(buffer)
            if (n < 0) break
            count += n
            require(count <= limit) { "素材或解压总量超限" }
            out.write(buffer, 0, n)
        }
    }
    return count
}

private fun File.digest(): String {
    val hash = MessageDigest.getInstance("SHA-256")
    inputStream().use { src ->
        val buf = ByteArray(16384)
        while (true) {
            val n = src.read(buf)
            if (n < 0) break
            hash.update(buf, 0, n)
        }
    }
    return hash.digest().joinToString("") { "%02x".format(it) }
}

fun newThemeId() = "custom_" + UUID.randomUUID().toString()

internal val themeImageExtensions = setOf("png", "webp", "jpg", "jpeg")

internal fun ThemeWidget.imagePaths() =
    listOf(assetDark, assetLight).filter { it.isNotBlank() } + carSkin?.paths.orEmpty() +
        wallpaper?.styles.orEmpty().mapNotNull {
            when (it.kind) {
                "image" -> it.asset
                "video" -> it.poster
                else -> null
            }?.takeIf(String::isNotBlank)
        }

fun ThemePackage.assets() = widgets.flatMap { w ->
    w.imagePaths() + w.fontPath + w.wallpaper?.styles.orEmpty()
        .filter { it.kind == "video" }.map { it.asset }
}.filter { it.isNotBlank() }.distinct()

/** The layout codec stays V2. Mark new effects so older readers cannot silently skip them. */
private fun ThemePackage.portableManifest(): ThemeManifest {
    require(manifest.minRuntime in 1..3) { "不支持主题运行时 ${manifest.minRuntime}" }
    val needsWallpaper = widgets.any { it.wallpaper != null } || manifest.variants.keys.any { id ->
        variant(id).widgets.any { it.wallpaper != null }
    }
    return manifest.copy(schemaVersion = 2, minRuntime = if (needsWallpaper) 3 else 2)
}

/** Same archive codec for the Android repository and host-side compatibility tests. */
class ThemeArchive(
    private val root: File,
    private val inspect: (File) -> Unit = {},
    private val carImageSize: ((File) -> Pair<Int, Int>)? = null,
    private val videoDuration: ((File) -> Long)? = null,
) {
    constructor(root: File, inspect: (File) -> Unit) : this(root, inspect, null)

    init {
        root.mkdirs()
    }

    fun load(dir: File): ThemePackage {
        val draft = File(dir, "project.json")
        val doc = if (draft.exists()) JSONObject(draft.readText()) else null
        val manifest =
            ThemeManifest.fromJson(
                doc?.getJSONObject("manifest") ?: JSONObject(dir.child("manifest.json").readText())
            )
        val layout = doc?.getJSONObject("layout") ?: JSONObject(dir.child("layout.json").readText())
        require(manifest.id.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "主题 ID 无效" }
        val pkg =
            ThemePackage(
                manifest,
                ThemePackage.parseWidgets(layout, manifest.schemaVersion),
                dir.absolutePath,
            )
        pkg.scene
        (pkg.assets() + manifest.variants.values).forEach { dir.child(it) }
        return pkg
    }

    fun save(document: ThemePackage): ThemePackage {
        val pkg = document.copy(manifest = document.portableManifest())
        val dir = root.child(pkg.manifest.id)
        require(!pkg.manifest.builtIn && dir.canonicalPath == File(pkg.rootDirPath).canonicalPath)
        pkg.scene
        dir.mkdirs()
        val doc =
            JSONObject().put("manifest", pkg.manifest.toJson()).put("layout", pkg.toLayoutJson())
        val temp = File.createTempFile("saving", ".tmp", dir)
        try {
            temp.writeText(doc.toString())
            Files.move(
                temp.toPath(),
                File(dir, "project.json").toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            temp.delete()
        }
        return pkg
    }

    fun checkResources(pkg: ThemePackage, verify: (File) -> Unit = inspect) {
        val base = File(pkg.rootDirPath)
        val durations = mutableMapOf<String, Long>()
        pkg.widgets.forEach { w ->
            for (s in w.wallpaper?.styles.orEmpty()) {
                if (s.kind == "image") require(s.asset.isNotBlank()) { "${w.label} 请选择壁纸图片" }
                if (s.kind != "video") continue
                require(s.asset.isNotBlank() && s.poster.isNotBlank()) { "${w.label} 请选择视频和封面" }
                videoDuration?.let { duration ->
                    val ms = durations.getOrPut(s.asset) { duration(base.child(s.asset)) }
                    require(s.startMs < ms && s.endMs <= ms) { "${w.label} 壁纸裁剪范围超出视频时长" }
                }
            }
            require(w.fontPath.isEmpty() || w.fontPath.startsWith("fonts/")) { "字体引用无效" }
            require(w.imagePaths().all(::isThemeImage)) { "图片引用无效" }
            require(w.carSkin?.needsBody != true) { "${w.label} 请选择自定义车身底图" }
        }
        pkg.assets().forEach { path ->
            require(isAsset(path)) { "不支持的素材路径 $path" }
            val file = base.child(path)
            require(file.isFile) { "缺少资源 $path" }
            if (videoDuration == null || !isWallpaperVideo(path)) verify(file)
        }
        carImageSize?.let { measure ->
            val sizes = mutableMapOf<String, Pair<Int, Int>>()
            for (w in pkg.widgets) {
                w.carSkin?.checkCanvas { path -> sizes.getOrPut(path) { measure(base.child(path)) } }
            }
        }
    }

    private fun isAsset(path: String) =
        (path.startsWith("fonts/") &&
            path.substringAfterLast('.').lowercase() in listOf("ttf", "otf")) ||
            isThemeImage(path) || isWallpaperVideo(path)

    fun importZip(src: InputStream): ThemePackage {
        val dir = Files.createTempDirectory(root.toPath(), ".import-").toFile()
        try {
            ZipInputStream(src.buffered()).use { zip ->
                var remaining = 96L * 1024 * 1024
                val seen = mutableSetOf<String>()
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name.trimEnd('/')
                    require(seen.add(name) && seen.size <= 1024) { "压缩包文件过多或文件名重复" }
                    val file = dir.child(name)
                    if (entry.isDirectory) {
                        require(zip.read() == -1)
                        continue
                    }
                    val json =
                        name in listOf("layout.json", "resources.json", "manifest.json") ||
                            (name.startsWith("variants/") && name.endsWith(".json"))
                    require(json || isAsset(name) || name == "preview.png") { "不支持的包内文件 $name" }
                    remaining -=
                        zip.copyBounded(
                            file,
                            minOf(remaining, (if (json) 4L else 16L) * 1024 * 1024),
                        )
                    if (isAsset(name)) inspect(file)
                }
            }
            val pkg = load(dir)
            require(pkg.manifest.schemaVersion == 2 || pkg.manifest.variants.isEmpty())
            val files = resources(pkg)
            if (pkg.manifest.schemaVersion == 2) {
                val index =
                    JSONObject(dir.child("resources.json").readText()).getJSONArray("resources")
                val expected =
                    (0 until index.length()).associate {
                        val r = index.getJSONObject(it)
                        require(r.getString("id") == r.getString("path"))
                        r.getString("path") to r.getString("sha256")
                    }
                require(
                    expected.size == index.length() &&
                        files.all { (path, file) -> expected[path] == file.digest() }
                ) {
                    "资源清单缺失或内容不符"
                }
            }
            val reservedIds = BuiltInPresets.reservedIds
            val id =
                pkg.manifest.id.takeUnless {
                    root.child(it).exists() || it.startsWith("preset_") || it in reservedIds
                } ?: newThemeId()
            val dest = root.child(id)
            val prepared =
                pkg.copy(manifest = pkg.portableManifest().copy(id = id))
            val doc =
                JSONObject()
                    .put("manifest", prepared.manifest.toJson())
                    .put("layout", prepared.toLayoutJson())
            File(dir, "project.json").writeText(doc.toString())
            Files.move(dir.toPath(), dest.toPath())
            return prepared.copy(rootDirPath = dest.absolutePath)
        } finally {
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    private fun resources(pkg: ThemePackage): Map<String, File> {
        val base = File(pkg.rootDirPath)
        val files = linkedMapOf<String, File>()
        fun add(layout: ThemePackage) {
            checkResources(layout)
            layout.assets().forEach { files[it] = base.child(it) }
        }
        add(pkg)
        for ((id, path) in pkg.manifest.variants) {
            require(path.startsWith("variants/") && path.endsWith(".json"))
            files[path] = base.child(path)
            add(pkg.variant(id))
        }
        return files
    }

    fun exportZip(pkg: ThemePackage, output: OutputStream, preview: ByteArray? = null) {
        val files = resources(pkg)
        val resourceBytes = files.values.sumOf { it.length() }
        require(files.size <= 1020 && resourceBytes < 88L * 1024 * 1024) { "主题资源过多或总量达到 88 MiB" }
        // Mirror import limits. Long lists of wallpaper conditions can exceed the layout
        // limit even when the referenced assets are shared by every node.
        fun checkSize(path: String, size: Long) {
            val limit = if (path.endsWith(".json")) 4 else 16
            require(size <= limit.toLong() * 1024 * 1024) { "$path 超过 $limit MiB" }
        }
        for ((path, file) in files) checkSize(path, file.length())
        var remaining = 96L * 1024 * 1024 - resourceBytes
        ZipOutputStream(output.buffered()).use { zip ->
            fun write(name: String, bytes: ByteArray) {
                checkSize(name, bytes.size.toLong())
                remaining -= bytes.size
                require(remaining >= 0) { "主题解压总量超过 96 MiB" }
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
            write("manifest.json", pkg.portableManifest().toJson().toString(2).toByteArray())
            write("layout.json", pkg.toLayoutJson().toString().toByteArray())
            val entries = JSONArray()
            files.forEach { (path, file) ->
                zip.putNextEntry(ZipEntry(path))
                file.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
                entries.put(
                    JSONObject()
                        .put("id", path)
                        .put("path", path)
                        .put("size", file.length())
                        .put("type", path.substringBefore('/'))
                        .put("sha256", file.digest())
                )
            }
            write(
                "resources.json",
                JSONObject().put("resources", entries).toString(2).toByteArray(),
            )
            if (preview != null) write("preview.png", preview)
        }
    }
}

fun ThemePackage.variant(id: String): ThemePackage {
    val file = manifest.variants[id] ?: return this
    val layout = JSONObject(File(rootDirPath).child(file).readText())
    return copy(
            manifest =
                manifest.copy(
                    width = layout.getInt("width"),
                    height = layout.getInt("height"),
                    variants = emptyMap(),
                ),
            widgets = ThemePackage.parseWidgets(layout, 2),
        )
        .also { it.scene }
}
