package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.put

private val sdkPackages = mapOf(
    "io.flutter." to "Flutter", "com.facebook.react." to "React Native", "com.unity3d.player." to "Unity",
    "org.apache.cordova." to "Cordova", "androidx.compose." to "Jetpack Compose", "androidx.room." to "Room",
    "androidx.work." to "WorkManager", "okhttp3." to "OkHttp", "retrofit2." to "Retrofit", "coil3." to "Coil",
    "com.bumptech.glide." to "Glide", "com.google.firebase." to "Firebase", "com.google.android.gms." to "Google Play services",
    "com.google.gson." to "Gson", "dagger.hilt." to "Hilt", "io.sentry." to "Sentry", "io.reactivex." to "RxJava",
    "kotlinx.coroutines." to "Kotlin Coroutines", "kotlinx.serialization." to "Kotlin Serialization",
)
private val versionText = Regex("[0-9][a-zA-Z0-9._+-]{0,79}")

internal fun AnalysisPage.detectSdk(file: File, archive: ApkArchive, parts: List<DexAnalysisIndex>, checkpoint: () -> Unit) {
    fun evidence(name: String, kind: String, origin: String, version: String? = null, dex: String? = null): Boolean {
        if (!name.contains(request.query, true) && !origin.contains(request.query, true)) return false
        add {
            put("sdk", name)
            put("evidence", kind)
            put("source", origin)
            if (dex != null) put("dex", dex)
            put("version", version)
        }
        return true
    }
    if (request.section != "libraries") {
        val remaining = sdkPackages.toMutableMap()
        for (part in parts) {
            if (!part.classesComplete) skip(part.dex, "partial_classes")
            part.relations { owner, _, iface ->
                if (!iface) {
                    val (prefix, name) = remaining.entries.firstOrNull { owner.startsWith(it.key) } ?: return@relations
                    if (evidence(name, "defined_class", owner, dex = part.dex)) remaining.remove(prefix)
                }
            }
        }
        if (request.dex == null && request.startDex == 0) {
            val seen = hashSetOf<String>()
            for (entry in archive.files) {
                val name = when {
                    entry.path.startsWith("assets/flutter_assets/") || entry.path.endsWith("/libflutter.so") -> "Flutter"
                    entry.path.endsWith("/libunity.so") || entry.path.startsWith("assets/bin/Data/Managed/") -> "Unity"
                    entry.path == "assets/index.android.bundle" || entry.path.endsWith("/libreactnative.so") -> "React Native"
                    entry.path.endsWith("/libhermes.so") -> "Hermes"
                    entry.path == "assets/www/cordova.js" -> "Cordova"
                    else -> continue
                }
                if (name !in seen && evidence(name, "packaging", entry.path)) seen.add(name)
            }
        }
    }
    if (request.section == "frameworks" || request.dex != null || request.startDex != 0) return
    ZipFile(file).use { zip ->
        var remaining = 512 * 1024L
        for (entry in archive.files) {
            val path = entry.path
            val metadata = path.startsWith("META-INF/") && path.endsWith(".version")
            val maven = path.startsWith("META-INF/maven/") && path.endsWith("/pom.properties")
            val google = '/' !in path && (path.startsWith("firebase-") || path.startsWith("play-services-")) && path.endsWith(".properties")
            if (!metadata && !maven && !google) continue
            if (entry.bytes > 8192 || entry.bytes > remaining) { skip(path, "version_limit"); continue }
            remaining -= entry.bytes
            val text = zip.readApkEntry(path, 8192, checkpoint).toString(Charsets.UTF_8).trim()
            val version = if (metadata) text else text.lineSequence().firstOrNull { it.startsWith("version=") }?.substringAfter('=')
            val name = if (maven) path.removePrefix("META-INF/maven/").removeSuffix("/pom.properties").replace('/', ':')
                else path.substringAfterLast('/').substringBeforeLast('.')
            evidence(name, "version_file", path, version?.takeIf(versionText::matches))
        }
    }
}
