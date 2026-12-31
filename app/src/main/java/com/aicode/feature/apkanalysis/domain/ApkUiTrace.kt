package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put

private const val MAX_UI_LINKS = 8192
private const val MAX_FIELD_OWNERS = 8
private const val ANDROID_ATTR = "http://schemas.android.com/apk/res/android"
private val labelAttributes = setOf("text", "hint", "contentDescription", "textOn", "textOff", "title", "label", "tooltipText")
private data class UiLocation(val entry: String, val index: Int)
private data class UiAnchor(val kind: String, val address: Int, val resource: Int?)

internal fun AnalysisPage.uiTrace(
    file: File, archive: ApkArchive, parts: List<DexAnalysisIndex>, checkpoint: () -> Unit,
) {
    checkpoint()
    val links = UiLinks(this, checkpoint)
    links.resources(archive)
    links.layouts(file, archive)
    if (request.section != "xml" && parts.isNotEmpty()) links.code(parts)
}

private class UiLinks(private val page: AnalysisPage, private val checkpoint: () -> Unit) {
    private val query = page.request.query
    private val showXml = page.request.section != "dex" && page.request.startDex == 0
    private val names = hashMapOf<Int, String>()
    private val layouts = hashMapOf<String, MutableSet<Int>>()
    private val seeds = linkedSetOf<Int>()
    private val handlers = linkedMapOf<String, UiLocation>()
    private val ids = linkedSetOf<Int>()

    private fun MutableSet<Int>.link(id: Int) {
        if (id == 0 || id in this) return
        if (size >= MAX_UI_LINKS) page.skip("resources.arsc", "ui_link_limit") else add(id)
    }

    fun resources(archive: ApkArchive) {
        page.request.resourceId?.let { seeds.link(it) }
        val table = archive.resourceTable
        if (table == null) {
            val entry = archive.files.firstOrNull { it.path == "resources.arsc" }
            if (entry != null) page.skip(entry.path, if (entry.bytes > 32L * 1024 * 1024) "table_size_limit" else "unreadable_table")
            else if (seeds.isNotEmpty()) page.skip("resources.arsc", "missing_table")
            return
        }
        val aliases = hashMapOf<Int, MutableList<Int>>()
        val layoutTargets = hashMapOf<Int, MutableList<Int>>()
        val normalized = query.removePrefix("@").removePrefix("+")
        val term = when {
            normalized.startsWith("R.") -> normalized.removePrefix("R.").replaceFirst('.', '/')
            ".R." in normalized -> normalized.substringBefore(".R.") + ":" + normalized.substringAfter(".R.").replaceFirst('.', '/')
            else -> normalized
        }
        var count = 0
        var paths = 0
        var references = 0
        var textBudget = 8_000_000
        for ((i, resource) in table.resources.withIndex()) {
            if (i % 256 == 0) checkpoint()
            val id = resource.id.toInt()
            names[id] = resource.name
            val type = resource.name.substringAfter(':').substringBefore('/')
            val match = when {
                id == page.request.resourceId -> "resource_id"
                term.isNotBlank() && resource.name.contains(term, true) -> "resource_name"
                else -> null
            }
            if (match != null) seeds.link(id)
            val values = table.values[resource.id].orEmpty()
            for (value in values) {
                if (count++ % 256 == 0) checkpoint()
                if (value.attribute != null) continue
                if (type == "layout" && value.type == 3 && value.value.startsWith("res/") && value.value.endsWith(".xml")) {
                    if (++paths <= MAX_UI_LINKS) layouts.getOrPut(value.value) { linkedSetOf() }.add(id)
                    else if (paths == MAX_UI_LINKS + 1) page.skip("resources.arsc", "layout_path_limit")
                }
                if (value.type == 1 && value.reference != null && (type == "string" || type == "layout" || type == "id")) {
                    if (++references <= MAX_UI_LINKS) {
                        val target = value.reference.toInt()
                        aliases.getOrPut(target) { mutableListOf() }.add(id)
                        if (type == "layout") layoutTargets.getOrPut(id) { mutableListOf() }.add(target)
                    } else if (references == MAX_UI_LINKS + 1) page.skip("resources.arsc", "alias_limit")
                }
                val text = value.value.takeIf { type == "string" && value.type == 3 }
                if (match == null) {
                    if (query.isEmpty() || text == null || resource.value == null || textBudget < 0) continue
                    textBudget -= text.length
                    if (textBudget < 0) {
                        page.skip("resources.arsc", "string_match_limit")
                        continue
                    }
                    if (!text.contains(query, true)) continue
                    seeds.link(id)
                }
                if (showXml) page.add {
                    put("kind", "resource")
                    put("evidence", match ?: "string_value")
                    put("resourceId", id.resourceHex())
                    put("name", resource.name)
                    put("configurations", resource.configurations)
                    put("configuration", value.config.raw)
                    put("locale", value.config.locale)
                    put("density", value.config.density)
                    put("sdk", value.config.sdk)
                    if (text != null) snippet(text, query)
                    if (type == "layout" && value.type == 3) put("entry", value.value)
                    if (value.reference != null) put("targetId", value.reference.toInt().resourceHex())
                }
            }
        }
        if (page.request.resourceId != null && page.request.resourceId !in names) page.skip("resources.arsc", "unknown_resource_id")
        val roots = seeds.toList()
        followAliases(roots, layoutTargets, forward = true)
        followAliases(roots, aliases, forward = false)
    }

    private fun followAliases(roots: List<Int>, edges: Map<Int, List<Int>>, forward: Boolean) {
        if (edges.isEmpty()) return
        val queue = ArrayDeque(roots)
        val visited = roots.toMutableSet()
        while (queue.isNotEmpty()) {
            checkpoint()
            val current = queue.removeFirst()
            for ((i, next) in edges[current].orEmpty().withIndex()) {
                if (i % 256 == 0) checkpoint()
                if (forward && names[next]?.substringAfter(':')?.startsWith("layout/") != true) continue
                if (!visited.add(next)) continue
                val known = next in seeds
                seeds.link(next)
                if (next !in seeds) continue
                queue.addLast(next)
                if (showXml && !known) page.add {
                    val alias = if (forward) current else next
                    val target = if (forward) next else current
                    put("kind", "resource_alias")
                    put("evidence", "table_reference")
                    put("resourceId", alias.resourceHex())
                    put("name", names[alias])
                    put("targetId", target.resourceHex())
                }
            }
        }
    }

    fun layouts(file: File, archive: ApkArchive) {
        ids.addAll(seeds)
        var remaining = 16L * 1024 * 1024
        var entries = 0
        var textBudget = 8_000_000
        ZipFile(file).use { zip ->
            for (path in layouts.keys) {
                checkpoint()
                if (zip.getEntry(path) == null) page.skip(path, "missing_layout")
            }
            for (entry in archive.files) {
                checkpoint()
                val path = entry.path
                if (path !in layouts && !(path.endsWith(".xml") &&
                        (path.startsWith("res/layout/") || path.startsWith("res/layout-")))) continue
                if (entry.bytes > XML_ENTRY_LIMIT) {
                    page.skip(path, "xml_entry_limit")
                    continue
                }
                if (++entries > 1024 || entry.bytes > remaining) {
                    page.skip(path, "xml_batch_limit")
                    break
                }
                remaining -= entry.bytes
                val xml = try {
                    parseBinaryXml(zip.readApkEntry(path, XML_ENTRY_LIMIT, checkpoint), checkpoint)
                } catch (_: IOException) {
                    null
                }
                if (xml == null) {
                    page.skip(path, "unreadable_layout")
                    continue
                }
                val layoutIds = layouts[path].orEmpty()
                val byLayout = layoutIds.any { it in seeds }
                var matched = false
                for ((index, node) in xml.elements.withIndex()) {
                    if (index % 64 == 0) checkpoint()
                    val view = node.attributes.singleOrNull { it.namespace == ANDROID_ATTR && it.name == "id" }?.referenceId?.takeIf { it != 0 }
                    val click = node.attributes.singleOrNull { it.namespace == ANDROID_ATTR && it.name == "onClick" }
                    val handler = click?.takeIf { it.referenceId == null }?.value?.takeIf {
                        it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl)
                    }
                    val attribute = node.attributes.firstOrNull { attr ->
                        if (attr.referenceId != null) return@firstOrNull attr.referenceId in seeds
                        if (query.isEmpty() || attr.name !in labelAttributes || textBudget < 0) return@firstOrNull false
                        textBudget -= attr.value.length
                        if (textBudget < 0) page.skip(path, "xml_text_limit")
                        textBudget >= 0 && attr.value.contains(query, true)
                    }
                    if (attribute == null && !(byLayout && (index == 0 || view != null || click != null))) continue
                    matched = true
                    val label = node.attributes.firstOrNull { it.name in labelAttributes && it.namespace == ANDROID_ATTR }
                    val labelId = label?.referenceId?.takeIf { it != 0 }
                    if (labelId != null && (view == attribute?.referenceId && view != null || byLayout)) ids.link(labelId)
                    if (view != null) ids.link(view)
                    if (click != null) {
                        if (handler == null) page.skip(path, "unresolved_onclick")
                        else if (handlers.size >= MAX_UI_LINKS && handler !in handlers) page.skip(path, "handler_limit")
                        else handlers.putIfAbsent(handler, UiLocation(path, index))
                    }
                    if (showXml) page.add {
                        put("kind", "layout")
                        put("entry", path)
                        put("index", index)
                        put("element", node.name)
                        put("evidence", when {
                            attribute == null -> "layout_resource"
                            attribute.referenceId != null -> "xml_reference"
                            else -> "xml_literal"
                        })
                        if (layoutIds.size == 1) put("layoutId", layoutIds.first().resourceHex())
                        if (layoutIds.size > 1) put("layoutIds", JsonArray(layoutIds.take(8).map { JsonPrimitive(it.resourceHex()) }))
                        if (attribute != null) {
                            put("attribute", attribute.name)
                            put("namespace", attribute.namespace)
                            if (attribute.referenceId != null) put("resourceId", attribute.referenceId.resourceHex())
                            else snippet(attribute.value, query)
                        }
                        if (label != null && label != attribute) {
                            put("labelAttribute", label.name)
                            if (labelId != null) {
                                put("labelResourceId", labelId.resourceHex())
                                put("labelName", names[labelId])
                            } else if (attribute?.referenceId != null || attribute == null) snippet(label.value, query)
                        }
                        if (view != null) {
                            put("viewId", view.resourceHex())
                            put("viewName", names[view])
                        }
                        if (handler != null) {
                            put("onClick", handler)
                            put("clickEvidence", "xml_declaration")
                        }
                    }
                }
                if (matched) {
                    if (layoutIds.size > 8) page.skip(path, "shared_layout_limit")
                    for (id in layoutIds) ids.link(id)
                }
            }
        }
    }

    fun code(parts: List<DexAnalysisIndex>) {
        val fields = linkedMapOf<String, MutableMap<String, Int>>()
        for ((i, id) in ids.withIndex()) {
            if (i % 256 == 0) checkpoint()
            val name = names[id] ?: continue
            val owner = name.substringBefore(':') + ".R\$" + name.substringAfter(':').substringBefore('/')
            if (owner !in fields && fields.size >= MAX_FIELD_OWNERS) {
                page.skip("resources.arsc", "field_owner_limit")
                continue
            }
            val members = fields.getOrPut(owner) { hashMapOf() }
            val key = name.substringAfter('/').replace('.', '_')
            if (members.put(key, id) != null) {
                members[key] = 0
                page.skip("resources.arsc", "ambiguous_field_name")
            }
        }
        for (part in parts) {
            checkpoint()
            if (!part.callsComplete) page.skip(part.dex, "partial_references")
            if (query.isNotEmpty() && !part.stringsComplete) page.skip(part.dex, "partial_literals")
            if (part.dynamicCalls != 0) page.skip(part.dex, "unresolved_invoke_custom")
            val anchors = arrayOfNulls<UiAnchor>(part.count)
            fun JsonObjectBuilder.caller(id: Int) {
                put("dex", part.dex)
                put("methodIndex", id)
                methodFields(part.method(id))
            }
            fun hit(method: Int, address: Int, kind: String, resource: Int?, evidence: String, extra: JsonObjectBuilder.() -> Unit = {}) {
                if (anchors[method] == null) anchors[method] = UiAnchor(kind, address, resource)
                page.add {
                    put("kind", kind)
                    put("evidence", evidence)
                    caller(method)
                    put("address", address)
                    if (resource != null) {
                        put("resourceId", resource.resourceHex())
                        put("name", names[resource])
                    }
                    extra()
                }
            }
            if (handlers.isNotEmpty()) part.methods { id, method, flags ->
                val location = handlers[method.name] ?: return@methods
                if (flags and 1 == 0 || flags and 0x400 != 0 || method.descriptor != "(Landroid/view/View;)V") return@methods
                page.add {
                    put("kind", "xml_handler_candidate")
                    put("evidence", "public_name_and_view_descriptor")
                    put("entry", location.entry)
                    put("index", location.index)
                    caller(id)
                }
            }
            if (query.isNotEmpty()) part.sites(strings = true) { id, address, op, _, text ->
                if (text?.contains(query, true) == true) hit(id, address, "string", null, "dex_literal") {
                    put("opcode", dexOpcode(op, "040")?.mnemonic)
                    snippet(text, query)
                }
            }
            for ((owner, members) in fields) {
                checkpoint()
                val filter = page.request.copy(section = "field", className = owner, descriptor = "I")
                part.references(filter) { id, address, op, _, field ->
                    if (op != 0x60 || field == null) return@references
                    val resource = members[field.name]?.takeIf { it != 0 } ?: return@references
                    hit(id, address, "resource_field", resource, "sget_resource_name") {
                        put("fieldOwner", field.owner)
                        put("fieldName", field.name)
                    }
                }
            }
            if (ids.isNotEmpty()) part.resourceSites(ids) { id, address, resource ->
                hit(id, address, "integer_candidate", resource, "numeric_equality_only")
            }
            if (anchors.all { it == null }) continue
            val calls = arrayOfNulls<String>(part.count)
            part.sites(strings = false) { id, address, op, target, _ ->
                val anchor = anchors[id] ?: return@sites
                val kind = calls[target] ?: part.method(target).uiCall().also { calls[target] = it }
                if (kind.isEmpty()) return@sites
                page.add {
                    val callee = part.method(target)
                    put("kind", kind)
                    put("evidence", "invoke_in_same_method_only")
                    caller(id)
                    put("address", address)
                    put("opcode", dexOpcode(op, "040")?.mnemonic)
                    put("calleeClass", callee.owner)
                    put("calleeName", callee.name)
                    put("anchorKind", anchor.kind)
                    put("anchorAddress", anchor.address)
                    if (anchor.resource != null) put("resourceId", anchor.resource.resourceHex())
                }
            }
        }
    }
}

private fun MethodKey.uiCall(): String = when {
    name == "setOnClickListener" && descriptor == "(Landroid/view/View\$OnClickListener;)V" ||
        name == "setOnLongClickListener" && descriptor == "(Landroid/view/View\$OnLongClickListener;)V" ||
        name == "setOnItemClickListener" && descriptor == "(Landroid/widget/AdapterView\$OnItemClickListener;)V" ||
        name == "setOnCheckedChangeListener" && descriptor == "(Landroid/widget/CompoundButton\$OnCheckedChangeListener;)V" -> "listener_candidate"
    (owner.startsWith("androidx.compose.") || owner.startsWith("androidx.activity.compose.")) &&
        name.substringBefore('-').substringBefore('$') in composeCalls -> "compose_candidate"
    name == "findViewById" && descriptor.startsWith("(I)") || name == "setContentView" && descriptor == "(I)V" ||
        name == "setText" && (descriptor == "(I)V" || descriptor == "(Ljava/lang/CharSequence;)V") ||
        name == "inflate" && descriptor.startsWith("(ILandroid/view/ViewGroup;") -> "view_call_candidate"
    else -> ""
}

private val composeCalls = setOf("Text", "BasicText", "Button", "TextButton", "IconButton", "clickable", "combinedClickable",
    "stringResource", "pluralStringResource", "setContent", "Icon", "TextField", "OutlinedTextField")
