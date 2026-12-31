package com.aicode.feature.apkanalysis.domain

import java.nio.charset.CharacterCodingException
import java.util.zip.CRC32
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val DIST = "http://schemas.android.com/apk/distribution"
private const val MANIFEST_PATH = "manifest/AndroidManifest.xml"
private const val CONFIG_PATH = "BundleConfig.pb"
private val moduleName = Regex("[A-Za-z][A-Za-z0-9_]{0,127}")

private fun ByteArray?.message() = this ?: throw ApkDecodeFailed()

private fun ByteArray?.text(limit: Int = 512): String {
    val data = message()
    if (data.size > limit * 4) throw ApkLimitExceeded()
    val value = try { data.decodeToString(throwOnInvalidSequence = true) }
        catch (_: CharacterCodingException) { throw ApkDecodeFailed() }
    if (value.length > limit) throw ApkLimitExceeded()
    return value
}

private fun String?.label(): String = this?.takeIf { it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) }
    ?: throw ApkDecodeFailed()

private fun <T> T?.once(value: T): T = if (this == null) value else throw ApkDecodeFailed()

private data class BundleElement(
    val namespace: String,
    val name: String,
    val attributes: Map<Pair<String, String>, String>,
    val children: List<BundleElement>,
) {
    fun dist(key: String): BundleElement? {
        val found = children.filter { it.namespace == DIST && it.name == key }
        if (found.size > 1) throw ApkDecodeFailed()
        return found.firstOrNull()
    }

    fun attribute(key: String, ns: String = DIST) = attributes[ns to key]?.label()
    fun flag(key: String) = when (attribute(key)) {
        null -> null
        "true", "1" -> true
        "false", "0" -> false
        else -> throw ApkDecodeFailed()
    }
}

private data class BundleManifest(
    val pkg: String,
    val split: String?,
    val type: String,
    val dependencies: List<String>,
    val delivery: String,
    val deliverySource: String,
    val conditions: List<JsonObject>,
    val instant: Boolean?,
    val fusing: Boolean?,
)

private fun BundleElement.condition(): JsonObject = buildJsonObject {
    if (namespace != DIST) throw ApkDecodeFailed()
    put("kind", name)
    for (key in listOf("value", "name", "version", "exclude")) attribute(key)?.let { put(key, it) }
    if (children.isNotEmpty()) {
        if (children.size > 256) throw ApkLimitExceeded()
        put("targets", JsonArray(children.map {
            if (it.namespace != DIST) throw ApkDecodeFailed()
            JsonPrimitive((it.attribute("code") ?: it.attribute("name")).label())
        }))
    }
}

private fun BundleElement.manifest(base: Boolean): BundleManifest {
    if (name != "manifest" || namespace.isNotEmpty()) throw ApkDecodeFailed()
    val pkg = attribute("package", "").label()
    val dependencies = children.filter { it.namespace.isEmpty() && it.name == "uses-split" }
        .map { it.attribute("name", ANDROID_NAMESPACE).label() }
    if (dependencies.size > 32 || dependencies.sumOf { it.length } > 4096) throw ApkLimitExceeded()
    val module = dist("module")
    val delivery = module?.dist("delivery")
    val legacy = module?.flag("onDemand")
    val type = if (base) "base" else module?.attribute("type") ?: "feature"
    val modes = delivery?.children.orEmpty().map {
        if (it.namespace != DIST || it.name !in setOf("install-time", "on-demand", "fast-follow")) throw ApkDecodeFailed()
        it.name
    }
    if (delivery != null && (modes.isEmpty() || modes.distinct().size != modes.size || legacy != null)) throw ApkDecodeFailed()
    if (base && (legacy == true || modes.any { it != "install-time" })) throw ApkDecodeFailed()
    val conditionGroup = delivery?.dist("install-time")?.dist("conditions")
    val conditions = conditionGroup?.children.orEmpty()
    if (conditionGroup != null && conditions.isEmpty()) throw ApkDecodeFailed()
    if (conditions.size > 16) throw ApkLimitExceeded()
    val rules = conditions.map { it.condition() }
    if (rules.sumOf { it.toString().length } > 4096) throw ApkLimitExceeded()
    val mode = when {
        modes.isNotEmpty() -> modes.joinToString("+")
        legacy == true -> "on-demand"
        legacy == false || base -> "install-time"
        else -> "unknown"
    }
    val source = when {
        delivery != null -> "dist:delivery"
        legacy != null -> "dist:onDemand"
        base -> "base_default"
        else -> "unspecified"
    }
    return BundleManifest(pkg, attribute("split", ""), type, dependencies, mode, source, rules,
        module?.flag("instant"), module?.dist("fusing")?.flag("include"))
}

private data class BundleResource(val name: String, val id: Int?, val configurations: Int)

private class BundleProto(private val checkpoint: () -> Unit) {
    private var work = 48 * 1024 * 1024
    private var fieldsLeft = 1_000_000
    private var nodesLeft = 10_000
    private var attributesLeft = 50_000

    private fun fields(data: ByteArray, visit: (Int, Int, Long, ByteArray?) -> Unit) {
        work -= data.size
        if (work < 0) throw ApkLimitExceeded()
        ApkProto(data, checkpoint).fields { number, wire, value, bytes ->
            if (--fieldsLeft < 0) throw ApkLimitExceeded()
            visit(number, wire, value, bytes)
        }
    }

    private fun compiled(data: ByteArray): String? {
        var result: String? = null
        fields(data) { item, _, _, nested ->
            if (item == 2 || item == 3) fields(nested.message()) { n, _, _, bytes ->
                if (n == 1) result = result.once(bytes.text(4096))
            }
            if (item == 7) fields(nested.message()) { n, wire, value, _ ->
                if (wire == 0 && n in 6..8) result = result.once(if (n == 8) (value != 0L).toString() else value.toString())
            }
        }
        return result
    }

    private fun attribute(data: ByteArray, values: MutableMap<Pair<String, String>, String>) {
        if (--attributesLeft < 0 || values.size >= 200) throw ApkLimitExceeded()
        var ns: String? = null
        var name: String? = null
        var value: String? = null
        var item: ByteArray? = null
        fields(data) { n, _, _, bytes ->
            when (n) {
                1 -> ns = ns.once(bytes.text())
                2 -> name = name.once(bytes.text())
                3 -> value = value.once(bytes.text(4096))
                6 -> item = item.once(bytes.message())
            }
        }
        val key = ns.orEmpty() to name.label()
        val text = value ?: item?.let(::compiled).orEmpty()
        if (values.put(key, text) != null) throw ApkDecodeFailed()
    }

    fun node(data: ByteArray, depth: Int = 0): BundleElement? {
        if (depth >= 32 || --nodesLeft < 0) throw ApkLimitExceeded()
        var element: ByteArray? = null
        var text: String? = null
        fields(data) { n, _, _, bytes ->
            if (n == 1) element = element.once(bytes.message())
            if (n == 2) text = text.once(bytes.text(4096))
        }
        if (text != null && element == null) return null
        if (text != null) throw ApkDecodeFailed()
        var ns: String? = null
        var name: String? = null
        val attributes = mutableMapOf<Pair<String, String>, String>()
        val children = mutableListOf<BundleElement>()
        fields(element.message()) { n, _, _, bytes ->
            when (n) {
                2 -> ns = ns.once(bytes.text())
                3 -> name = name.once(bytes.text())
                4 -> attribute(bytes.message(), attributes)
                5 -> node(bytes.message(), depth + 1)?.let(children::add)
            }
        }
        return BundleElement(ns.orEmpty(), name.label(), attributes, children)
    }

    private fun id(data: ByteArray, max: Int): Int {
        var id: Int? = null
        fields(data) { n, wire, value, _ ->
            if (n == 1) {
                if (wire != 0 || value !in 0L..max.toLong()) throw ApkDecodeFailed()
                id = id.once(value.toInt())
            }
        }
        return id ?: 0
    }

    fun resources(data: ByteArray): List<BundleResource> {
        val result = mutableListOf<BundleResource>()
        val assigned = hashSetOf<Int>()
        var nameBudget = 4_000_000
        fun part(message: ByteArray, level: Int, prefix: String, parentId: Int?) {
            var number: Int? = null
            var name: String? = null
            val children = mutableListOf<ByteArray>()
            var configurations = 0
            fields(message) { n, _, _, bytes ->
                when (n) {
                    1 -> number = number.once(id(bytes.message(), if (level == 2) 65535 else 255))
                    2 -> name = name.once(bytes.text())
                    3 -> if (level < 2) {
                        if (children.size >= 65_536) throw ApkLimitExceeded()
                        children.add(bytes.message())
                    }
                    6 -> if (level == 2) {
                        fields(bytes.message()) { field, _, _, payload -> if (field == 1 || field == 2) payload.message() }
                        configurations++
                    }
                }
            }
            val label = prefix + name.label()
            val local = number
            if (level == 1 && local == 0) throw ApkDecodeFailed()
            val combined = if (parentId == null || local == null || level == 0 && local == 0) null else
                parentId or (local shl when (level) { 0 -> 24; 1 -> 16; else -> 0 })
            if (level < 2) {
                val scope = label + if (level == 0) ":" else "/"
                for (child in children) part(child, level + 1, scope, combined)
            } else {
                nameBudget -= label.length
                if (result.size >= 100_000 || nameBudget < 0) throw ApkLimitExceeded()
                if (combined != null && !assigned.add(combined)) throw ApkDecodeFailed()
                result.add(BundleResource(label, combined, configurations))
            }
        }
        fields(data) { n, _, _, bytes -> if (n == 2) part(bytes.message(), 0, "", 0) }
        return result
    }
}

private class BundleReader(private val study: ApkStudy, private val zip: ZipFile) {
    private val request = study.request
    private val page = study.page
    private val checkpoint = study.checkpoint
    private var remaining = 32L * 1024 * 1024

    private fun matches(vararg values: String?) = request.query.isEmpty() || values.any { it?.contains(request.query, true) == true }

    private fun <T> decode(path: String, limit: Long, read: (ByteArray) -> T): T? {
        val entry = zip.getEntry(path)
        if (entry == null || entry.isDirectory) { page.skip(path, "missing_entry"); return null }
        if (entry.size > minOf(remaining, limit)) { page.skip(path, "protobuf_bytes_limit"); return null }
        remaining -= entry.size
        val data = zip.readApkEntry(path, limit, checkpoint)
        if (CRC32().apply { update(data) }.value != entry.crc) throw InvalidApk()
        return try { read(data) }
            catch (_: ApkDecodeFailed) { page.skip(path, "invalid_protobuf"); null }
            catch (_: ApkLimitExceeded) { checkpoint(); page.skip(path, "protobuf_complexity_limit"); null }
    }

    fun analyze() {
        var expanded = 1024L * 1024 * 1024
        var nameBudget = 2_000_000
        val seen = hashSetOf<String>()
        val modules = sortedMapOf<String, MutableList<ApkFile>>()
        var packed = study.file.length()
        for (entry in zip.entries()) {
            checkpoint()
            val path = entry.name.removeSuffix("/")
            nameBudget -= path.length
            if (path.length > 512 || nameBudget < 0 || entry.size > expanded) throw ApkLimitExceeded()
            if (entry.size < 0 || entry.compressedSize !in 0L..packed || !seen.add(path) ||
                path.any { it == '\\' || it == ':' || it.isISOControl() } ||
                path.split('/').any { it.isBlank() || it == "." || it == ".." }) throw InvalidApk()
            expanded -= entry.size
            packed -= entry.compressedSize
            val module = path.substringBefore('/')
            if (entry.isDirectory || path == CONFIG_PATH || module == "BUNDLE-METADATA" || module == "META-INF") continue
            if ('/' !in path || !moduleName.matches(module)) throw InvalidApk()
            modules.getOrPut(module) { mutableListOf() }.add(ApkFile(path, entry.size, entry.compressedSize))
            if (modules.size > 256) throw ApkLimitExceeded()
        }
        val assetOnly = decode(CONFIG_PATH, 1024L * 1024) { data ->
            var type: Int? = null
            ApkProto(data, checkpoint).fields { n, wire, value, _ ->
                if (n == 8) {
                    if (wire != 0 || value !in 0L..2L) throw ApkDecodeFailed()
                    type = type.once(value.toInt())
                }
            }
            type == 2
        } == true
        if (modules.isEmpty() || !assetOnly && modules["base"].orEmpty().none { it.path == "base/$MANIFEST_PATH" }) throw InvalidApk()
        for ((module, files) in modules) {
            checkpoint()
            val path = "$module/$MANIFEST_PATH"
            val manifest = decode(path, XML_ENTRY_LIMIT) {
                BundleProto(checkpoint).node(it)?.manifest(module == "base") ?: throw ApkDecodeFailed()
            }
            if (manifest?.delivery == "unknown") page.skip(path, "unspecified_delivery")
            if (request.section == "resources") resources(module, files) else emitModule(module, files, manifest)
        }
    }

    private fun emitModule(name: String, files: List<ApkFile>, manifest: BundleManifest?) {
        if (!matches(name, manifest?.pkg, manifest?.split, manifest?.type, manifest?.delivery,
                manifest?.dependencies?.joinToString(), manifest?.conditions?.joinToString())) return
        page.add {
            put("module", name)
            put("entry", "$name/$MANIFEST_PATH")
            put("packageName", manifest?.pkg)
            put("split", manifest?.split)
            put("moduleType", manifest?.type)
            put("delivery", manifest?.delivery)
            put("deliverySource", manifest?.deliverySource)
            if (manifest != null) {
                put("dependencies", JsonArray(manifest.dependencies.map(::JsonPrimitive)))
                put("conditional", manifest.conditions.isNotEmpty())
                put("conditions", JsonArray(manifest.conditions))
                put("instant", manifest.instant)
                put("fusing", manifest.fusing)
            }
            if (request.section == "modules") {
                put("files", files.size)
                put("bytes", files.sumOf { it.bytes })
                put("packedBytes", files.sumOf { it.packedBytes })
                put("dexFiles", files.count { it.path.startsWith("$name/dex/") && dexPath.matches(it.path.substringAfter("/dex/")) })
                put("assets", files.count { it.path.startsWith("$name/assets/") })
                put("resourceFiles", files.count { it.path.startsWith("$name/res/") })
                put("resourceTableBytes", files.firstOrNull { it.path == "$name/resources.pb" }?.bytes)
            }
        }
    }

    private fun resources(module: String, files: List<ApkFile>) {
        val table = "$module/resources.pb"
        if (files.any { it.path == table }) {
            val entries = decode(table, 8L * 1024 * 1024) { BundleProto(checkpoint).resources(it) }
            for ((i, item) in entries.orEmpty().withIndex()) {
                if (i % 256 == 0) checkpoint()
                val id = item.id?.resourceHex()
                if (!matches(module, item.name, id)) continue
                page.add {
                    put("kind", "resource")
                    put("module", module)
                    put("entry", table)
                    put("name", item.name)
                    put("resourceId", id)
                    put("configurations", item.configurations)
                }
            }
        }
        for ((i, file) in files.withIndex()) {
            if (i % 256 == 0) checkpoint()
            val kind = when {
                file.path.startsWith("$module/res/") -> "resource_file"
                file.path.startsWith("$module/assets/") -> "asset"
                else -> continue
            }
            if (!matches(file.path)) continue
            page.add {
                put("kind", kind)
                put("module", module)
                put("entry", file.path)
                put("bytes", file.bytes)
                put("packedBytes", file.packedBytes)
            }
        }
    }
}

internal fun ApkStudy.bundle() {
    val count = checkDirectory(file)
    ZipFile(file).use { zip ->
        if (zip.size() != count) throw InvalidApk()
        BundleReader(this, zip).analyze()
    }
}
