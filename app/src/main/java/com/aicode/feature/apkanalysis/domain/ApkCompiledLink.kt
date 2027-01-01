package com.aicode.feature.apkanalysis.domain

import kotlinx.serialization.json.put

private data class CompiledRule(
    val declaration: LinkDeclaration, val evidence: String,
    val prototype: String? = null, val residual: String? = null, val ambiguous: Boolean = false,
)

private class MappingMember(
    val original: RetraceOriginal, val prototype: String, val residual: String?,
    val block: String, val range: String?, val sequence: Int,
)

private data class CompiledHit(
    val declaration: LinkDeclaration, val dex: String, val owner: String, val classIndex: Int?,
    val index: Int?, val name: String?, val descriptor: String?,
)

private class LinkBudget(private val page: AnalysisPage) {
    var mappingChars = 2_000_000
    var comparisons = 40_000
    var rules = 2048

    fun compare(): Boolean {
        if (--comparisons == -1) page.skip("sources", "source_candidates_limit")
        return comparisons >= 0
    }
}

private fun ApkStudy.compiledRules(
    owner: String, declarations: List<LinkDeclaration>, budget: LinkBudget,
): Map<String?, Set<CompiledRule>> {
    val rules = mutableMapOf<String?, MutableSet<CompiledRule>>()
    fun add(name: String?, rule: CompiledRule) {
        if (rule in rules[name].orEmpty()) return
        if (--budget.rules < 0) return page.skip("mapping", "link_limit")
        rules.getOrPut(name) { linkedSetOf() }.add(rule)
    }
    val methods = declarations.filter { it.member != null }.groupBy { it.owner to it.member }
    val index = mapping
    val originals = index?.originals(owner).orEmpty()
    if (originals.size > 1) page.ambiguous = true
    val members = mutableMapOf<String, MutableList<MappingMember>>()
    val mapped = mutableSetOf<LinkDeclaration>()
    val invalid = mutableSetOf<String>()
    var partial = false
    if (index != null && originals.isNotEmpty() && methods.isNotEmpty()) {
        if (index.skippedMembers(owner) > 0) page.skip("mapping", "partial_mapping")
        val frame = RetraceFrame(owner, null, null)
        var count = 0
        index.visitSignatures(owner) { originalOwner, signature, name, residual ->
            if ('(' !in signature || budget.mappingChars < 0 || name == "<clinit>") return@visitSignatures
            budget.mappingChars -= originalOwner.length + signature.length + name.length + (residual?.length ?: 0)
            if (++count > 8192 || budget.mappingChars < 0) return@visitSignatures
            val original = frame.original(originalOwner, signature)
            val prototype = original?.prototype()
            if (original == null || prototype == null || name != "<init>" && !name.uiIdentifier()) {
                invalid.add(name)
                if (original != null) methods[original.owner to original.member]?.let {
                    mapped.addAll(it)
                    page.skip("mapping", "invalid_method_signature")
                }
                return@visitSignatures
            }
            val range = signature.substringBefore(' ').substringBeforeLast(':', "").ifEmpty { null }
            members.getOrPut(name) { mutableListOf() }.add(MappingMember(original, prototype, residual, originalOwner, range, count))
        }
        partial = count > 8192 || budget.mappingChars < 0
        if (partial) page.skip("mapping", "mapping_member_limit")
    }
    for ((name, entries) in members) {
        checkpoint()
        if (entries.none { (it.original.owner to it.original.member) in methods }) continue
        if (name in invalid) page.skip("mapping", "invalid_method_signature")
        val sharedTypes = entries.groupBy { it.residual ?: it.prototype }.filterValues { sameType ->
            sameType.any { it.original != sameType.first().original }
        }.keys
        var first = 0
        while (first < entries.size) {
            val range = entries[first].range
            var last = first
            if (range != null) while (entries.getOrNull(last + 1)?.range == range &&
                entries[last + 1].block == entries[first].block && entries[last + 1].sequence == entries[last].sequence + 1) last++
            val outer = entries[last]
            for (i in first..last) {
                val entry = entries[i]
                val original = entry.original
                val candidates = methods[original.owner to original.member] ?: continue
                for (declaration in candidates) {
                    if (!budget.compare()) break
                    if (!declaration.matches(entry.prototype)) continue
                    mapped.add(declaration)
                    val inline = first != last
                    val ambiguous = inline || (entry.residual ?: entry.prototype) in sharedTypes
                    val evidence = when {
                        inline -> "r8_inline_group"
                        entry.residual != null -> "r8_residual_signature"
                        else -> "r8_method_signature"
                    }
                    add(name, CompiledRule(declaration, evidence, entry.prototype, entry.residual, ambiguous))
                    if (entry !== outer && entry.residual == null && (original.owner != outer.original.owner ||
                            original.member != outer.original.member)) {
                        add(name, CompiledRule(declaration, evidence, outer.prototype, outer.residual, true))
                    }
                }
            }
            first = last + 1
        }
    }
    for (declaration in declarations) {
        if (declaration in mapped || declaration.member != null && declaration.member in members) continue
        if (declaration.member != null && (partial || declaration.member in invalid)) continue
        val evidence = if (declaration.owner == owner) "original_name" else "r8_class_name"
        add(declaration.member, CompiledRule(declaration, evidence))
    }
    return rules
}

internal fun ApkStudy.compiledLink(declarations: List<LinkDeclaration>) {
    if (declarations.size > 1) page.ambiguous = true
    val owners = mutableMapOf<String, MutableList<LinkDeclaration>>()
    for ((sourceOwner, selected) in declarations.groupBy { it.owner }) {
        checkpoint()
        val names = aliases.compiledNames(sourceOwner)
        val mapped = mapping?.compiled(sourceOwner).orEmpty()
        if (mapped.size > 1) page.ambiguous = true
        for (owner in names) {
            if (owner == sourceOwner && mapped.isNotEmpty() && owner !in mapped) continue
            val originals = mapping?.originals(owner).orEmpty()
            if (originals.isNotEmpty() && sourceOwner !in originals) continue
            if (owners.size >= 256) {
                page.skip("mapping", "owner_limit")
                break
            }
            owners.getOrPut(owner) { mutableListOf() }.addAll(selected)
        }
    }
    val budget = LinkBudget(page)
    val rules = owners.mapValues { (owner, selected) -> compiledRules(owner, selected, budget) }
    val methods = rules.filterValues { targets -> targets.keys.any { it != null } }.keys.mapTo(hashSetOf()) { it.hashCode() }
    val classes = rules.values.any { null in it }
    val hits = linkedMapOf<CompiledHit, CompiledRule>()
    fun record(hit: CompiledHit, rule: CompiledRule) {
        if (hits.size >= 2048) return page.skip("dex", "definition_limit")
        val previous = hits.put(hit, rule)
        if (rule.ambiguous || previous != null) page.ambiguous = true
        if (rule.declaration.types?.any { it == null } == true) page.skip("sources", "partial_parameter_types")
    }
    for (part in parts) {
        checkpoint()
        if (classes) {
            if (!part.classesComplete) page.skip(part.dex, "partial_classes")
            var ordinal = 0
            part.relations { owner, _, iface ->
                if (iface) return@relations
                val id = if (part.classesComplete) ordinal++ else null
                for (rule in rules[owner]?.get(null).orEmpty()) {
                    record(CompiledHit(rule.declaration, part.dex, owner, id, null, null, null), rule)
                }
            }
        }
        if (methods.isEmpty()) continue
        if (!part.membersComplete) page.skip(part.dex, "partial_members")
        part.methods(methods) { id, method, flags ->
            if (flags == -1 || budget.comparisons < 0) return@methods
            val targets = rules[method.owner]?.get(method.name) ?: return@methods
            val original = aliases.descriptor(method.descriptor)
            for (rule in targets) {
                if (!budget.compare()) return@methods
                val match = when {
                    rule.residual != null -> rule.residual == method.descriptor
                    rule.prototype != null -> rule.prototype == original
                    else -> rule.declaration.matches(original)
                }
                if (!match) continue
                record(CompiledHit(rule.declaration, part.dex, method.owner, null, id, method.name, method.descriptor), rule)
            }
        }
    }
    if (hits.isEmpty()) return page.skip("dex", "definition_not_found")
    if (hits.size > 1) page.ambiguous = true
    for ((hit, rule) in hits) {
        checkpoint()
        page.add {
            put("className", hit.owner)
            put("memberName", hit.name)
            put("descriptor", hit.descriptor)
            put("dex", hit.dex)
            put("methodIndex", hit.index)
            if (hit.name == null) put("classDefIndex", hit.classIndex)
            put("mappingMatch", mappingStatus)
            put("mappingScope", "declared_owner_only")
            put("mappingEvidence", rule.evidence)
            put("ambiguousOrInlined", page.ambiguous)
            sourceFields(hit.declaration)
            put("candidates", hits.size)
        }
    }
}
