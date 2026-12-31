package com.aicode.feature.apkanalysis.domain

import java.io.IOException
import java.util.zip.ZipFile
import kotlinx.serialization.json.put

private val moduleFolders = setOf("feature", "features", "module", "modules", "core", "libs")
private val moduleLabel = Regex("[a-zA-Z0-9_][a-zA-Z0-9_.+-]{0,159}")

internal fun ApkStudy.moduleMap() {
    val app = archive.binaryManifest?.declarations()?.packageName
    if (app == null) page.skip("AndroidManifest.xml", "package_unavailable")
    val anchors = hashSetOf<String>()
    for (part in parts) {
        checkpoint()
        part.relations { owner, _, iface ->
            if (iface || !owner.endsWith(".BuildConfig")) return@relations
            if (anchors.size >= 2048) page.skip(part.dex, "build_config_limit")
            else anchors.add(owner.substringBeforeLast('.'))
        }
    }
    val markers = buildMetadata(app)
    val matches = hashMapOf<String, String>()
    for (marker in markers) {
        val prefix = when (marker.kind) {
            "maven_coordinates" -> marker.module.replace(':', '.')
            "kotlin_module_name" -> if (app != null) "$app.${marker.module}" else continue
            "version_file" -> marker.module.replace('_', '.')
            else -> continue
        }.replace('-', '.')
        if (!moduleLabel.matches(prefix)) continue
        anchors.add(prefix)
        matches.putIfAbsent(prefix, marker.path)
    }
    groupedDependencies(matches) { owner ->
        val pkg = owner.substringBeforeLast('.', "")
        if (pkg.isEmpty()) return@groupedDependencies "<default>"
        if (pkg == app || pkg in anchors) return@groupedDependencies pkg
        var end = pkg.lastIndexOf('.')
        var depth = 0
        while (end > 0 && depth++ < 8 && anchors.isNotEmpty()) {
            val prefix = pkg.substring(0, end)
            if (prefix in anchors && prefix != app) return@groupedDependencies prefix
            end = pkg.lastIndexOf('.', end - 1)
        }
        val start = when {
            app != null && pkg.startsWith("$app.") -> app.length + 1
            pkg.startsWith("com.") || pkg.startsWith("org.") || pkg.startsWith("net.") || pkg.startsWith("io.") ->
                pkg.indexOf('.', pkg.indexOf('.') + 1).takeIf { it >= 0 }?.plus(1) ?: return@groupedDependencies pkg
            else -> pkg.indexOf('.').takeIf { it >= 0 }?.plus(1) ?: return@groupedDependencies pkg
        }
        val next = pkg.indexOf('.', start)
        if (next < 0) pkg else if (pkg.substring(start, next) in moduleFolders) {
            pkg.substring(0, pkg.indexOf('.', next + 1).takeIf { it >= 0 } ?: pkg.length)
        } else pkg.substring(0, next)
    }
    for ((module, kind, path, version) in markers) {
        checkpoint()
        val query = request.query
        if (!path.contains(query, true) && !module.contains(query, true) && version?.contains(query, true) != true) continue
        page.add {
            put("kind", "build_metadata")
            put("module", module)
            put("entry", path)
            put("evidence", kind)
            if (version != null) put(if (kind == "android_gradle_plugin") "pluginVersion" else "version", version)
        }
    }
}

private data class BuildMarker(val module: String, val kind: String, val path: String, val version: String?)

private fun ApkStudy.buildMetadata(app: String?): List<BuildMarker> {
    val markers = mutableListOf<BuildMarker>()
    var remaining = 512L * 1024
    var entries = 0
    ZipFile(file).use { zip ->
        for (entry in archive.files) {
            checkpoint()
            val path = entry.path
            if (!path.startsWith("META-INF/")) continue
            val kind = when {
                path.endsWith(".kotlin_module") -> "kotlin_module_name"
                path.endsWith(".version") -> "version_file"
                path.startsWith("META-INF/maven/") && path.endsWith("/pom.properties") -> "maven_coordinates"
                path == "META-INF/com/android/build/gradle/app-metadata.properties" -> "android_gradle_plugin"
                else -> continue
            }
            if (++entries > 2048) {
                page.skip(path, "metadata_count_limit")
                break
            }
            val text = if (kind == "kotlin_module_name") "" else {
                if (entry.bytes > 8192 || entry.bytes > remaining) {
                    page.skip(path, "metadata_bytes_limit")
                    continue
                }
                remaining -= entry.bytes
                try {
                    zip.readApkEntry(path, 8192, checkpoint).toString(Charsets.UTF_8).trim()
                } catch (limit: ApkLimitExceeded) {
                    throw limit
                } catch (_: IOException) {
                    page.skip(path, "unreadable_metadata")
                    continue
                }
            }
            fun property(key: String) = text.lineSequence().firstOrNull { it.substringBefore('=').trim() == key }
                ?.substringAfter('=', "")?.trim()?.takeIf(moduleLabel::matches)
            val module = when (kind) {
                "maven_coordinates" -> {
                    val base = path.removeSuffix("/pom.properties")
                    val group = property("groupId") ?: base.substringBeforeLast('/').substringAfterLast('/')
                    val artifact = property("artifactId") ?: base.substringAfterLast('/')
                    "$group:$artifact"
                }
                "android_gradle_plugin" -> app ?: "<application>"
                else -> path.substringAfterLast('/').substringBeforeLast('.')
            }
            val version = when (kind) {
                "version_file" -> text.takeIf(moduleLabel::matches)
                "android_gradle_plugin" -> property("androidGradlePluginVersion")
                else -> property("version")
            }
            markers.add(BuildMarker(module, kind, path, version))
        }
    }
    return markers
}
