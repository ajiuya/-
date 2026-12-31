package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.SourceStructure
import com.aicode.feature.agent.domain.analysis.parseSource
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.put

private val sourceTypes = setOf("class", "interface", "object", "enum", "record")
private val functionModifiers = setOf("public", "private", "internal", "protected", "open", "final", "abstract", "override",
    "inline", "infix", "operator", "tailrec", "external", "actual", "expect")

private fun SourceStructure.suspendFunction(start: Int): Boolean {
    var i = start - 1
    while (word(i) in functionModifiers) i--
    return word(i) == "suspend"
}

private val unsupportedTypeTokens = setOf("@", "(", "?", "[")
private val kotlinPrimitives = mapOf("Int" to "int", "Boolean" to "boolean", "Byte" to "byte", "Short" to "short",
    "Long" to "long", "Float" to "float", "Double" to "double", "Char" to "char")
private data class LinkDefinition(val dex: String, val id: Int?, val descriptor: String?)
private data class LinkName(val owner: String, val member: String?, val parameters: List<String>)
private data class LinkTarget(val definition: LinkDefinition, val name: LinkName)
private data class SourceHit(
    val target: LinkTarget, val path: String, val kind: String, val line: Int, val column: Int, val evidence: String,
)

private fun ApkStudy.linkDefinitions(frame: RetraceFrame): List<LinkDefinition> {
    val result = mutableListOf<LinkDefinition>()
    val owners = setOf(frame.owner.hashCode())
    for (part in parts) {
        if (frame.member == null) {
            if (!part.classesComplete) page.skip(part.dex, "partial_classes")
            part.relations { owner, _, iface ->
                if (!iface && owner == frame.owner) {
                    if (result.size < 256) result.add(LinkDefinition(part.dex, null, null))
                    else page.skip(part.dex, "definition_limit")
                }
            }
        } else {
            if (!part.membersComplete) page.skip(part.dex, "partial_members")
            part.methods(owners) { id, method, flags ->
                if (flags == -1 || method.owner != frame.owner || method.name != frame.member) return@methods
                if (request.descriptor != null && request.descriptor != method.descriptor) return@methods
                if (result.size < 256) result.add(LinkDefinition(part.dex, id, method.descriptor))
                else page.skip(part.dex, "definition_limit")
            }
        }
    }
    if (result.isEmpty()) page.skip("dex", "definition_not_found")
    if (result.size > 1) page.ambiguous = true
    return result
}

private fun String.dexParameterNames(): List<String> {
    val types = mutableListOf<String>()
    var cursor = 1
    while (cursor < length && get(cursor) != ')') {
        val start = cursor
        while (getOrNull(cursor) == '[') cursor++
        cursor = if (getOrNull(cursor) == 'L') indexOf(';', cursor) + 1 else cursor + 1
        if (cursor <= start || cursor > length) throw InvalidApk()
        types.add(methodDescriptorToName(substring(start, cursor)) ?: throw InvalidApk())
    }
    return types
}

private fun RetraceOriginal.linkName(): LinkName? {
    val value = signature ?: return LinkName(owner, null, emptyList())
    if ('(' !in value || !value.endsWith(')')) return null
    val names = value.substringAfter('(').dropLast(1)
    if (names.count { it == ',' } >= 512) return null
    return LinkName(owner, member, if (names.isBlank()) emptyList() else names.split(',').map { it.trim() })
}

private fun ApkStudy.linkTargets(frame: RetraceFrame, definitions: List<LinkDefinition>): List<LinkTarget> {
    val mapping = request.mappingPath?.let { request.readRetraceMapping(extras.getValue(it), listOf(frame), checkpoint) }
    if (mapping != null && mapping.skipped > 0) page.skip("mapping", "partial_mapping")
    val originals = mapping?.matches?.get(frame).orEmpty().mapNotNull { it.linkName() }.distinct()
    if (originals.size > 1) page.ambiguous = true
    val targets = mutableListOf<LinkTarget>()
    for (definition in definitions) {
        checkpoint()
        val types = definition.descriptor?.dexParameterNames().orEmpty()
        if (mapping == null) {
            targets.add(LinkTarget(definition, LinkName(frame.owner, frame.member, types)))
            continue
        }
        val previous = targets.size
        for (original in originals) {
            if (types.size != original.parameters.size || types.indices.any { i ->
                    val type = types[i]
                    type.substringBefore('[') in kotlinPrimitives.values && type != original.parameters[i]
                }) continue
            if (targets.size >= 1024) {
                page.skip("mapping", "link_limit")
                return targets
            }
            targets.add(LinkTarget(definition, original))
        }
        if (targets.size == previous) page.skip("mapping", "unmapped_definition")
    }
    return targets
}

private fun SourceStructure.packagePrefix(): String {
    val index = tokens.indexOfFirst { it.text == "package" }
    if (index == -1) return ""
    var i = index + 1
    return buildString {
        while (tokens.getOrNull(i)?.identifier == true) {
            append(tokens[i].name).append('.')
            if (word(i + 1) != ".") break
            i += 2
        }
    }
}

private fun SourceStructure.parameterType(start: Int, end: Int, kotlin: Boolean): String? {
    val names = if (kotlin) {
        val colon = (start until end).firstOrNull { word(it) == ":" } ?: return null
        (colon + 1) until end
    } else {
        val last = (end - 1 downTo start).firstOrNull { tokens[it].identifier } ?: return null
        start until last
    }
    val type = names.firstOrNull { tokens[it].identifier && word(it) != "final" } ?: return null
    if (names.any { word(it) in unsupportedTypeTokens } || word(type - 1) == "@") return null
    var last = type
    while (last + 2 in names && word(last + 1) == "." && tokens[last + 2].identifier) last += 2
    val name = tokens[last].name
    if (name.length == 1 || name == "Array" || word(last + 1) == "." || word(start) == "vararg") return null
    return if (kotlin) kotlinPrimitives[name] ?: name else name
}

private fun SourceStructure.parameterTypes(index: Int, kotlin: Boolean): List<String?>? {
    if (word(index + 1) != "(" || kotlin && word(index - 1) == ".") return null
    val types = mutableListOf<String?>()
    var depth = 0
    var start = index + 2
    var defaultAt = -1
    for (i in start until minOf(tokens.size, index + 2048)) {
        val token = word(i)
        when {
            depth == 0 && (token == "," || token == ")") -> {
                if (i > start) types.add(parameterType(start, if (defaultAt < 0) i else defaultAt, kotlin))
                if (token == ")") return types
                start = i + 1
                defaultAt = -1
            }
            depth == 0 && token == "=" -> defaultAt = i
            token == "(" || token == "[" || token == "{" || token == "<" -> depth++
            token == ")" || token == "]" || token == "}" || token == ">" && word(i - 1) != "-" -> depth--
        }
    }
    return null
}

internal fun ApkStudy.sourceLink() {
    val frame = request.retraceFrames().single()
    val definitions = linkDefinitions(frame)
    if (definitions.isEmpty()) return
    val targets = linkTargets(frame, definitions).groupBy { it.name.owner to it.name.member }
    if (targets.isEmpty()) return
    val hits = mutableListOf<SourceHit>()
    var comparisons = 40_000
    for (path in request.sourcePaths) {
        checkpoint()
        val source = try {
            val text = extras.getValue(path).readBytes().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
            parseSource(path.lowercase(), text.replace("\r\n", "\n").replace('\r', '\n'), checkpoint)
        } catch (_: CharacterCodingException) {
            page.skip(path, "invalid_utf8")
            continue
        } catch (_: AnalysisLimit) {
            page.skip(path, "source_limit")
            continue
        }
        if (!source.complete) {
            page.skip(path, "incomplete_source")
            continue
        }
        val kotlin = path.endsWith(".kt", true)
        val prefix = source.packagePrefix()
        val facade = path.substringAfterLast('/').substringBeforeLast('.').replaceFirstChar { it.uppercaseChar() } + "Kt"
        source.visit(checkpoint) { i, token, declaration, scopes ->
            if (declaration == null || comparisons <= 0) return@visit
            val isType = declaration.kind in sourceTypes
            if (frame.member == null && !isType || frame.member != null && !declaration.callable) return@visit
            if (scopes.any { it.kind !in sourceTypes }) return@visit
            val topLevel = !isType && scopes.isEmpty()
            if (topLevel && !kotlin) return@visit
            val parent = declaration.owner?.replace('.', '$')
            val owner = when {
                isType -> if (parent == null) token.name else "$parent\$${token.name}"
                topLevel -> facade
                else -> parent ?: return@visit
            }
            val member = when {
                isType -> null
                declaration.kind == "constructor" -> "<init>"
                else -> token.name
            }
            val matches = targets[prefix + owner to member] ?: return@visit
            val types = if (isType) emptyList() else source.parameterTypes(i, kotlin)
            val suspending = kotlin && declaration.kind == "function" && source.suspendFunction(declaration.start)
            for (target in matches) {
                if (--comparisons <= 0 || hits.size >= 2048) {
                    comparisons = 0
                    page.skip(path, "source_candidates_limit")
                    return@visit
                }
                val parameters = target.name.parameters
                // Only suspend declarations have an implicit trailing continuation; ordinary methods can accept one explicitly.
                if (suspending && (parameters.lastOrNull() != "kotlin.coroutines.Continuation" ||
                        target.definition.descriptor?.endsWith(")Ljava/lang/Object;") != true)) continue
                val arity = parameters.size - if (suspending) 1 else 0
                if (types != null && (types.size != arity || types.indices.any { n ->
                        val type = types[n]
                        type != null && type != parameters[n].substringAfterLast('.').substringAfterLast('$')
                    })) continue
                val evidence = when {
                    isType -> "package_and_type_declaration"
                    suspending -> "kotlin_suspend_continuation_abi"
                    topLevel -> "package_file_facade_and_function"
                    types == null -> "package_owner_and_method"
                    types.any { it == null } -> "package_owner_method_and_arity"
                    else -> "package_owner_method_and_parameter_types"
                }
                hits.add(SourceHit(target, path, declaration.kind, token.line, token.column, evidence))
            }
        }
        if (comparisons <= 0) break
    }
    if (hits.isEmpty()) return page.skip("sources", "declaration_not_found")
    if (hits.size > 1) page.ambiguous = true
    for (hit in hits) {
        checkpoint()
        val (definition, name) = hit.target
        page.add {
            put("className", frame.owner)
            put("memberName", frame.member)
            put("descriptor", definition.descriptor)
            put("dex", definition.dex)
            put("methodIndex", definition.id)
            put("mappingMatch", if (request.mappingPath == null) "not_supplied" else "user_supplied_unverified")
            put("sourceClass", name.owner)
            put("sourceMember", name.member)
            put("sourcePath", hit.path)
            put("line", hit.line)
            put("column", hit.column)
            put("kind", hit.kind)
            put("evidence", hit.evidence)
            put("candidates", hits.size)
        }
    }
}
