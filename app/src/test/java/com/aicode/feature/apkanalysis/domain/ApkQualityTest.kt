package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction21c
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction31i
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableFieldReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableStringReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.resources
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkQualityTest {
    @get:Rule val cache = TemporaryFolder()
    private val home = "Lsample/feature/home/HomeActivity;"
    private val model = "Lsample/data/logic/FeedViewModel;"
    private val manifest = xml(Node("manifest", mapOf("package" to "sample")))

    private fun method(owner: String, name: String, vararg body: Instruction, flags: Int = 9, parameter: String? = null) =
        ImmutableMethod(owner, name, listOfNotNull(parameter?.let { ImmutableMethodParameter(it, emptySet(), null) }),
            "V", flags, emptySet(), emptySet(), if (flags and 0x500 != 0) null else ImmutableMethodImplementation(
                4, body.toList() + ImmutableInstruction10x(Opcode.RETURN_VOID), emptyList(), emptyList()))

    private fun cls(owner: String, vararg methods: ImmutableMethod, parent: String = "Ljava/lang/Object;") =
        ImmutableClassDef(owner, 1, parent, emptyList(), null, emptySet(), emptyList(), methods.toList())

    private fun dex(vararg defs: ImmutableClassDef): ByteArray {
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), defs.toList()))
        return store.data
    }

    private fun call(owner: String, name: String) = ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0,
        ImmutableMethodReference(owner, name, emptyList(), "V"))

    private fun sample(vararg extras: Pair<String, ByteArray>): ByteArray {
        val screen = cls(home, method(home, "onStart", call(model, "load"), call(model, "load"), flags = 1),
            parent = "Landroid/app/Activity;")
        val data = cls(model, method(model, "load"), method(model, "load", parameter = "I"),
            method(model, "unused", flags = 10), parent = "Landroidx/lifecycle/ViewModel;")
        return apk("classes.dex" to dex(screen), "classes2.dex" to dex(data, cls("Lsample/data/BuildConfig;")),
            *extras, manifest = manifest)
    }

    @Test fun reportsFrameworkAndLayerPatternWithTheDeclaredInvokeEvidence() {
        val bytes = sample("assets/flutter_assets/a" to byteArrayOf(1))
        val result = inspect(cache.root, ApkTool.ARCHITECTURE, bytes)
        assertEquals("2", result.value("dexScanned"))
        assertEquals("true", result.value("complete"))
        assertEquals(setOf("AndroidX ViewModel", "Flutter"), result.rows().filter { it.value("kind") == "framework" }
            .map { it.value("framework") }.toSet())
        val link = inspect(cache.root, ApkTool.ARCHITECTURE, bytes, "query" to "mvvm").rows().single()
        assertEquals("ui", link.value("fromLayer"))
        assertEquals("viewmodel", link.value("toLayer"))
        assertEquals("2", link.value("count"))
        assertEquals("MVVM", link.value("patternCandidate"))
        assertEquals("load", link.getValue("sample").jsonObject.value("targetMemberName"))
        assertEquals("invoke-static", link.getValue("sample").jsonObject.value("opcode"))
    }

    @Test fun usesBuildConfigBoundariesAndShowsPackagedBuildMarkersSeparately() {
        val bytes = sample("META-INF/feature-home.kotlin_module" to byteArrayOf(0),
            "META-INF/maven/sample/data/pom.properties" to "groupId=sample\nartifactId=data\nversion=2.1.3".toByteArray())
        val rows = inspect(cache.root, ApkTool.MODULE_MAP, bytes).rows()
        assertEquals("2.1.3", rows.single { it["module"] == JsonPrimitive("sample:data") }.value("version"))
        assertTrue(rows.any { it["module"] == JsonPrimitive("feature-home") && it.value("evidence") == "kotlin_module_name" })
        val data = rows.single { it["buildConfig"] == JsonPrimitive("sample.data.BuildConfig") }
        assertEquals("META-INF/maven/sample/data/pom.properties", data.value("matchingMetadataPath"))
        assertEquals("META-INF/feature-home.kotlin_module", rows.single { it["module"] == JsonPrimitive("sample.feature.home") }
            .value("matchingMetadataPath"))
        val edge = rows.single { it["relation"] == JsonPrimitive("invoke") }
        assertEquals("sample.feature.home", edge.value("fromModule"))
        assertEquals("sample.data", edge.value("toModule"))
        assertEquals("true", edge.value("sampleTargetDefined"))
        assertTrue(inspect(cache.root, ApkTool.MODULE_MAP, bytes, "query" to "missing").rows().isEmpty())
    }

    @Test fun usesExactPrototypesAcrossDexAndMarksCallbacksAsReviewOnly() {
        val bytes = sample()
        val result = inspect(cache.root, ApkTool.DEAD_CODE, bytes)
        val rows = result.rows().associateBy { it.value("memberName") }
        assertEquals(setOf("onStart", "unused", "load"), rows.keys)
        assertEquals(3, result.rows().size)
        assertEquals("(I)V", rows.getValue("load").value("descriptor"))
        assertEquals("static_only", rows.getValue("unused").value("confidence"))
        assertEquals("review_only", rows.getValue("onStart").value("kind"))
        assertEquals("true", rows.getValue("onStart").value("possibleFrameworkCallback"))
        val first = inspect(cache.root, ApkTool.DEAD_CODE, bytes, "limit" to 1)
        val rest = inspect(cache.root, ApkTool.DEAD_CODE, bytes, "offset" to first.getValue("nextOffset"),
            "expectedSha256" to first.getValue("sha256"), "expectedSetSha256" to first.getValue("setSha256"))
        assertEquals(result.rows(), first.rows() + rest.rows())
    }

    @Test fun distinguishesLiteralReflectionEvidenceAndCoverageGapsFromDirectCalls() {
        val reflect = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 3, 0, 1, 2, 0, 0,
            ImmutableMethodReference("Ljava/lang/Class;", "getDeclaredMethod", listOf("Ljava/lang/String;", "[Ljava/lang/Class;"),
                "Ljava/lang/reflect/Method;"))
        val probe = cls(home, method(home, "probe", ImmutableInstruction21c(Opcode.CONST_STRING, 1,
            ImmutableStringReference("hidden")), reflect), method(home, "hidden", flags = 10))
        val bytes = apk("classes.dex" to dex(probe), "classes2.dex" to ByteArray(112))
        val result = inspect(cache.root, ApkTool.DEAD_CODE, bytes, "query" to "HIDDEN")
        assertEquals("false", result.value("complete"))
        assertTrue(result.getValue("gaps").toString().contains("header_unavailable"))
        assertTrue(result.getValue("gaps").toString().contains("reflective_dispatch"))
        val row = result.rows().single()
        assertEquals("review_only", row.value("kind"))
        assertEquals("true", row.value("partialScan"))
        assertEquals("true", row.getValue("methodNameLiteral").jsonObject.value("reflectionApiInSameMethod"))
    }

    @Test fun excludesXmlManifestTableAlternateConfigurationsAndDexLiteralsAndReadsButNotWrites() {
        val table = resources("string", listOf("title", "label", "alias", "translated", "id", "field", "notRead"),
            Variant("Title", "Label", "Alias", "Other", "id", "field", "spare"),
            Variant(null, null, 0x7f010003, language = "zh"))
        val xml = xml(Node("TextView", mapOf("text" to 0x7f010001, "hint" to 0x7f010002)))
        val app = TracingFixture.xml(Node("manifest", children = listOf(Node("application", mapOf("label" to 0x7f010000)))))
        val code = TracingFixture.dex(listOf(ImmutableInstruction31i(Opcode.CONST, 0, 0x7f010004),
            ImmutableInstruction21c(Opcode.SGET, 0, ImmutableFieldReference("Lsample/R\$string;", "field", "I")),
            ImmutableInstruction21c(Opcode.SGET, 0, ImmutableFieldReference("Landroid/R\$string;", "notRead", "I")),
            ImmutableInstruction21c(Opcode.SPUT, 0, ImmutableFieldReference("Lsample/R\$string;", "notRead", "I"))))
        val bytes = apk("resources.arsc" to table, "res/a.xml" to xml, "classes.dex" to code, manifest = app)
        val result = inspect(cache.root, ApkTool.UNUSED_RESOURCES, bytes)
        assertEquals("true", result.value("complete"))
        val row = result.rows().single()
        assertEquals("sample:string/notRead", row.value("name"))
        val excluded = row.getValue("excludedIdsByFirstEvidence").jsonObject
        assertEquals("3", excluded.value("xmlReferences"))
        assertEquals("1", excluded.value("tableReferences"))
        assertEquals("1", excluded.value("dexIntegerCandidates"))
        assertEquals("1", excluded.value("staticRFieldNames"))
        assertTrue(inspect(cache.root, ApkTool.UNUSED_RESOURCES, bytes, "query" to "translated").rows().isEmpty())
    }

    @Test fun reportsDynamicResourceLookupsInvalidXmlAndUnavailableTables() {
        val lookup = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 4, 0, 1, 2, 3, 0,
            ImmutableMethodReference("Landroid/content/res/Resources;", "getIdentifier", List(3) { "Ljava/lang/String;" }, "I"))
        val bytes = apk("resources.arsc" to resources("string", listOf("maybe"), Variant("title")),
            "res/a.xml" to ByteArray(12), "classes.dex" to TracingFixture.dex(listOf(lookup)))
        val result = inspect(cache.root, ApkTool.UNUSED_RESOURCES, bytes, "query" to "0x7f010000")
        assertEquals("false", result.value("complete"))
        assertEquals("true", result.rows().single().value("getIdentifierObserved"))
        assertEquals("true", result.rows().single().value("partialScan"))
        assertEquals("low", result.rows().single().value("confidence"))
        val absent = inspect(cache.root, ApkTool.UNUSED_RESOURCES, apk("resources.arsc" to ByteArray(12)))
        assertTrue(absent.rows().isEmpty())
        assertTrue(absent.getValue("gaps").toString().contains("unreadable_table"))
    }

    @Test fun separatesSameSizeAndCrcFromIdenticalFilesAndComparesEveryScalarVariant() {
        val a = "plumless".toByteArray()
        val b = "buckeroo".toByteArray()
        assertEquals(CRC32().apply { update(a) }.value, CRC32().apply { update(b) }.value)
        val table = resources("string", listOf("first", "second", "other"), Variant("hi", "hi", "hi"),
            Variant("salut", "salut", "bonjour", language = "fr"))
        val bytes = apk("assets/a" to a, "assets/b" to b, "assets/c" to a, "res/raw/a" to b,
            "resources.arsc" to table, "classes.dex" to ByteArray(112))
        val result = inspect(cache.root, ApkTool.DUPLICATE, bytes, "section" to "files")
        assertEquals("0", result.value("dexScanned"))
        assertEquals("true", result.value("complete"))
        val rows = result.rows().associateBy { it.value("kind") }
        assertEquals(3, result.rows().size)
        assertEquals("assets/a", rows.getValue("file").value("duplicateOf"))
        assertEquals("assets/b", rows.getValue("resource_file").value("duplicateOf"))
        assertEquals("sample:string/second", rows.getValue("resource_value").value("name"))
        assertEquals(64, rows.getValue("file").value("contentSha256").length)
        assertNotEquals(rows.getValue("file").value("contentSha256"), rows.getValue("resource_file").value("contentSha256"))
        assertEquals("assets/a", inspect(cache.root, ApkTool.DUPLICATE, bytes, "section" to "files", "query" to "assets/c")
            .rows().single().value("duplicateOf"))
        assertEquals("false", inspect(cache.root, ApkTool.DUPLICATE, bytes).value("complete"))
    }

    @Test fun normalizesCodeAcrossDexWithoutEquatingDifferentTargetsOrBodylessMethods() {
        val other = "Lsample/other/Client;"
        val first = dex(cls(home, method(home, "fetch", call(model, "load")), method(home, "nativeA", flags = 0x109)))
        val second = dex(cls(other, method(other, "copy", call(model, "load")), method(other, "different", call(model, "read")),
            method(other, "nativeB", flags = 0x109)))
        val bytes = apk("classes.dex" to first, "classes2.dex" to second)
        val result = inspect(cache.root, ApkTool.DUPLICATE, bytes, "section" to "code")
        assertEquals("true", result.value("complete"))
        val match = result.rows().single()
        assertEquals("copy", match.value("memberName"))
        assertEquals("fetch", match.getValue("duplicateOf").jsonObject.value("memberName"))
        assertEquals("4", match.value("codeUnits"))
        assertEquals(64, match.value("normalizedSha256").length)
        assertEquals(match, inspect(cache.root, ApkTool.DUPLICATE, bytes, "query" to "copy").rows().single())
    }

    @Test fun cancellationInterruptsContentHashingInsteadOfRecordingAnUnreadableEntry() {
        val content = ByteArray(512 * 1024)
        val file = cache.newFile("large.apk").apply { writeBytes(apk("assets/a" to content, "assets/b" to content)) }
        val query = ApkQuery.parse(ApkTool.DUPLICATE, mapOf("path" to JsonPrimitive("~/workspace/large.apk"),
            "section" to JsonPrimitive("files")))!!
        var remaining = Int.MAX_VALUE
        val study = ApkStudy(query, file, "", "", emptyMap()) { if (--remaining == 0) throw CancellationException() }
        study.archive
        remaining = 7
        assertThrows(CancellationException::class.java) { study.duplicate() }
        assertEquals("0", study.page.result("").value("skipped"))
    }
}
