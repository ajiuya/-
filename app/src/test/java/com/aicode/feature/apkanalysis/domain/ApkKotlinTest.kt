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

    private fun encoded(payload: List<String>, mv: List<Int>): ImmutableAnnotation = ImmutableAnnotation(1, "Lkotlin/Metadata;", listOf(
        ImmutableAnnotationElement("k", ImmutableIntEncodedValue(metadata.kind)),
        ImmutableAnnotationElement("mv", ImmutableArrayEncodedValue(mv.map(::ImmutableIntEncodedValue))),
        ImmutableAnnotationElement("xi", ImmutableIntEncodedValue(metadata.extraInt)),
        ImmutableAnnotationElement("d1", ImmutableArrayEncodedValue(payload.map(::ImmutableStringEncodedValue))),
        ImmutableAnnotationElement("d2", ImmutableArrayEncodedValue((metadata.data2.toList() + "do-not-leak").map(::ImmutableStringEncodedValue))),
        ImmutableAnnotationElement("xs", ImmutableStringEncodedValue("secret-annotation-value")),
    ))

    private fun sample(payload: List<String> = metadata.data1.toList(), mv: List<Int> = metadata.metadataVersion.toList()): ByteArray {
        fun method(cls: String, name: String, result: String, vararg args: String) = ImmutableMethod(cls, name,
            args.map { ImmutableMethodParameter(it, emptySet(), null) }, result, 0x401, emptySet(), emptySet(), null)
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
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(contract, java, worker)))
        return apk("classes.dex" to store.data)
    }

    private fun read(data: ByteArray, vararg args: Pair<String, Any>) = inspect(cache.root, ApkTool.KOTLIN, data, *args)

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
