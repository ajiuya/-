package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.dexbacked.DexBackedClassDef
import com.android.tools.smali.dexlib2.dexbacked.DexBackedMethod
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue
import com.android.tools.smali.dexlib2.iface.value.IntEncodedValue
import com.android.tools.smali.dexlib2.iface.value.NullEncodedValue
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val MAX_RELATED_TYPES = 1024
private const val MAX_RELATED_DEPTH = 4
private const val MAX_RELATED_EDGES = 4096
private data class Declaration(val index: Int, val flags: Int)
private data class TypeLink(val relation: String, val via: String, val depth: Int) {
    val ancestor get() = relation == "superclass" || relation == "interface"
}

internal fun DexBackedMethod.codeKey(owner: String): MethodKey {
    val ref = dexFile.methodSection[methodIndex]
    if (ref.definingClass != owner.dexDescriptor()) throw InvalidApk()
    val key = MethodKey(owner, ref.name, ref.descriptor())
    if (key.name.length !in 1..512 || key.descriptor.length > MAX_METHOD_SIGNATURE_LENGTH) throw ApkLimitExceeded()
    if (key.name.any(Char::isISOControl) || key.descriptor.any(Char::isISOControl)) throw InvalidApk()
    return key
}

internal fun ApkReport.codeContext(
    file: File, request: ApkQuery, source: String, checkpoint: () -> Unit,
): JsonObject {
    require(request.tool == ApkTool.DECOMPILE)
    if (request.section == "paired") return pairedCode(file, request, checkpoint)
    require(request.section == "related")
    val page = AnalysisPage(request)
    val context = RelatedCode(page, checkpoint)
    withCodeTarget(file, request, checkpoint) { _, cls, selected -> context.readTarget(cls, selected) }
    checkpoint()
    context.resolve(indexDex(file, source, page, checkpoint))
    checkpoint()
    return buildJsonObject {
        page.result(sha256).forEach { (key, value) -> put(key, value) }
        put("dex", request.dex)
        put("className", request.className)
        put("methodIndex", request.methodIndex)
        put("maxDepth", MAX_RELATED_DEPTH)
        put("ambiguousDefinitions", page.ambiguous)
        put("evidenceScope", "static_candidates_only")
    }
}

private class RelatedCode(private val page: AnalysisPage, private val checkpoint: () -> Unit) {
    private val owner = requireNotNull(page.request.className)
    private val path = requireNotNull(page.request.dex)
    private val methods = linkedMapOf<MethodKey, Declaration>()
    private val types = linkedMapOf<String, TypeLink>()
    private val signatureTypes = linkedSetOf<String>()
    private val evidence = linkedMapOf<String, MutableSet<String>>()

    private fun hint(kind: String, reason: String) {
        evidence.getOrPut(kind) { linkedSetOf() }.add(reason)
    }

    private fun link(name: String, relation: String, via: String, depth: Int) {
        if (name == owner || name in types) return
        if (types.size + 1 >= MAX_RELATED_TYPES || depth > MAX_RELATED_DEPTH) {
            page.budgetReached = true
            return
        }
        types[name] = TypeLink(relation, via, depth)
    }

    private fun String.className(): String {
        if (length > 514) throw ApkLimitExceeded()
        if (length < 3 || first() != 'L' || last() != ';') throw InvalidApk()
        val body = substring(1, length - 1)
        if (body.startsWith('/') || body.endsWith('/') || "//" in body ||
            body.any { it == '.' || it == ';' || it.isISOControl() }) throw InvalidApk()
        return body.replace('/', '.')
    }

    fun readTarget(cls: DexBackedClassDef, selected: DexBackedMethod?) {
        val base = cls.superclass?.className()
        if (base != null) link(base, "superclass", owner, 1)
        when (base) {
            "kotlin.coroutines.jvm.internal.SuspendLambda", "kotlin.coroutines.jvm.internal.RestrictedSuspendLambda" -> {
                hint("coroutine", base)
                hint("lambda", base)
            }
            "kotlin.coroutines.jvm.internal.ContinuationImpl", "kotlin.coroutines.jvm.internal.RestrictedContinuationImpl",
            "kotlin.coroutines.jvm.internal.BaseContinuationImpl" -> hint("coroutine", base)
            "kotlin.jvm.internal.Lambda" -> hint("lambda", base)
        }
        for ((i, type) in cls.interfaces.withIndex()) {
            checkpoint()
            if (i >= MAX_RELATED_TYPES) { page.budgetReached = true; break }
            val iface = type.className()
            link(iface, "interface", owner, 1)
            if (iface.startsWith("kotlin.jvm.functions.Function")) hint("lambda", "kotlin.jvm.functions.FunctionN")
            if (iface == "kotlin.coroutines.Continuation") hint("coroutine", iface)
        }
        if ("\$\$Lambda\$" in owner || "\$\$ExternalSyntheticLambda" in owner) hint("lambda", "synthetic_lambda_name")
        val suffix = owner.substringAfterLast('$', "")
        if (suffix.isNotEmpty() && suffix.all { it in '0'..'9' }) hint("anonymous", "numeric_inner_name")
        val annotations = cls.annotations
        if (annotations.size > 1024) throw ApkLimitExceeded()
        val seen = hashSetOf<String>()
        for (annotation in annotations) {
            checkpoint()
            val type = annotation.type
            if (type.length > 514) throw ApkLimitExceeded()
            if (!seen.add(type)) throw InvalidApk()
            when (type) {
                "Lkotlin/Metadata;" -> {
                    val metadata = annotation.metadata(checkpoint)
                    page.add { put("kind", "kotlin_metadata"); put("metadata", metadata) }
                }
                "Lkotlin/coroutines/jvm/internal/DebugMetadata;" -> hint("coroutine", "DebugMetadata")
                "Ldalvik/annotation/InnerClass;" -> {
                    if (annotation.elements.size > 32) throw ApkLimitExceeded()
                    if (annotation.elements.any { it.name == "name" && it.value is NullEncodedValue }) {
                        hint("anonymous", "InnerClass.name=null")
                    }
                }
            }
        }
        var remaining = 1_000_000
        for (method in if (selected == null) cls.methods else listOf(selected)) {
            checkpoint()
            val key = method.codeKey(owner)
            remaining -= key.name.length + key.descriptor.length
            if (remaining < 0) throw ApkLimitExceeded()
            if (methods.put(key, Declaration(method.methodIndex, method.accessFlags)) != null) throw InvalidApk()
            if (key.name == "invokeSuspend" && key.descriptor == "(Ljava/lang/Object;)Ljava/lang/Object;") {
                hint("coroutine", "invokeSuspend(Object):Object")
            }
            if (method.returnType == "Ljava/lang/Object;" && method.parameterTypes.lastOrNull() == "Lkotlin/coroutines/Continuation;") {
                hint("coroutine", "continuation_parameter_and_object_return")
            }
            for (type in method.parameterTypes + method.returnType) {
                val raw = type.trimStart('[')
                if (!raw.startsWith('L')) continue
                val name = raw.className()
                if (name == owner || name in signatureTypes) continue
                if (signatureTypes.size >= MAX_RELATED_TYPES) { page.budgetReached = true; break }
                signatureTypes.add(name)
            }
        }
        for ((kind, reasons) in evidence) page.add {
            put("kind", "evidence")
            put("candidate", kind)
            put("reasons", JsonArray(reasons.map(::JsonPrimitive)))
        }
    }

    fun resolve(parts: List<DexAnalysisIndex>) {
        for (part in parts) {
            if (!part.classesComplete) page.skip(part.dex, "partial_classes")
            if (!part.membersComplete) page.skip(part.dex, "partial_members")
        }
        for (depth in 1..(MAX_RELATED_DEPTH + 1)) {
            val size = types.size
            for (part in parts) part.relations { child, parent, iface ->
                if (child == owner || parent.isEmpty()) return@relations
                val up = types[child]
                val down = types[parent]
                if (up != null && up.ancestor && up.depth == depth - 1) {
                    link(parent, if (iface) "interface" else "superclass", child, depth)
                } else if ((depth == 1 && parent == owner) || (down != null && !down.ancestor && down.depth == depth - 1)) {
                    link(child, if (iface) "implementation" else "subclass", parent, depth)
                }
            }
            if (depth > 1 && size == types.size) break
        }
        signatureTypes.removeAll(types.keys)
        if (types.size + signatureTypes.size >= MAX_RELATED_TYPES) {
            page.budgetReached = true
            signatureTypes.retainAll(signatureTypes.take(MAX_RELATED_TYPES - types.size - 1).toSet())
        }
        val definitions = mutableMapOf<String, String>()
        val ambiguous = hashSetOf<String>()
        for (part in parts) part.relations { child, _, iface ->
            if (iface || child != owner && child !in types && child !in signatureTypes) return@relations
            if (definitions.put(child, part.dex) != null || child == owner && part.dex != path) ambiguous.add(child)
        }
        page.ambiguous = ambiguous.isNotEmpty()
        fun type(name: String, link: TypeLink?) = page.add {
            put("kind", "type")
            put("relation", link?.relation ?: "signature")
            put("className", name)
            put("dex", definitions[name]?.takeUnless { name in ambiguous })
            put("ambiguous", name in ambiguous)
            if (link != null) {
                put("via", link.via)
                put("depth", link.depth)
            }
        }
        for ((name, link) in types) { checkpoint(); type(name, link) }
        for (name in signatureTypes) { checkpoint(); type(name, null) }
        for ((key, method) in methods) {
            checkpoint()
            page.add {
                put("kind", "method")
                put("dex", path)
                put("methodIndex", method.index)
                methodFields(key)
                put("accessFlags", method.flags)
            }
        }
        if (methods.isEmpty() || types.isEmpty()) return
        // A package-private method can be overridden across packages through an accessible override in its own package.
        val intermediates = types.values.mapTo(hashSetOf()) { it.via } - owner - ambiguous
        val exposed = hashSetOf<Pair<String, Int>>()
        if (intermediates.isNotEmpty()) {
            val viaHashes = intermediates.mapTo(hashSetOf()) { it.hashCode() }
            for (part in parts) part.methods(viaHashes) { _, key, flags ->
                if (flags == -1 || key.owner !in intermediates || !virtual(flags) || AccessFlags.FINAL.isSet(flags) ||
                    !visibleOutsidePackage(flags)) return@methods
                val target = methods[key.copy(owner = owner)] ?: return@methods
                if (exposed.size >= MAX_RELATED_EDGES) page.budgetReached = true
                else exposed.add(key.owner to target.index)
            }
        }
        val hashes = types.keys.mapTo(hashSetOf()) { it.hashCode() }
        var count = types.size + signatureTypes.size
        for (part in parts) {
            part.methods(hashes) { id, key, flags ->
                if (flags == -1 || count > MAX_RELATED_EDGES) return@methods
                val link = types[key.owner] ?: return@methods
                val target = methods[key.copy(owner = owner)] ?: return@methods
                if (key.name == "<init>" || key.name == "<clinit>" || !virtual(target.flags) || !virtual(flags)) return@methods
                val baseFlags = if (link.ancestor) flags else target.flags
                if (AccessFlags.FINAL.isSet(baseFlags)) return@methods
                if (!visibleOutsidePackage(baseFlags) && key.owner.substringBeforeLast('.', "") != owner.substringBeforeLast('.', "")) {
                    val basePackage = (if (link.ancestor) key.owner else owner).substringBeforeLast('.', "")
                    var via = link.via
                    while (via != owner && (via.substringBeforeLast('.', "") != basePackage || (via to target.index) !in exposed)) {
                        via = types.getValue(via).via
                    }
                    if (via == owner) return@methods
                }
                if (++count > MAX_RELATED_EDGES) { page.budgetReached = true; return@methods }
                page.add {
                    put("kind", "override_candidate")
                    put("direction", if (link.ancestor) "overrides" else "overridden_by")
                    put("targetMethodIndex", target.index)
                    put("dex", part.dex)
                    put("methodIndex", id)
                    methodFields(key)
                    put("accessFlags", flags)
                    put("depth", link.depth)
                }
            }
            if (count > MAX_RELATED_EDGES) break
        }
    }

    private fun visibleOutsidePackage(flags: Int) = AccessFlags.PUBLIC.isSet(flags) || AccessFlags.PROTECTED.isSet(flags)

    private fun virtual(flags: Int) = !AccessFlags.STATIC.isSet(flags) && !AccessFlags.PRIVATE.isSet(flags) &&
        !AccessFlags.CONSTRUCTOR.isSet(flags)
}

private fun Annotation.metadata(checkpoint: () -> Unit) = buildJsonObject {
    val fields = elements
    if (fields.size > 32) throw ApkLimitExceeded()
    var truncated = false
    fun preview(text: String): String {
        if (text.length <= 128) return text
        truncated = true
        return text.take(if (text[127].isHighSurrogate()) 127 else 128)
    }
    for (field in fields) {
        checkpoint()
        val name = field.name
        if (name.length > 512) throw ApkLimitExceeded()
        val value = field.value
        when (name) {
            "k", "xi" -> if (value is IntEncodedValue) put(name, value.value)
            "pn", "xs" -> if (value is StringEncodedValue) put(name, preview(value.value))
            "mv", "bv", "d1", "d2" -> if (value is ArrayEncodedValue) {
                val array = value.value
                val strings = name == "d1" || name == "d2"
                val limit = if (name == "d1") 1 else 16
                if (strings) put("${name}Count", array.size)
                if (array.size > limit) truncated = true
                put(name, JsonArray(array.take(limit).mapNotNull { item ->
                    checkpoint()
                    if (strings) (item as? StringEncodedValue)?.let { JsonPrimitive(preview(it.value)) }
                    else (item as? IntEncodedValue)?.let { JsonPrimitive(it.value) }
                }))
            }
        }
    }
    put("truncated", truncated)
}
