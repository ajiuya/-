package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotationElement
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.value.ImmutableArrayEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableIntEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableNullEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkCodeContextTest {
    @get:Rule val cache = TemporaryFolder()
    private val owner = "Ldemo/Owner;"
    private val base = "Ldemo/Base;"
    private val contract = "Ldemo/Listener;"
    private val item = "Ldemo/Item;"

    private fun method(
        type: String, name: String = "run", arg: String? = null, flags: Int = 1, result: String = "V",
    ): ImmutableMethod {
        val params = listOfNotNull(arg?.let { ImmutableMethodParameter(it, emptySet(), null) })
        val body = if (flags and 0x500 != 0) null else ImmutableMethodImplementation(
            params.size + 1, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList())
        return ImmutableMethod(type, name, params, result, flags, emptySet(), emptySet(), body)
    }

    private fun cls(
        type: String, parent: String = "Ljava/lang/Object;", interfaces: List<String> = emptyList(),
        methods: List<ImmutableMethod> = emptyList(), annotations: List<ImmutableAnnotation> = emptyList(),
    ) = ImmutableClassDef(type, if (type == contract) 0x601 else 1, parent, interfaces, null, annotations, emptyList(), methods)

    private fun dex(vararg classes: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes.toList()))
        return store.data
    }

    private fun apk(vararg parts: ByteArray): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            fun add(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
            add("AndroidManifest.xml", ByteArray(8))
            for ((i, part) in parts.withIndex()) add(if (i == 0) "classes.dex" else "classes${i + 1}.dex", part)
        }
        return bytes.toByteArray()
    }

    private fun read(
        bytes: ByteArray, section: String = "related", dex: String = "classes.dex", name: String = "demo.Owner",
        method: JsonElement? = null, hash: JsonElement? = null, offset: JsonElement? = null, limit: Int = 20,
        checkpoint: () -> Unit = {},
    ): JsonObject {
        val args = mutableMapOf<String, JsonElement>(
            "path" to JsonPrimitive("~/workspace/demo.apk"), "section" to JsonPrimitive(section),
            "dex" to JsonPrimitive(dex), "className" to JsonPrimitive(name), "limit" to JsonPrimitive(limit))
        if (method != null) args["methodIndex"] = method
        if (hash != null) args["expectedSha256"] = hash
        if (offset != null) args["offset"] = offset
        val request = requireNotNull(ApkQuery.parse(ApkTool.DECOMPILE, args))
        return request.inspect(cache.root, { bytes.inputStream() }, checkpoint, indexSource = "local") {
            fail("Code views do not need PackageManager"); null
        }
    }

    private fun JsonObject.rows(kind: String? = null) = getValue("items").jsonArray.map { it.jsonObject }
        .filter { kind == null || it["kind"] == JsonPrimitive(kind) }
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    @Test fun resolvesTheSelectedOverloadAcrossDexAndExcludesNonOverrides() {
        val child = "Ldemo/Child;"
        val other = "Ldemo/Other;"
        val data = apk(
            dex(cls(base, methods = listOf(method(base, arg = "[$item"), method(base),
                method(base, arg = "I", flags = 0x101, result = "Ljava/lang/Object;"),
                method(base, "locked", flags = 0x11), method(base, "hidden", flags = 2), method(base, "shared", flags = 9))),
                cls(contract, methods = listOf(method(contract, arg = "[$item", flags = 0x401))), cls(item),
                cls(child, owner, methods = listOf(method(child, arg = "[$item"))),
                cls(other, methods = listOf(method(other, arg = "[$item")))),
            dex(cls(owner, base, listOf(contract), listOf(method(owner, arg = "[$item"), method(owner, arg = "I"),
                method(owner, "locked"), method(owner, "hidden"), method(owner, "shared", flags = 9)))))
        val all = read(data, dex = "classes2.dex")
        assertEquals(JsonPrimitive(2), all["dexScanned"])
        assertEquals(JsonPrimitive(true), all["complete"])
        val types = all.rows("type").associateBy { it.text("className") }
        assertEquals("superclass", types.getValue("demo.Base").text("relation"))
        assertEquals("interface", types.getValue("demo.Listener").text("relation"))
        assertEquals("signature", types.getValue("demo.Item").text("relation"))
        assertEquals("classes.dex", types.getValue("demo.Item").text("dex"))
        assertEquals(JsonNull, types.getValue("java.lang.Object")["dex"])
        val descriptor = "([$item)V"
        val method = all.rows("method").single { it.text("descriptor") == descriptor }.getValue("methodIndex")
        val candidates = all.rows("override_candidate")
        assertEquals(3, candidates.size)
        assertEquals(setOf("demo.Base", "demo.Listener", "demo.Child"), candidates.map { it.text("className") }.toSet())
        assertTrue(candidates.all { it.text("descriptor") == descriptor && it["targetMethodIndex"] == method &&
            it.text("dex") == "classes.dex" })
        assertEquals("overridden_by", candidates.single { it.text("className") == "demo.Child" }.text("direction"))
        val selected = read(data, dex = "classes2.dex", method = method, hash = all["sha256"])
        assertEquals(JsonPrimitive(2), selected["indexHits"])
        assertEquals(descriptor, selected.rows("method").single().text("descriptor"))
        assertEquals(candidates, selected.rows("override_candidate"))
    }

    @Test fun packagePrivateOverrideNeedsAnAccessibleIntermediateOnTheSameChain() {
        val child = "Lother/Child;"
        val sibling = "Lother/Sibling;"
        val ancestor = cls(base, methods = listOf(method(base, flags = 0)))
        for (flags in listOf(0, 1, 4)) {
            val parent = cls(owner, base, methods = listOf(method(owner, flags = flags), method(owner, arg = "I")))
            val data = apk(dex(cls(child, owner, methods = listOf(method(child))),
                cls(sibling, base, methods = listOf(method(sibling)))), dex(ancestor, parent))
            val down = read(data, name = "demo.Base", dex = "classes2.dex").rows("override_candidate")
            val up = read(data, name = "other.Child").rows("override_candidate")
            assertEquals(flags != 0, down.any { it.text("className") == "other.Child" })
            assertEquals(flags != 0, up.any { it.text("className") == "demo.Base" })
            assertFalse(down.any { it.text("className") == "other.Sibling" })
        }
    }

    @Test fun metadataPreviewsAreBoundedAndGeneratedCodeIsOnlyEvidence() {
        val metadata = ImmutableAnnotation(1, "Lkotlin/Metadata;", listOf(
            ImmutableAnnotationElement("k", ImmutableIntEncodedValue(3)),
            ImmutableAnnotationElement("mv", ImmutableArrayEncodedValue(listOf(2, 1, 0).map(::ImmutableIntEncodedValue))),
            ImmutableAnnotationElement("xi", ImmutableIntEncodedValue(48)),
            ImmutableAnnotationElement("pn", ImmutableStringEncodedValue("demo")),
            ImmutableAnnotationElement("d1", ImmutableArrayEncodedValue(listOf(ImmutableStringEncodedValue("x".repeat(4000))))),
            ImmutableAnnotationElement("d2", ImmutableArrayEncodedValue(listOf(ImmutableStringEncodedValue("run"))))))
        val inner = ImmutableAnnotation(2, "Ldalvik/annotation/InnerClass;", listOf(
            ImmutableAnnotationElement("name", ImmutableNullEncodedValue.INSTANCE)))
        val data = apk(dex(cls(owner, "Lkotlin/coroutines/jvm/internal/SuspendLambda;",
            listOf("Lkotlin/jvm/functions/Function2;"), annotations = listOf(metadata, inner))))
        val result = read(data)
        val fields = result.rows("kotlin_metadata").single().getValue("metadata").jsonObject
        assertEquals("3", fields.text("k"))
        assertEquals("48", fields.text("xi"))
        assertEquals("demo", fields.text("pn"))
        assertEquals("[2,1,0]", fields["mv"].toString())
        assertEquals(JsonPrimitive("run"), fields.getValue("d2").jsonArray.single())
        assertEquals(JsonPrimitive(true), fields["truncated"])
        assertEquals(128, fields.getValue("d1").jsonArray.single().jsonPrimitive.content.length)
        assertEquals("static_candidates_only", result.text("evidenceScope"))
        assertEquals(setOf("coroutine", "lambda", "anonymous"), result.rows("evidence").map { it.text("candidate") }.toSet())
    }

    @Test fun pairsOneMethodWithoutLineMappingAndUsesOneFingerprintBoundCursor() {
        val data = apk(dex(cls(owner, methods = listOf(method(owner, flags = 9), method(owner, arg = "I", flags = 9))),
            cls("Ldemo/Other;", methods = listOf(method("Ldemo/Other;", "unrelated")))))
        val related = read(data)
        val index = related.rows("method").single { it.text("descriptor") == "()V" }.getValue("methodIndex")
        val hash = related.getValue("sha256")
        val pair = read(data, "paired", method = index, hash = hash)
        assertEquals("method_only", pair.text("alignment"))
        val context = pair.getValue("jadxContext").jsonObject
        assertEquals("target_only", context.text("mode"))
        assertEquals(JsonPrimitive(false), context["degraded"])
        assertEquals(index, pair["methodIndex"])
        assertEquals(listOf("java", "smali"), pair.rows().map { it.text("language") })
        assertTrue(pair.rows().all { "line" !in it && it.text("descriptor") == "()V" && it.text("startChar") == "0" })
        assertTrue(pair.rows().first().text("text").contains("run()"))
        assertTrue(pair.rows().last().text("text").contains("run()V"))
        assertFalse(pair.toString().contains("unrelated") || pair.toString().contains("run(int"))
        val first = read(data, "paired", method = index, hash = hash, limit = 1)
        val second = read(data, "paired", method = index, hash = hash, offset = first.getValue("nextOffset"), limit = 1)
        assertEquals(pair.rows(), first.rows() + second.rows())
        assertEquals(JsonNull, second["nextOffset"])
        assertThrows(ApkSourceChanged::class.java) { read(data, "paired", method = index, hash = JsonPrimitive("0".repeat(64))) }
        assertThrows(ApkEntryMissing::class.java) { read(data, method = JsonPrimitive(65535), hash = hash) }
        assertThrows(ApkEntryMissing::class.java) { read(data, "paired", name = "demo.Other", method = index, hash = hash) }
        assertThrows(CancellationException::class.java) {
            read(data, "paired", method = index, hash = hash) {
                if (cache.root.listFiles().orEmpty().any { it.name.startsWith("apk-jadx-") }) throw CancellationException()
            }
        }
        assertTrue(cache.root.listFiles().orEmpty().none { it.name.startsWith("apk-jadx-") || it.isFile })
    }

    @Test fun javaAndPairedLoadOnlyDirectClassesAndRenderOnlyTheRequestedOwnerAndOverload() {
        val helper = "Ldemo/Helper;"
        val ancestor = "Ldemo/Ancestor;"
        val unrelated = "Lother/Owner;"
        val invoke = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
            ImmutableMethodReference(helper, "accept", emptyList(), "V"))
        val body = ImmutableMethodImplementation(2, listOf(invoke, ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList())
        val visit = ImmutableMethod(owner, "visit", listOf(ImmutableMethodParameter("[$item", emptySet(), null)),
            "V", 1, emptySet(), emptySet(), body)
        val data = apk(
            dex(cls(ancestor), cls(base, ancestor, methods = listOf(method(base, "parentOnly"))), cls(contract),
                cls(unrelated, methods = listOf(method(unrelated, "unrelated")))),
            dex(cls(owner, base, listOf(contract), listOf(visit, method(owner, "visit", "I"))), cls(item),
                cls(helper, methods = listOf(method(helper, "accept", flags = 9), method(helper, "helperOnly")))))
        val related = read(data, dex = "classes2.dex")
        assertFalse("jadxContext" in related)
        val id = related.rows("method").single { it.text("descriptor") == "([$item)V" }.getValue("methodIndex")
        val java = read(data, "java", "classes2.dex")
        val paired = read(data, "paired", "classes2.dex", method = id, hash = related["sha256"])
        for (result in listOf(java, paired)) {
            val context = result.getValue("jadxContext").jsonObject
            assertEquals("direct", context.text("mode"))
            assertEquals(JsonPrimitive(5), context["loadedClasses"])
            assertEquals(JsonPrimitive(2), context["sameDex"])
            assertEquals(JsonPrimitive(2), context["crossDex"])
            assertEquals(JsonPrimitive(false), context["degraded"])
            assertTrue(result.rows().any { "visit(" in it.text("text") })
            assertFalse(result.rows().any { row -> listOf("parentOnly", "helperOnly", "unrelated", "Ancestor").any { it in row.text("text") } })
        }
        assertEquals(listOf("java", "smali"), paired.rows().map { it.text("language") })
        assertTrue(paired.rows().all { it.text("descriptor") == "([$item)V" && "visit(int" !in it.text("text") })
        assertThrows(CancellationException::class.java) {
            read(data, "java", "classes2.dex") {
                if (cache.root.listFiles().orEmpty().any { it.name.startsWith("apk-jadx-") }) throw CancellationException()
            }
        }
        assertTrue(cache.root.listFiles().orEmpty().none { it.name.startsWith("apk-jadx-") || it.isFile })
    }

    @Test fun contextFailureRetriesOnlyTheTargetAndDropsAdditionalInputs() {
        val data = apk(dex(cls(owner, base), cls(base)), dex(cls("Ldemo/Other;")))
        val request = requireNotNull(ApkQuery.parse(ApkTool.DECOMPILE, mapOf(
            "path" to JsonPrimitive("~/workspace/demo.apk"), "dex" to JsonPrimitive("classes.dex"),
            "className" to JsonPrimitive("demo.Owner"))))
        withApkSnapshot(cache.root, { data.inputStream() }, {}) { file, hash ->
            val archive = inspectApkArchive(file, indexClasses = false, selectedDex = request.dex)
            val report = ApkReport(hash, file.length(), archive, null)
            report.withCodeTarget(file, request, {}) { target ->
                val context = JadxContext(target) {}
                val attempts = mutableListOf<Set<String>>()
                val output = context.load(file, archive) { parts, check ->
                    check()
                    attempts.add(parts.flatMap { it.classes.values }.toSet())
                    if (attempts.size == 1) throw ApkDecodeFailed()
                    "selected"
                }
                assertEquals("selected", output)
                assertEquals(listOf(setOf(owner, base), setOf(owner)), attempts)
                assertEquals("target_only", context.status().text("mode"))
                assertTrue(JsonPrimitive("jadx_context_failed") in context.status().getValue("reasons").jsonArray)
            }
        }
    }

    @Test fun duplicateOrMissingContextDoesNotReplaceTheTargetOrOtherUniqueDefinitions() {
        val data = apk(
            dex(cls(base), cls(owner, methods = listOf(method(owner, "wrongOwner")))),
            dex(cls(base), cls(owner, base, listOf(contract), listOf(method(owner, "chosen", item))), cls(item)),
            ByteArray(112))
        val java = read(data, "java", "classes2.dex")
        val context = java.getValue("jadxContext").jsonObject
        assertEquals(JsonPrimitive(2), context["loadedClasses"])
        assertEquals(JsonPrimitive(1), context["sameDex"])
        assertEquals(JsonPrimitive(0), context["crossDex"])
        assertEquals(JsonPrimitive(1), context["missingTypes"])
        assertEquals(JsonPrimitive(true), context["ambiguousDefinitions"])
        assertEquals(JsonPrimitive(true), context["degraded"])
        assertEquals(JsonPrimitive(true), java["incomplete"])
        val reasons = context.getValue("reasons").jsonArray
        assertTrue(reasons.containsAll(listOf("invalid_dex", "duplicate_definition", "missing_definition").map(::JsonPrimitive)))
        assertTrue(java.rows().any { "chosen(" in it.text("text") })
        assertFalse("wrongOwner" in java.toString())
    }

    @Test fun crossDexParentsPrecedeReferencesAndLocalReferencesWinTies() {
        val types = List(8) { "Ldemo/Local$it;" }
        val methods = listOf(method(owner, "early", item)) + types.mapIndexed { i, type -> method(owner, "use$i", type) }
        val local = dex(cls(owner, base, listOf(contract), methods), *types.map { cls(it) }.toTypedArray())
        val data = apk(local, dex(cls(item)), dex(cls(base), cls(contract)))
        val java = read(data, "java")
        val context = java.getValue("jadxContext").jsonObject
        assertEquals(JsonPrimitive(8), context["loadedClasses"])
        assertEquals(JsonPrimitive(5), context["sameDex"])
        assertEquals(JsonPrimitive(2), context["crossDex"])
        assertEquals(JsonPrimitive(true), context["budgetReached"])
        assertTrue(JsonPrimitive("class_limit") in context.getValue("reasons").jsonArray)
        assertTrue(java.rows().any { "class Owner" in it.text("text") })
    }

    @Test fun oversizedDexIsSkippedBeforeDecodingAndLaterDefinitionsRemainAvailable() {
        val data = apk(dex(cls(owner, base, methods = listOf(method(owner, "chosen")))),
            ByteArray(MAX_DEX_BYTES.toInt() + 1), dex(cls(base)))
        val java = read(data, "java")
        val context = java.getValue("jadxContext").jsonObject
        assertEquals(JsonPrimitive(2), context["dexScanned"])
        assertEquals(JsonPrimitive(1), context["crossDex"])
        assertEquals(JsonPrimitive(true), context["budgetReached"])
        assertEquals(listOf(JsonPrimitive("byte_limit")), context.getValue("reasons").jsonArray.toList())
        assertTrue(java.rows().any { "chosen(" in it.text("text") })
    }

    @Test fun excessiveSiblingMethodsAndInstructionsLeaveASingleClassResult() {
        val many = List(1025) { method(base, "native$it", flags = 0x109) }
        val code = List(MAX_CODE_METHOD_UNITS) { ImmutableInstruction10x(Opcode.NOP) } + ImmutableInstruction10x(Opcode.RETURN_VOID)
        val huge = ImmutableMethod(item, "huge", emptyList(), "V", 1, emptySet(), emptySet(),
            ImmutableMethodImplementation(1, code, emptyList(), emptyList()))
        val data = apk(dex(cls(owner, base, methods = listOf(method(owner, "chosen", item))),
            cls(base, methods = many), cls(item, methods = listOf(huge))))
        val java = read(data, "java")
        val context = java.getValue("jadxContext").jsonObject
        assertEquals("target_only", context.text("mode"))
        assertEquals(JsonPrimitive(1), context["loadedClasses"])
        assertEquals(JsonPrimitive(true), context["budgetReached"])
        val reasons = context.getValue("reasons").jsonArray
        assertTrue(JsonPrimitive("method_limit") in reasons)
        assertTrue(JsonPrimitive("instruction_limit") in reasons)
        assertTrue(java.rows().any { "chosen(" in it.text("text") })
    }

    @Test fun duplicateParentsAndInvalidDexAreNotReportedAsUniqueOrComplete() {
        val data = apk(dex(cls(owner, base), cls(base)), dex(cls(base)), ByteArray(112))
        val result = read(data)
        assertEquals(JsonPrimitive(false), result["complete"])
        assertEquals(JsonPrimitive(true), result["ambiguousDefinitions"])
        assertEquals(JsonPrimitive(1), result["skipped"])
        val parent = result.rows("type").single { it.text("className") == "demo.Base" }
        assertEquals(JsonPrimitive(true), parent["ambiguous"])
        assertEquals(JsonNull, parent["dex"])
    }

    @Test fun pagesGeneratedSignaturesWithoutShorteningDescriptors() {
        val type = "Ldemo/${"字".repeat(240)};"
        val params = List(10) { ImmutableMethodParameter(type, emptySet(), null) }
        val methods = List(20) { ImmutableMethod(owner, "work$it", params, "V", 0x109, emptySet(), emptySet(), null) }
        val data = apk(dex(cls(owner, methods = methods)))
        val first = read(data)
        val all = mutableListOf<JsonObject>()
        var page = first
        while (true) {
            assertTrue(page.toString().length <= 40_000 && page.toString().toByteArray().size <= 64 * 1024)
            all.addAll(page.rows("method"))
            val next = page.getValue("nextOffset")
            if (next == JsonNull) break
            assertTrue(next.jsonPrimitive.content.toInt() > page.text("offset").toInt())
            page = read(data, hash = first["sha256"], offset = next)
        }
        assertEquals(20, all.map { it.text("memberName") }.distinct().size)
        assertTrue(all.all { it.text("descriptor") == "(${type.repeat(10)})V" })
    }
}
