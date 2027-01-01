package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.agent.domain.analysis.AnalysisLimit
import com.aicode.feature.agent.domain.analysis.SourceStructure
import com.aicode.feature.agent.domain.analysis.parseSource
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.JsonObjectBuilder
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
private data class SourceHit(val target: LinkTarget, val declaration: LinkDeclaration)

internal class LinkDeclaration(
    val path: String, val owner: String, val member: String?, val kind: String, val line: Int, val column: Int,
    val types: List<String?>?, val suspending: Boolean, val topLevel: Boolean, private val javaResult: String?,
) {
    fun matches(descriptor: String): Boolean {
        if (javaResult != null && javaResult != methodDescriptorToName(descriptor.substringAfter(')'))) return false
        return matches(descriptor.dexParameterNames(), descriptor)
    }

    fun matches(parameters: List<String>, descriptor: String?): Boolean {
        if (suspending && (parameters.lastOrNull() != "kotlin.coroutines.Continuation" ||
                descriptor?.endsWith(")Ljava/lang/Object;") != true)) return false
        val arity = parameters.size - if (suspending) 1 else 0
        return types == null || types.size == arity && types.indices.all { n ->
            val type = types[n]
            when {
                type == null -> true
                '.' in type -> type == parameters[n].replace('$', '.')
                else -> type == parameters[n].substringAfterLast('.').substringAfterLast('$')
            }
        }
    }
}

internal fun JsonObjectBuilder.sourceFields(declaration: LinkDeclaration) {
    put("sourceClass", declaration.owner)
    put("sourceMember", declaration.member)
    put("sourcePath", declaration.path)
    put("line", declaration.line)
    put("column", declaration.column)
    put("kind", declaration.kind)
    put("evidence", when {
        declaration.member == null -> "package_and_type_declaration"
        declaration.suspending -> "kotlin_suspend_continuation_abi"
        declaration.topLevel -> "package_file_facade_and_function"
        declaration.types == null -> "package_owner_and_method"
        declaration.types.any { it == null } -> "package_owner_method_and_arity"
        else -> "package_owner_method_and_parameter_types"
    })
}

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
    val mapping = request.mappingPath?.let { request.readRetraceMapping(extras.getValue(it), listOf(frame), checkpoint, this.mapping) }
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

private fun SourceStructure.parameterType(start: Int, end: Int, kotlin: Boolean, compiled: Boolean): String? {
    val names = if (kotlin) {
        val colon = (start until end).firstOrNull { word(it) == ":" } ?: return null
        (colon + 1) until end
    } else {
        val last = (end - 1 downTo start).firstOrNull { tokens[it].identifier } ?: return null
        start until last
    }
    val type = names.firstOrNull { tokens[it].identifier && word(it) != "final" } ?: return null
    val nullable = compiled && kotlin && word(names.last) == "?"
    if (names.any { word(it) in unsupportedTypeTokens && !(nullable && it == names.last) } || word(type - 1) == "@") return null
    var last = type
    while (last + 2 in names && word(last + 1) == "." && tokens[last + 2].identifier) last += 2
    val name = tokens[last].name
    if (word(last + 1) == "." || word(start) == "vararg") return null
    if (compiled && last > type && tokens[type].name.firstOrNull()?.isLowerCase() == true) {
        val qualified = (type..last).joinToString("") { tokens[it].name }
        if (!kotlin || !qualified.startsWith("kotlin.")) return qualified
    }
    if (name.length == 1 || name == "Array") return null
    if (kotlin && compiled) {
        if (name == "Any") return "java.lang.Object"
        if (name.endsWith("Array")) kotlinPrimitives[name.removeSuffix("Array")]?.let { return "$it[]" }
        if (nullable && name in kotlinPrimitives) return when (name) {
            "Int" -> "java.lang.Integer"
            "Char" -> "java.lang.Character"
            else -> "java.lang.$name"
        }
    }
    return if (kotlin) kotlinPrimitives[name] ?: name else name
}

private fun SourceStructure.parameterTypes(index: Int, kotlin: Boolean, compiled: Boolean): List<String?>? {
    if (word(index + 1) != "(" || kotlin && word(index - 1) == ".") return null
    val types = mutableListOf<String?>()
    var depth = 0
    var start = index + 2
    var defaultAt = -1
    for (i in start until minOf(tokens.size, index + 2048)) {
        val token = word(i)
        when {
            depth == 0 && (token == "," || token == ")") -> {
                if (i > start) types.add(parameterType(start, if (defaultAt < 0) i else defaultAt, kotlin, compiled))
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

private fun ApkStudy.visitDeclarations(
    path: String, wanted: (String, String?) -> Boolean, accept: (LinkDeclaration) -> Unit,
) {
    checkpoint()
    val kotlin = path.endsWith(".kt", true)
    val selected = request.section == "compiled"
    val source = try {
        val text = extras.getValue(path).readBytes().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        if (selected && !kotlin && "\\u" in text) return page.skip(path, "java_unicode_escape")
        parseSource(path.lowercase(), text.replace("\r\n", "\n").replace('\r', '\n'), checkpoint)
    } catch (_: CharacterCodingException) {
        return page.skip(path, "invalid_utf8")
    } catch (_: AnalysisLimit) {
        return page.skip(path, "source_limit")
    }
    if (!source.complete) return page.skip(path, "incomplete_source")
    val prefix = source.packagePrefix()
    val facade = path.substringAfterLast('/').substringBeforeLast('.').replaceFirstChar { it.uppercaseChar() } + "Kt"
    var cursor = 0
    var braces = 0
    source.visit(checkpoint) { i, token, declaration, scopes ->
        if (declaration == null || !declaration.callable && declaration.kind !in sourceTypes) return@visit
        if (selected) {
            if (token.line != request.sourceLine || request.sourceColumn != null && token.column != request.sourceColumn) return@visit
            while (cursor < i) when (source.word(cursor++)) {
                "{" -> braces++
                "}" -> braces--
            }
            if (braces != scopes.size) return@visit
        }
        if (scopes.any { it.kind !in sourceTypes }) return@visit
        val isType = declaration.kind in sourceTypes
        val topLevel = !isType && scopes.isEmpty()
        if (topLevel && !kotlin) return@visit
        val parent = declaration.owner?.replace('.', '$')
        val owner = prefix + when {
            isType -> if (parent == null) token.name else "$parent\$${token.name}"
            topLevel -> facade
            else -> parent ?: return@visit
        }
        val member = when {
            isType -> null
            declaration.kind == "constructor" -> "<init>"
            else -> token.name
        }
        if (!wanted(owner, member)) return@visit
        val types = if (isType) emptyList() else source.parameterTypes(i, kotlin, selected)
        val suspending = kotlin && declaration.kind == "function" && source.suspendFunction(declaration.start)
        val result = if (selected && !kotlin && declaration.kind == "method") {
            source.word(i - 1).takeIf { it == "void" || it in kotlinPrimitives.values }
        } else null
        accept(LinkDeclaration(path, owner, member, declaration.kind, token.line, token.column, types, suspending, topLevel, result))
    }
}

internal fun ApkStudy.sourceLink() {
    if (request.section == "compiled") {
        val path = request.sourcePaths.single()
        val declarations = mutableListOf<LinkDeclaration>()
        visitDeclarations(path, { owner, member ->
            val supported = owner.uiClassName() && (member == null || member == "<init>" || member.uiIdentifier())
            if (!supported) page.skip(path, "unsupported_symbol")
            if (declarations.size >= 64) page.skip(path, "source_candidates_limit")
            supported && declarations.size < 64
        }) { declaration ->
            if (declaration.types == null) page.skip(path, "unsupported_parameters") else declarations.add(declaration)
        }
        if (declarations.isEmpty()) return page.skip(path, "declaration_not_found")
        return compiledLink(declarations)
    }
    val frame = request.retraceFrames().single()
    val definitions = linkDefinitions(frame)
    if (definitions.isEmpty()) return
    val targets = linkTargets(frame, definitions).groupBy { it.name.owner to it.name.member }
    if (targets.isEmpty()) return
    val hits = mutableListOf<SourceHit>()
    var comparisons = 40_000
    for (path in request.sourcePaths) {
        visitDeclarations(path, { owner, member -> comparisons > 0 && (owner to member) in targets }) { declaration ->
            for (target in targets.getValue(declaration.owner to declaration.member)) {
                if (--comparisons <= 0 || hits.size >= 2048) {
                    comparisons = 0
                    page.skip(path, "source_candidates_limit")
                    return@visitDeclarations
                }
                if (declaration.matches(target.name.parameters, target.definition.descriptor)) hits.add(SourceHit(target, declaration))
            }
        }
        if (comparisons <= 0) break
    }
    if (hits.isEmpty()) return page.skip("sources", "declaration_not_found")
    if (hits.size > 1) page.ambiguous = true
    for (hit in hits) {
        checkpoint()
        val definition = hit.target.definition
        page.add {
            put("className", frame.owner)
            put("memberName", frame.member)
            put("descriptor", definition.descriptor)
            put("dex", definition.dex)
            put("methodIndex", definition.id)
            put("mappingMatch", mappingStatus)
            sourceFields(hit.declaration)
            put("candidates", hits.size)
        }
    }
}
