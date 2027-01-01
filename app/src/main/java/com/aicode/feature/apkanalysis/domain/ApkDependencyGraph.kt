package com.aicode.feature.apkanalysis.domain

import java.io.File
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_DEPENDENCIES = 4096
private const val MAX_DECLARATIONS = 100_000
private const val MAX_OBSERVATIONS = 1_200_000

internal fun AnalysisPage.dependencyGraph(
    file: File, archive: ApkArchive, parts: List<DexAnalysisIndex>, checkpoint: () -> Unit,
) {
    checkpoint()
    if (request.section == "native") nativeDependencies(file, archive, checkpoint)
    else packageDependencies(parts, checkpoint)
}

private class Owner(val name: String, query: String) {
    val pkg = name.substringBeforeLast('.', "")
    val matches = pkg.contains(query, true)
}

private data class PackageLink(val from: String, val to: String, val relation: String)

private class LinkEvidence(
    val part: DexAnalysisIndex, val owner: String, val target: String,
    val caller: Int, val address: Int, val opcode: Int, val reference: Int,
) {
    var count = 1
}

private fun AnalysisPage.packageDependencies(parts: List<DexAnalysisIndex>, checkpoint: () -> Unit) {
    val calls = request.section == "packages"
    val edges = sortedMapOf<PackageLink, LinkEvidence>(compareBy<PackageLink>({ it.from }, { it.to }, { it.relation }))
    val definitions = HashMap<String, Int>()
    var definitionChars = 4_000_000
    var remainingText = 32_000_000
    var observations = 0
    var stopped = false
    val query = request.query
    fun observe(
        part: DexAnalysisIndex, owner: Owner, target: Owner, relation: String,
        caller: Int = -1, address: Int = -1, opcode: Int = -1, reference: Int = -1,
    ) {
        if (observations++ % 512 == 0) checkpoint()
        if (observations > MAX_OBSERVATIONS) {
            skip(part.dex, "dependency_scan_limit")
            stopped = true
            return
        }
        if (!owner.matches && !target.matches) return
        val key = PackageLink(owner.pkg, target.pkg, relation)
        val existing = edges[key]
        if (existing != null) existing.count++
        else if (edges.size >= MAX_DEPENDENCIES) {
            skip(part.dex, "dependency_edge_limit")
            stopped = true
        } else edges[key] = LinkEvidence(part, owner.name, target.name, caller, address, opcode, reference)
    }
    for (part in parts) {
        checkpoint()
        if (!part.classesComplete) skip(part.dex, "partial_classes")
        if (calls) {
            if (!part.callsComplete) skip(part.dex, "partial_calls")
            dynamicCalls += part.dynamicCalls
        }
        if (!calls || definitionChars >= 0) part.relations { owner, parent, iface ->
            if (!iface && definitionChars >= 0) {
                definitionChars -= owner.length
                if (definitionChars < 0 || definitions.size >= MAX_DECLARATIONS) {
                    definitionChars = -1
                    skip(part.dex, "definition_limit")
                } else {
                    val count = (definitions[owner] ?: 0) + 1
                    if (count > 1) ambiguous = true
                    definitions[owner] = count
                }
            }
            if (!calls && !stopped && parent.isNotEmpty()) {
                observe(part, Owner(owner, query), Owner(parent, query), if (iface) "interface" else "superclass")
            }
        }
        if (!calls || stopped) continue
        val owners = arrayOfNulls<Owner>(part.count)
        fun owner(id: Int): Owner = owners[id] ?: part.method(id).let {
            remainingText -= it.owner.length + it.name.length + it.descriptor.length
            Owner(it.owner, query).also { value -> owners[id] = value }
        }
        part.sites(strings = false) { caller, address, opcode, target, _ ->
            if (stopped) return@sites
            val from = owner(caller)
            val to = owner(target)
            if (remainingText < 0) {
                skip(part.dex, "dependency_text_limit")
                stopped = true
            } else observe(part, from, to, "invoke", caller, address, opcode, target)
        }
    }
    val ordered = edges.entries.sortedByDescending { it.value.count }
    for ((link, sample) in ordered) {
        checkpoint()
        add {
            put("fromPackage", link.from)
            put("toPackage", link.to)
            put("relation", link.relation)
            put("count", sample.count)
            put("sample", buildJsonObject {
                put("dex", sample.part.dex)
                put("className", sample.owner)
                put("targetClassName", sample.target)
                if (definitionChars >= 0) {
                    put("sourceDefinitionsInBatch", definitions[sample.owner] ?: 0)
                    put("targetDefinitionsInBatch", definitions[sample.target] ?: 0)
                }
                if (calls) {
                    put("methodIndex", sample.caller)
                    put("memberName", sample.part.method(sample.caller).name)
                    put("address", sample.address)
                    put("opcode", dexOpcode(sample.opcode, "040")?.mnemonic)
                    put("declaredMethodIndex", sample.reference)
                    put("targetMemberName", sample.part.method(sample.reference).name)
                }
            })
        }
    }
}

private class NativeNode(val library: ApkLibrary, val header: ElfHeader) {
    val path = library.file.path
    val filename = path.substringAfterLast('/')
    val needed = linkedSetOf<String>()
    var dynamicAvailable = false
    var soname: String? = null
    var metadata: NativeMetadata? = null
    val imports = linkedSetOf<String>()
    val exports = linkedSetOf<String>()
    var jniCount = 0
    var jniExample: String? = null
    var symbolsAvailable = false
    var matchesQuery = false

    fun compatible(other: NativeNode) = library.abi == other.library.abi && header.machine == other.header.machine &&
        header.bits == other.header.bits && header.endian == other.header.endian

    fun evidence() = buildJsonObject {
        put("entry", path)
        put("dynamicAvailable", dynamicAvailable)
        put("symbolsAvailable", symbolsAvailable)
        put("soname", soname)
        put("machine", header.machine)
        put("bits", header.bits)
        put("endian", header.endian)
        put("buildId", metadata?.buildId)
        put("hasDebugInfo", metadata?.hasDebugInfo)
        put("hasSymbolTable", metadata?.hasSymbolTable)
        if (symbolsAvailable) {
            put("publicImportNames", imports.size)
            put("publicExportNames", exports.size)
            put("jniExportNames", jniCount)
            put("jniExample", jniExample?.abbreviated())
        }
    }
}

private fun String.abbreviated() = take(160).dropLastWhile(Char::isHighSurrogate)

private class NativeBudget {
    val tables = ElfTableBudget(records = 1_000_000, stringBytes = 16_000_000)
    var bytes = 128L * 1024 * 1024
    var dynamicNames = 16_384
    var dynamicChars = 512_000
    var symbols = 100_000
    var symbolChars = 3_000_000

    fun name(value: String): String {
        dynamicChars -= value.length
        if (--dynamicNames < 0 || dynamicChars < 0 || value.length > 512) throw ApkLimitExceeded()
        if (value.isEmpty() || value.any(Char::isISOControl) || '\ufffd' in value) throw InvalidApk()
        return value
    }
}

private fun AnalysisPage.readNode(
    node: NativeNode, zip: ZipFile, cache: File, budget: NativeBudget, checkpoint: () -> Unit,
) {
    val file = node.library.file
    val path = file.path
    if (node.header.sectionHeaders == 0) return skip(path, "no_section_table")
    if (file.bytes > DEX_BATCH_BYTES) return skip(path, "library_size")
    if (file.bytes > budget.bytes) return skip(path, "native_bytes_limit")
    budget.bytes -= file.bytes
    try {
        val tables = ElfTables(zip.entryBuffer(file, cache, checkpoint), node.header, checkpoint, budget.tables)
        node.dynamicAvailable = tables.dynamicNames({ node.needed.add(budget.name(it)) }) { name ->
            if (node.soname != null && node.soname != name) {
                ambiguous = true
                throw InvalidApk()
            }
            node.soname = budget.name(name)
        }
        if (!node.dynamicAvailable) skip(path, "no_dynamic_section")
        node.metadata = tables.metadata()
        node.symbolsAvailable = tables.symbols { symbol ->
            val name = symbol.name
            budget.symbolChars -= name.length
            if (--budget.symbols < 0 || budget.symbolChars < 0) throw ApkLimitExceeded()
            if ('\ufffd' in name) throw InvalidApk()
            if (name.contains(request.query, true)) node.matchesQuery = true
            if (symbol.imported) node.imports.add(name)
            else if (node.exports.add(name) && name.isJniExportName()) {
                node.jniCount++
                if (node.jniExample == null) node.jniExample = name
            }
        }
        if (!node.symbolsAvailable) skip(path, "no_dynamic_symbols")
    } catch (_: InvalidApk) {
        skip(path, "malformed_elf")
    } catch (_: ApkLimitExceeded) {
        skip(path, "elf_limit")
    } catch (_: ZipException) {
        skip(path, "unreadable_library")
    }
}

private fun AnalysisPage.nativeDependencies(file: File, archive: ApkArchive, checkpoint: () -> Unit) {
    val budget = NativeBudget()
    val nodes = mutableListOf<NativeNode>()
    val providers = mutableMapOf<String, MutableList<NativeNode>>()
    fun String.hit() = contains(request.query, true)
    ZipFile(file).use { zip ->
        for (library in archive.libraries) {
            checkpoint()
            val header = library.header
            if (header == null) {
                skip(library.file.path, "header_unavailable")
                continue
            }
            val node = NativeNode(library, header)
            readNode(node, zip, requireNotNull(file.absoluteFile.parentFile), budget, checkpoint)
            if (!node.dynamicAvailable) {
                node.needed.clear()
                node.soname = null
            }
            if (node.path.hit() || header.machine.hit() || node.soname?.hit() == true || node.metadata?.buildId?.hit() == true) {
                node.matchesQuery = true
            }
            nodes.add(node)
            providers.getOrPut(node.filename) { mutableListOf() }.add(node)
            node.soname?.takeIf { it != node.filename }?.let { providers.getOrPut(it) { mutableListOf() }.add(node) }
        }
    }
    var links = 0
    for (source in nodes) {
        checkpoint()
        if (source.needed.isEmpty() && source.matchesQuery) add {
            put("kind", "library")
            put("abi", source.library.abi)
            put("source", source.evidence())
        }
        for (needed in source.needed) {
            checkpoint()
            val named = providers[needed].orEmpty()
            val candidates = named.filter { source.compatible(it) }
            if (candidates.size > 1) ambiguous = true
            val matches = source.matchesQuery || needed.hit()
            if (candidates.isEmpty()) {
                if (!matches) continue
                if (++links > MAX_DEPENDENCIES) return skip(source.path, "dependency_edge_limit")
                add {
                    put("kind", "needed")
                    put("abi", source.library.abi)
                    put("source", source.evidence())
                    put("needed", needed)
                    put("candidates", 0)
                    put("resolution", if (named.isEmpty()) "unresolved" else "incompatible_abi_or_architecture")
                }
                continue
            }
            for (target in candidates) {
                if (!matches && !target.matchesQuery) continue
                if (++links > MAX_DEPENDENCIES) return skip(source.path, "dependency_edge_limit")
                add {
                    put("kind", "needed")
                    put("abi", source.library.abi)
                    put("source", source.evidence())
                    put("needed", needed)
                    put("candidates", candidates.size)
                    put("resolution", if (candidates.size > 1) "ambiguous" else "candidate")
                    put("matchedBy", if (target.soname == needed) "soname" else "filename")
                    put("target", target.evidence())
                    if (source.symbolsAvailable && target.symbolsAvailable) {
                        var example: String? = null
                        var shared = 0
                        for ((i, name) in source.imports.withIndex()) {
                            if (i % 256 == 0) checkpoint()
                            if (name !in target.exports) continue
                            if (example == null) example = name
                            shared++
                        }
                        put("importExportNameMatches", shared)
                        put("matchExample", example?.abbreviated())
                    }
                }
            }
        }
    }
}
