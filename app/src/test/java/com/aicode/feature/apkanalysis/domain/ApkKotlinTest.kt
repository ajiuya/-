package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotationElement
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.value.ImmutableArrayEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableIntEncodedValue
import com.android.tools.smali.dexlib2.immutable.value.ImmutableStringEncodedValue
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

private interface ApkKotlinContract {
    suspend fun lookup(key: Int): String?
    fun lookup(key: String): Int
    fun String.countItems(size: Int): Long
}

class ApkKotlinTest {
    @get:Rule val cache = TemporaryFolder()
    private val fixture = ApkKotlinContract::class.java
    private val owner = fixture.name.dexDescriptor()
    private val metadata = fixture.getAnnotation(Metadata::class.java)!!
    private val continuation = "Lkotlin/coroutines/Continuation;"
    private val obj = "Ljava/lang/Object;"
    private val string = "Ljava/lang/String;"

    private fun encoded(payload: List<String>, mv: List<Int>, type: String = "Lkotlin/Metadata;") = ImmutableAnnotation(1, type, listOf(
        ImmutableAnnotationElement("k", ImmutableIntEncodedValue(metadata.kind)),
        ImmutableAnnotationElement("mv", ImmutableArrayEncodedValue(mv.map(::ImmutableIntEncodedValue))),
        ImmutableAnnotationElement("xi", ImmutableIntEncodedValue(metadata.extraInt)),
        ImmutableAnnotationElement("d1", ImmutableArrayEncodedValue(payload.map(::ImmutableStringEncodedValue))),
        ImmutableAnnotationElement("d2", ImmutableArrayEncodedValue((metadata.data2.toList() + "do-not-leak").map(::ImmutableStringEncodedValue))),
        ImmutableAnnotationElement("xs", ImmutableStringEncodedValue("secret-annotation-value")),
    ))

    private fun method(cls: String, name: String, result: String, vararg args: String) = ImmutableMethod(cls, name,
        args.map { ImmutableMethodParameter(it, emptySet(), null) }, result, 0x401, emptySet(), emptySet(), null)

    private fun pack(vararg classes: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes.toList()))
        return apk("classes.dex" to store.data)
    }

    private fun sample(payload: List<String> = metadata.data1.toList(), mv: List<Int> = metadata.metadataVersion.toList()): ByteArray {
        val contract = ImmutableClassDef(owner, 0x601, obj, emptyList(), null, listOf(encoded(payload, mv)), emptyList(), listOf(
            method(owner, "lookup", obj, "I", continuation), method(owner, "lookup", "I", string),
            method(owner, "countItems", "J", string, "I"), method(owner, "lookup", "V", "I"),
        ))
        val fallback = "Ldemo/WithoutMetadata;"
        val java = ImmutableClassDef(fallback, 0x601, obj, emptyList(), null, emptyList(), emptyList(), listOf(
            method(fallback, "fetch", obj, string, continuation), method(fallback, "wrongResult", "V", continuation),
            method(fallback, "wrongOrder", obj, continuation, string), method(fallback, "array", obj, "[$continuation"),
            method(fallback, "invokeSuspend", obj, obj),
        ))
        val machine = "Ldemo/Resume;"
        val debug = ImmutableAnnotation(1, "Lkotlin/coroutines/jvm/internal/DebugMetadata;", listOf(
            ImmutableAnnotationElement("f", ImmutableStringEncodedValue("do-not-leak.kt"))))
        val worker = ImmutableClassDef(machine, 0x401, "Lkotlin/coroutines/jvm/internal/ContinuationImpl;", emptyList(), null,
            listOf(debug), emptyList(), listOf(method(machine, "invokeSuspend", obj, obj)))
        return pack(contract, java, worker)
    }

    private val mapping = """
        # pg_map_id: kotlin-fixture
        kotlin.Metadata -> min.M:
        kotlin.coroutines.Continuation -> min.C:
        kotlin.coroutines.jvm.internal.DebugMetadata -> min.D:
        kotlin.coroutines.jvm.internal.ContinuationImpl -> min.S:
        demo.Input -> min.T:
        ${fixture.name} -> min.A:
            java.lang.Object lookup(int,kotlin.coroutines.Continuation) -> a
            int lookup(java.lang.String) -> a
            long countItems(java.lang.String,int) -> a
        demo.Stripped -> min.B:
            java.lang.Object fetchItem(demo.Input,kotlin.coroutines.Continuation) -> b
        demo.Worker -> min.W:
            java.lang.Object invokeSuspend(java.lang.Object) -> c
        demo.DebugWorker -> min.X:
            java.lang.Object invokeSuspend(java.lang.Object) -> c
    """.trimIndent()

    private fun obfuscated(extra: List<ImmutableMethod> = emptyList()): ByteArray {
        val contract = ImmutableClassDef("Lmin/A;", 0x601, obj, emptyList(), """~~R8{"pg-map-id":"kotlin-fixture"}""",
            listOf(encoded(metadata.data1.toList(), metadata.metadataVersion.toList(), "Lmin/M;")), emptyList(), listOf(
                method("Lmin/A;", "a", obj, "I", "Lmin/C;"), method("Lmin/A;", "a", "I", string),
                method("Lmin/A;", "a", "J", string, "I"), method("Lmin/A;", "a", "V", "I"),
            ) + extra)
        val stripped = ImmutableClassDef("Lmin/B;", 0x601, obj, emptyList(), null, emptyList(), emptyList(), listOf(
            method("Lmin/B;", "b", obj, "Lmin/T;", "Lmin/C;"), method("Lmin/B;", "b", "V", "Lmin/C;"),
            method("Lmin/B;", "b", obj, "Lmin/C;", string), method("Lmin/B;", "b", obj, "[Lmin/C;"),
        ))
        fun worker(type: String, parent: String, annotations: List<ImmutableAnnotation>) = ImmutableClassDef(type, 0x401,
            parent, emptyList(), null, annotations, emptyList(), listOf(method(type, "c", obj, obj), method(type, "d", obj, obj)))
        return pack(contract, stripped, worker("Lmin/W;", "Lmin/S;", emptyList()),
            worker("Lmin/X;", obj, listOf(ImmutableAnnotation(1, "Lmin/D;", emptyList()))))
    }

    private fun read(data: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.KOTLIN, data, *args)

    private fun mapped(data: ByteArray, vararg args: Pair<String, String>, symbols: String = mapping) =
        requireNotNull(ApkQuery.parse(ApkTool.KOTLIN, buildJsonObject {
            put("path", "~/workspace/self.apk")
            put("mappingPath", "~/workspace/self.map")
            for ((key, value) in args) put(key, value)
        })).inspect(cache.root, { data.inputStream() }, {}, openMapping = { symbols.byteInputStream() }) { null }

    @Test fun matchesKotlinCompilerMetadataToExactJvmOverloadsAndSuspensionAbi() {
        val data = sample()
        val all = read(data, "className" to fixture.name)
        assertEquals(all.toString(), "true", all.value("complete"))
        val rows = all.rows()
        val header = rows.single { it.value("kind") == "metadata" }
        assertEquals("function_table", header.value("decodeStatus"))
        assertEquals("3", header.value("decodedFunctions"))
        assertEquals(metadata.extraInt.toString(), header.value("xi"))
        assertFalse(all.toString().contains("do-not-leak") || all.toString().contains("secret-annotation-value"))
        val functions = rows.filter { it.value("kind") == "function" }.associateBy { it.value("descriptor") }
        assertEquals(3, functions.size)
        val lookup = functions.getValue("(I$continuation)$obj")
        assertEquals("suspend fun lookup(Int): String?", lookup.value("signature"))
        assertEquals("true", lookup.value("metadataSuspend"))
        assertEquals("true", lookup.value("continuationAbi"))
        assertEquals("fun lookup(String): Int", functions.getValue("($string)I").value("signature"))
        assertEquals("fun String.countItems(Int): Long", functions.getValue("(${string}I)J").value("signature"))
        val filtered = read(data, "section" to "functions", "query" to "countItems")
        assertEquals("true", filtered.rows().single().value("extensionReceiver"))
        assertEquals(listOf(header), read(data, "className" to fixture.name, "section" to "metadata").rows())
        assertTrue(read(data, "query" to "do-not-leak").rows().isEmpty())
    }

    @Test fun strippedAndCoroutineBodiesRemainCandidatesRatherThanMetadataDeclarations() {
        val result = read(sample(), "section" to "functions", "query" to "demo.")
        val functions = result.rows()
        assertEquals(2, functions.size)
        val fallback = functions.single { it.value("kind") == "function" }
        assertEquals("continuation_object_abi", fallback.value("evidence"))
        assertEquals("suspend fun fetch(String): ?", fallback.value("signature"))
        assertFalse("metadataSuspend" in fallback)
        assertEquals("debug_metadata_invoke_suspend", functions.single { it.value("kind") == "state_machine" }.value("evidence"))
        assertFalse(result.toString().contains("do-not-leak.kt"))
    }

    @Test fun restoresRealMetadataByExactPrototypeWithoutReplacingDexIdentity() {
        val bytes = obfuscated()
        val result = mapped(bytes, "className" to fixture.name)
        assertEquals("id_match", result.value("mappingMatch"))
        assertEquals("candidates", result.value("semanticStatus"))
        val rows = result.rows()
        assertEquals(rows, mapped(bytes, "className" to "min.A").rows())
        assertEquals(4, rows.size)
        assertTrue(rows.all { it.value("className") == "min.A" && it.value("originalClass") == fixture.name })
        val header = rows.single { it.value("kind") == "metadata" }
        assertEquals("function_table", header.value("decodeStatus"))
        assertEquals(listOf(header), mapped(bytes, "section" to "metadata", "query" to fixture.name).rows())
        val functions = rows.filter { it.value("kind") == "function" }.associateBy { it.value("descriptor") }
        val lookup = functions.getValue("(ILmin/C;)$obj")
        assertEquals("classes.dex", lookup.value("dex"))
        assertTrue(lookup.value("methodIndex").toInt() >= 0)
        assertEquals("a", lookup.value("memberName"))
        assertEquals("lookup", lookup.value("originalMember"))
        assertEquals("(I$continuation)$obj", lookup.value("originalDescriptor"))
        assertEquals("suspend fun lookup(Int): String?", lookup.value("signature"))
        assertEquals("true", lookup.value("metadataSuspend"))
        assertEquals("true", lookup.value("continuationAbi"))
        assertEquals("false", functions.getValue("($string)I").value("metadataSuspend"))
        val extension = functions.getValue("(${string}I)J")
        assertEquals("countItems", extension.value("originalMember"))
        assertFalse("originalDescriptor" in extension)
        assertEquals(listOf(extension), mapped(bytes, "section" to "functions", "query" to "countItems").rows())
        assertFalse(result.toString().contains("do-not-leak") || result.toString().contains("secret-annotation-value"))
    }

    @Test fun unverifiedAndMismatchedMappingsCannotSupplyMissingAbi() {
        val bytes = obfuscated()
        val missing = mapped(bytes, symbols = mapping.substringAfter('\n'))
        assertEquals("user_supplied_unverified", missing.value("mappingMatch"))
        assertEquals("false", missing.value("complete"))
        assertTrue(missing.getValue("gaps").toString().contains("unverified_build"))
        assertTrue(missing.rows().isEmpty())
        val mismatch = mapped(bytes, symbols = mapping.replace("kotlin-fixture", "other"))
        assertEquals("id_mismatch", mismatch.value("mappingMatch"))
        assertEquals("false", mismatch.value("complete"))
        assertTrue(mismatch.rows().isEmpty())
    }

    @Test fun restoresOnlyProvenCoroutineAbiAndStateMachinesWithoutInventingMetadata() {
        val bytes = obfuscated()
        val fallback = mapped(bytes, "className" to "demo.Stripped").rows().single()
        assertEquals("continuation_object_abi", fallback.value("evidence"))
        assertEquals("min.B", fallback.value("className"))
        assertEquals("b", fallback.value("memberName"))
        assertEquals("(Lmin/T;Lmin/C;)$obj", fallback.value("descriptor"))
        assertEquals("fetchItem", fallback.value("originalMember"))
        assertEquals("(Ldemo/Input;$continuation)$obj", fallback.value("originalDescriptor"))
        assertEquals("suspend fun fetchItem(Input): ?", fallback.value("signature"))
        assertFalse("sourceName" in fallback || "metadataSuspend" in fallback)
        assertEquals(listOf(fallback), mapped(bytes, "query" to "fetchITEM").rows())
        assertEquals(listOf(fallback), mapped(bytes, "query" to "demo.Stripped").rows())
        val machines = mapped(bytes, "section" to "functions", "query" to "invokeSuspend").rows()
        assertEquals(2, machines.size)
        assertTrue(machines.all { it.value("kind") == "state_machine" && it.value("memberName") == "c" &&
            it.value("originalMember") == "invokeSuspend" && "metadataSuspend" !in it })
        assertEquals(setOf("debug_metadata_invoke_suspend", "continuation_base_invoke_suspend"),
            machines.map { it.value("evidence") }.toSet())
    }

    @Test fun distinguishesMissingAbiFromNoMatchesEvenWhenOnlyTheCompiledSignatureSurvives() {
        val bytes = obfuscated()
        val unavailable = read(bytes)
        assertTrue(unavailable.rows().isEmpty())
        assertEquals("1", unavailable.value("dexDecoded"))
        assertEquals("unrecognized", unavailable.value("semanticStatus"))
        assertEquals("false", unavailable.value("complete"))
        assertEquals("kotlin_abi_unavailable", unavailable.value("unrecognizedReason"))
        assertTrue(unavailable.getValue("gaps").toString().contains("semantics: kotlin_abi_unavailable"))
        for (section in listOf("metadata", "functions")) {
            val empty = mapped(bytes, "className" to "min.B", "section" to section, "query" to "missingWord")
            assertTrue(empty.rows().isEmpty())
            assertEquals("no_matches", empty.value("semanticStatus"))
            assertEquals("true", empty.value("complete"))
        }
    }

    @Test fun doesNotAssignOneMetadataDeclarationToSeveralDexMethods() {
        val bytes = obfuscated(listOf(method("Lmin/A;", "z", obj, "I", "Lmin/C;")))
        val signature = "java.lang.Object lookup(int,kotlin.coroutines.Continuation)"
        val duplicate = mapping.replace("$signature -> a", "$signature -> a\n    $signature -> z")
        val result = mapped(bytes, "className" to "min.A", "section" to "functions", symbols = duplicate)
        assertEquals("true", result.value("ambiguousDefinitions"))
        val candidates = result.rows().filter { it.value("continuationAbi") == "true" }
        assertEquals(setOf("a", "z"), candidates.map { it.value("memberName") }.toSet())
        assertTrue(candidates.all { it.value("evidence") == "continuation_object_abi" && "metadataSuspend" !in it })
    }

    @Test fun doesNotUseAmbiguousMembersOrUnrelatedMetadataOwnersAsDeclarations() {
        val bytes = obfuscated()
        val signature = "java.lang.Object fetchItem(demo.Input,kotlin.coroutines.Continuation) -> b"
        val conflict = mapping.replace(signature, "$signature\n    " + signature.replace("fetchItem", "inlined"))
        val result = mapped(bytes, "className" to "min.B", symbols = conflict)
        val row = result.rows().single()
        assertEquals("false", result.value("complete"))
        assertEquals("continuation_object_abi", row.value("evidence"))
        assertFalse("originalMember" in row || "sourceName" in row)
        val merged = mapped(bytes, "className" to "min.B", symbols = "$mapping\ndemo.SecondOwner -> min.B:")
        assertEquals("true", merged.value("ambiguousDefinitions"))
        val candidate = merged.rows().single()
        assertFalse("originalClass" in candidate || "originalMember" in candidate)
        val inlined = mapped(bytes, "className" to "min.B", symbols = mapping.replace("fetchItem(", "demo.Outer.fetchItem("))
        assertFalse("originalMember" in inlined.rows().single())
        val unrelated = mapped(bytes, "className" to "min.A", symbols = mapping.replace(fixture.name, "demo.Unrelated"))
        assertEquals("invalid_metadata", unrelated.rows().first().value("decodeStatus"))
        assertTrue(unrelated.rows().none { "metadataSuspend" in it || "sourceName" in it })
    }

    @Test fun corruptedUnsupportedAndOversizedTablesDoNotLeakOrInventMetadata() {
        for ((bytes, status) in listOf(
            sample(listOf("\u0000\u007f")) to "invalid_metadata",
            sample(mv = listOf(99, 0, 0)) to "unsupported_metadata_version_or_kind",
            sample(List(65) { "do-not-leak" }) to "metadata_limit",
            sample(listOf("\u0000\u0005\u000a\u0003\u0008\u0081\u0040")) to "metadata_limit",
        )) {
            val result = read(bytes, "className" to fixture.name)
            assertEquals("false", result.value("complete"))
            assertEquals(status, result.rows().first().value("decodeStatus"))
            assertEquals((status == "metadata_limit").toString(), result.value("budgetReached"))
            assertTrue(result.rows().none { "metadataSuspend" in it })
            assertFalse(result.toString().contains("do-not-leak"))
        }
    }

    @Test fun honoursCancellationWhenReadingTheStudy() {
        val bytes = sample()
        val query = ApkQuery.parse(ApkTool.KOTLIN, mapOf("path" to JsonPrimitive("~/workspace/self.apk")))!!
        assertThrows(CancellationException::class.java) {
            query.inspect(cache.root, { bytes.inputStream() }, { throw CancellationException() }) { null }
        }
    }
}
