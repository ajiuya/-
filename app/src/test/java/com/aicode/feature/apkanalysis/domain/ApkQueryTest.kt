package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.DexCodeFixture.dexCode
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkQueryTest {
    @get:Rule val cache = TemporaryFolder()
    private val path = mapOf("path" to JsonPrimitive("~/workspace/demo.apk"))
    private val hash = JsonPrimitive("f".repeat(64))

    private fun parse(tool: ApkTool, section: String, vararg options: Pair<String, JsonElement>) =
        ApkQuery.parse(tool, path + ("section" to JsonPrimitive(section)) + options)

    private fun apk(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0))
            zip.closeEntry()
            for ((name, data) in entries) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun ApkQuery.read(data: ByteArray) = inspect(cache.root, { data.inputStream() }, {}) { null }
    private fun JsonObject.item() = getValue("items").jsonArray.single().jsonObject

    private fun digest(bytes: ByteArray) = JsonPrimitive(MessageDigest.getInstance("SHA-256").digest(bytes).digestHex())

    @Test fun distinguishesControlFlowBranchesSwitchesAndHandlers() {
        fun edges(words: IntArray, withTry: Boolean = false): List<JsonObject> {
            val bytes = apk("classes.dex" to dexCode(insns = words, withTry = withTry).bytes)
            val request = parse(ApkTool.CONTROL_FLOW, "edges", "dex" to JsonPrimitive("classes.dex"),
                "className" to JsonPrimitive("com.example.Owner"), "methodIndex" to JsonPrimitive(0),
                "expectedSha256" to digest(bytes))!!
            return request.read(bytes).getValue("items").jsonArray.map { it.jsonObject }
        }
        val branch = edges(intArrayOf(0x0038, 3, 0xfe28, 0x000e))
        assertThrows(InvalidApk::class.java) { edges(intArrayOf(0x0038, 3, 0xff28, 0x000e)) }
        assertEquals(setOf("true", "false", "goto").map(::JsonPrimitive).toSet(), branch.map { it["kind"] }.toSet())
        assertEquals(JsonPrimitive(true), branch.last()["backward"])
        val cases = edges(intArrayOf(0x002b, 4, 0, 0x000e, 0x0100, 1, 42, 0, 3, 0))
        assertEquals(JsonPrimitive(42), cases.first()["case"])
        assertEquals(JsonPrimitive("default"), cases.last()["kind"])
        assertEquals(JsonPrimitive("exception"), edges(intArrayOf(0x0027), true).single()["kind"])
        assertThrows(InvalidApk::class.java) { edges(intArrayOf(0x0038, 1, 0x000e)) }
    }

    @Test fun comparesInstructionsWithBothHashesAndAlignsInsertions() {
        val old = apk("classes.dex" to dexCode(insns = intArrayOf(0x0012, 0x000e)).bytes)
        val new = apk("classes.dex" to dexCode(insns = intArrayOf(0x0012, 0x1012, 0x000e)).bytes)
        val args = arrayOf("className" to JsonPrimitive("com.example.Owner"), "memberName" to JsonPrimitive("target"),
            "descriptor" to JsonPrimitive("(I)V"), "basePath" to JsonPrimitive("~/workspace/old.apk"))
        assertNull(parse(ApkTool.METHOD_DIFF, "instructions", *args))
        val request = parse(ApkTool.METHOD_DIFF, "instructions", *args, "expectedSha256" to digest(new),
            "expectedBaseSha256" to digest(old))!!
        val result = request.inspect(cache.root, { new.inputStream() }, {}, { old.inputStream() }) { null }
        assertEquals(JsonPrimitive(true), result["aligned"])
        assertEquals(JsonPrimitive("added"), result.item()["change"])
        assertEquals(JsonPrimitive(1), result.item()["address"])
        assertTrue(result.item().getValue("instruction").toString().contains("1012"))
    }

    @Test fun retracesOnlyMatchingFramesPreservingAmbiguousAndUnknownEntries() {
        val bytes = """# pg_map_id: 123abcd
            |com.demo.Entry -> a:
            |    java.lang.String title -> b
            |    1:3:void com.demo.Helper.foo():40:42 -> c
            |    1:3:void main():60 -> c
            |    4:8:void other():70:74 -> c
        """.trimMargin().toByteArray()
        val mapping = "path" to JsonPrimitive("~/workspace/mapping.txt")
        val trace = "stackTrace" to JsonPrimitive("at a.c(SourceFile:2)\nat a.c(SourceFile:5)\nat x.y(Unknown Source)")
        val result = parse(ApkTool.RETRACE, "stack", mapping, trace)!!.read(bytes)
        val rows = result.getValue("items").jsonArray.map { it.jsonObject }
        assertEquals(listOf(JsonPrimitive(41), JsonPrimitive(60), JsonPrimitive(71), JsonNull), rows.map { it["originalLine"] })
        assertEquals(JsonPrimitive(1), result["unresolved"])
        assertEquals(JsonPrimitive(1), result["ambiguousOrInlined"])
        assertEquals(JsonPrimitive("com.demo.Helper"), rows.first()["originalClass"])
        val member = parse(ApkTool.RETRACE, "member", mapping, "className" to JsonPrimitive("a"), "memberName" to JsonPrimitive("b"))!!
        assertEquals(JsonPrimitive("java.lang.String title"), member.read(bytes).item()["originalSignature"])
        assertNull(parse(ApkTool.RETRACE, "stack", "path" to JsonPrimitive("~/workspace/../mapping.txt"), trace))
        assertThrows(ApkSourceChanged::class.java) { member.copy(expectedSha256 = "0".repeat(64)).read(bytes) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun handlesSplitSetsWithoutTreatingMetadataAsVerifiedSignatures() {
        val sample = apk("assets/demo" to byteArrayOf(1))
        val verify = parse(ApkTool.VERIFY, "verification")!!.read(sample)
        assertEquals(JsonPrimitive(false), verify["verified"])
        val xapk = "path" to JsonPrimitive("~/workspace/demo.xapk")
        val archive = parse(ApkTool.SPLIT, "packages", xapk)!!
        val result = archive.read(apk("base.apk" to sample, "lang.apk" to sample))
        assertEquals(JsonPrimitive(2), result["packages"])
        assertEquals(JsonPrimitive(false), result["sameVerifiedSigners"])
        assertEquals(JsonPrimitive(false), result["consistent"])
        assertThrows(InvalidApk::class.java) { archive.read(apk("../evil.apk" to sample)) }
        assertThrows(InvalidApk::class.java) { archive.read(apk("nested.apks" to sample)) }
        val parts = "splitPaths" to JsonArray(listOf(JsonPrimitive("~/workspace/lang.apk")))
        assertNull(parse(ApkTool.SPLIT, "packages", xapk, parts))
        val query = parse(ApkTool.SPLIT, "packages", parts, "limit" to JsonPrimitive(1))!!
        fun read(q: ApkQuery, part: ByteArray) = q.inspect(cache.root, { sample.inputStream() }, {}, openSplit = { part.inputStream() }) { null }
        val first = read(query, sample)
        val second = parse(ApkTool.SPLIT, "packages", parts, "limit" to JsonPrimitive(1), "offset" to first.getValue("nextOffset"),
            "expectedSha256" to first.getValue("sha256"), "expectedSetSha256" to first.getValue("setSha256"))!!
        assertEquals(JsonPrimitive("~/workspace/lang.apk"), read(second, sample).item()["entry"])
        assertThrows(ApkSourceChanged::class.java) { read(second, apk()) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    private fun splitApk(vararg attributes: Pair<String, Any>, required: Any? = null, usesSplit: String? = null): ByteArray {
        val attrs = mapOf("package" to "dev.demo", "versionCode" to "42") + attributes
        val children = buildList {
            if (usesSplit != null) add(Node("uses-split", mapOf("name" to usesSplit)))
            if (required != null) add(Node("application", mapOf("isSplitRequired" to required)))
        }
        val xml = TracingFixture.xml(Node("manifest", attrs, children))
        val buffer = ByteBuffer.wrap(xml).order(ByteOrder.LITTLE_ENDIAN)
        val firstAttr = 8 + buffer.getInt(12) + 36
        for ((i, key) in attrs.keys.withIndex()) {
            if (key == "split" || key == "configForSplit") buffer.putInt(firstAttr + 20 * i, -1)
        }
        return TracingFixture.apk(manifest = xml)
    }

    private fun inspectSplits(vararg parts: ByteArray): JsonObject {
        if (parts.size == 1) return parse(ApkTool.SPLIT, "packages")!!.read(parts.single())
        val archive = parse(ApkTool.SPLIT, "packages", "path" to JsonPrimitive("~/workspace/demo.apks"))!!
        return archive.read(apk(*parts.mapIndexed { index, bytes -> "part$index.apk" to bytes }.toTypedArray()))
    }

    @Test fun distinguishesStandaloneBaseFromMissingRequiredSplitAndUnknownDeclarations() {
        val standalone = inspectSplits(splitApk("splitTypes" to ""))
        assertEquals(JsonPrimitive(true), standalone["splitRequirementsKnown"])
        assertEquals(JsonPrimitive(false), standalone["missingRequiredSplit"])
        assertEquals(JsonPrimitive(0), standalone["missingCount"])
        assertEquals(JsonPrimitive(standalone.item()["status"] != JsonPrimitive("unavailable")), standalone["complete"])
        val required = inspectSplits(splitApk(required = "true"))
        assertEquals(JsonPrimitive(true), required.item()["isSplitRequired"])
        assertEquals(JsonPrimitive(true), required["missingRequiredSplit"])
        assertEquals(JsonPrimitive(1), required["missingCount"])
        assertEquals(JsonPrimitive(false), required["complete"])
        assertEquals(JsonPrimitive(false), required["consistent"])
        for (unknown in listOf(splitApk(required = 0x7f010001), splitApk("requiredSplitTypes" to "base__abi,,x"),
            splitApk("splitTypes" to "@string/types"))) {
            val result = inspectSplits(unknown)
            assertEquals(JsonPrimitive(false), result["splitRequirementsKnown"])
            assertEquals(JsonNull, result["missingRequiredSplit"])
            assertEquals(JsonPrimitive(false), result["complete"])
            assertEquals(JsonPrimitive(false), result["consistent"])
        }
    }

    @Test fun splitTypeRequirementsAreDistinctFromNamedDependenciesAndFileNames() {
        val base = splitApk("requiredSplitTypes" to "base__abi, base__density,base__abi", required = "true")
        val density = splitApk("split" to "config.hdpi", "splitTypes" to "base__density")
        val abi = splitApk("split" to "config.arm64_v8a", "splitTypes" to "base__abi")
        val alone = inspectSplits(base)
        assertEquals(JsonPrimitive(2), alone["missingCount"])
        assertEquals(JsonPrimitive(true), alone["missingRequiredSplit"])
        val missing = inspectSplits(base, density)
        assertEquals(JsonPrimitive(1), missing["missingCount"])
        assertEquals(JsonPrimitive(1), missing["missingSplitTypeCount"])
        assertEquals(JsonPrimitive(true), missing["missingRequiredSplit"])
        assertEquals(JsonArray(listOf(JsonPrimitive("base__abi"))), missing["missingSplitTypes"])
        assertEquals(JsonPrimitive(false), missing["consistent"])
        assertEquals(JsonPrimitive(false), missing["complete"])
        val named = inspectSplits(base, density, splitApk("split" to "base__abi", "configForSplit" to "feature", usesSplit = "other"))
        assertEquals(JsonPrimitive(3), named["missingCount"])
        assertEquals(listOf("feature", "other").map(::JsonPrimitive), named.getValue("missingDependencies").jsonArray.toList())
        val namedOnly = inspectSplits(splitApk(usesSplit = "other"))
        assertEquals(JsonPrimitive(true), namedOnly["missingRequiredSplit"])
        assertEquals(JsonPrimitive(1), namedOnly["missingCount"])
        assertEquals(JsonPrimitive(false), namedOnly["complete"])
        val supplied = inspectSplits(base, density, abi)
        assertEquals(JsonPrimitive(0), supplied["missingCount"])
        assertEquals(JsonPrimitive(true), supplied["splitRequirementsKnown"])
        assertEquals(JsonPrimitive(false), supplied["missingRequiredSplit"])
        assertEquals(JsonPrimitive(false), supplied["sameVerifiedSigners"])
        assertEquals(JsonPrimitive(false), supplied["consistent"])
        assertEquals(JsonArray(listOf(JsonPrimitive("base__abi"))), supplied.getValue("items").jsonArray.last().jsonObject["splitTypes"])
    }

    @Test fun comparesHexadecimalVersionWordsAndKeepsUnresolvedVersionsUnknown() {
        val decimal = splitApk("versionCodeMajor" to "2")
        val hex = splitApk("split" to "lang", "versionCode" to "0x2a", "versionCodeMajor" to "0X02")
        val result = inspectSplits(decimal, hex)
        assertEquals(JsonPrimitive(true), result["sameVersion"])
        assertEquals(JsonPrimitive(8589934634L), result.getValue("items").jsonArray.last().jsonObject["versionCode"])
        assertEquals(JsonPrimitive(false), inspectSplits(decimal, splitApk("split" to "lang"))["sameVersion"])
        for (invalid in listOf(splitApk("versionCode" to 0x7f010001), splitApk("versionCode" to "0x100000000"),
            splitApk("versionCodeMajor" to "0x80000000"), splitApk("versionCode" to "0x+2a"))) {
            val unknown = inspectSplits(invalid, hex)
            assertEquals(JsonNull, unknown["sameVersion"])
            assertEquals(JsonPrimitive(false), unknown["complete"])
            assertEquals(JsonPrimitive(false), unknown["consistent"])
        }
    }

    @Test fun separatesFrameworkHintsAndVersionFiles() {
        val sample = apk("assets/flutter_assets/test" to byteArrayOf(1), "META-INF/androidx.demo_demo.version" to "1.2.3\n".toByteArray())
        val framework = parse(ApkTool.SDK_DETECT, "frameworks")!!.read(sample).item()
        assertEquals(JsonPrimitive("Flutter"), framework["sdk"])
        assertEquals(JsonNull, framework["version"])
        assertEquals(JsonPrimitive("1.2.3"), parse(ApkTool.SDK_DETECT, "libraries")!!.read(sample).item()["version"])
    }

    @Test fun separatesToolSectionsAndBoundsArguments() {
        val owner = "className" to JsonPrimitive("demo.Home")
        val entry = "dex" to JsonPrimitive("classes.dex")
        val resource = "resourceId" to JsonPrimitive("0x7f010000")
        val base = "basePath" to JsonPrimitive("~/workspace/old.apk")
        for (tool in ApkTool.entries) {
            val args = when (tool) {
                ApkTool.DECOMPILE, ApkTool.SMALI -> path + owner + entry
                ApkTool.XREF, ApkTool.CLASS_TREE -> path + owner
                ApkTool.FIND, ApkTool.STRINGS -> path + ("query" to JsonPrimitive("Home"))
                ApkTool.VALUE_TRACE, ApkTool.CALL_GRAPH -> path + owner + ("memberName" to JsonPrimitive("run"))
                ApkTool.SOURCE_LINK -> path + owner + ("sourcePaths" to JsonArray(listOf(JsonPrimitive("~/workspace/Home.kt"))))
                ApkTool.NATIVE_CRASH -> path + mapOf("entry" to JsonPrimitive("lib/arm64-v8a/libapp.so"),
                    "symbolsPath" to JsonPrimitive("~/workspace/libapp.so"), "stackTrace" to JsonPrimitive("#00 pc 00000214 libapp.so"))
                ApkTool.ANR_TRACE, ApkTool.THREAD_GRAPH, ApkTool.MEMORY_PROFILE -> path + ("logPath" to JsonPrimitive("~/workspace/report.txt"))
                ApkTool.PERFORMANCE_TRACE -> path + ("logPath" to JsonPrimitive("~/workspace/report.perfetto-trace"))
                ApkTool.SPLIT_VIEW -> path + ("splitPaths" to JsonArray(listOf(JsonPrimitive("~/workspace/part.apk"))))
                ApkTool.REGRESSION_TRACE -> path + base + ("stackTrace" to JsonPrimitive("at demo.Home.run(Home.kt:10)"))
                ApkTool.BUNDLE -> mapOf("path" to JsonPrimitive("~/workspace/demo.aab"))
                ApkTool.RESOURCE_REF, ApkTool.RESOURCE_VALUES, ApkTool.UI_TRACE, ApkTool.RESOURCE_RESOLVE -> path + resource
                ApkTool.CRASH_TRACE -> path + ("stackTrace" to JsonPrimitive("at demo.Home.run(Home.kt:10)"))
                ApkTool.ASSET_PREVIEW -> path + ("entry" to JsonPrimitive("res/layout/home.xml"))
                ApkTool.DATA_FLOW, ApkTool.CONTROL_FLOW -> path + owner + entry + ("methodIndex" to JsonPrimitive(0)) + ("expectedSha256" to hash)
                ApkTool.RETRACE -> mapOf("path" to JsonPrimitive("~/workspace/mapping.txt"), owner)
                ApkTool.DIFF, ApkTool.METHOD_DIFF, ApkTool.SIZE_DIFF -> path + base
                else -> path
            }
            assertEquals(tool.sections.first(), ApkQuery.parse(tool, args)?.section)
            if (args != path) assertNull(ApkQuery.parse(tool, path))
            for (section in ApkTool.entries.flatMap { it.sections }.toSet() - tool.sections) {
                assertNull(ApkQuery.parse(tool, args + ("section" to JsonPrimitive(section))))
            }
            for (bad in listOf("demo.apk", "/tmp/test.apk", "~/workspace/../app.apk", "~/workspace2/app.apk",
                "~/workspace//app.apk", "~/workspace/a\\b.apk", "~/workspace/a\n.apk", "~/workspace/demo.apks")) {
                if (tool == ApkTool.SPLIT && bad == "~/workspace/demo.apks") {
                    assertNotNull(ApkQuery.parse(tool, args + ("path" to JsonPrimitive(bad))))
                } else assertNull(bad, ApkQuery.parse(tool, args + ("path" to JsonPrimitive(bad))))
                if (tool.comparesPackages) assertNull(ApkQuery.parse(tool, args + ("basePath" to JsonPrimitive(bad))))
            }
            for (value in listOf(JsonPrimitive(0), JsonPrimitive(21), JsonPrimitive("2"), JsonNull)) {
                assertNull(ApkQuery.parse(tool, args + ("limit" to value)))
            }
        }
        assertNull(parse(ApkTool.DIFF, "summary", "basePath" to path.getValue("path")))
        assertNull(parse(ApkTool.DIFF, "files", base, "expectedSha256" to hash))
        assertNull(parse(ApkTool.DIFF, "files", base, "expectedBaseSha256" to hash))
        assertNull(parse(ApkTool.SMALI, "smali", owner, entry, "methodIndex" to JsonPrimitive(1)))
        assertNull(parse(ApkTool.DECOMPILE, "java", owner, entry, "query" to JsonPrimitive("Demo")))
        assertNull(parse(ApkTool.XREF, "method", owner))
        assertNull(parse(ApkTool.XREF, "field", owner, "memberName" to JsonPrimitive("n"), "descriptor" to JsonPrimitive("(I)I")))
        assertNull(parse(ApkTool.RESOURCE_REF, "xml", resource, entry))
        assertNull(parse(ApkTool.RESOURCE_REF, "dex", "resourceId" to JsonPrimitive("0x1234")))
        for (bad in listOf("res/../a.xml", "res/x//a.xml", "../res/test.xml", "assets/a.xml", "res/raw/image.jpg")) {
            assertNull(parse(ApkTool.XML, "xml", "entry" to JsonPrimitive(bad)))
        }
        assertNull(parse(ApkTool.DEX, "members"))
        assertNull(parse(ApkTool.NATIVE, "exports"))
        assertNull(parse(ApkTool.NATIVE, "jni", "entry" to JsonPrimitive("lib/../test.so")))
        assertNull(parse(ApkTool.NATIVE, "libraries", "entry" to JsonPrimitive("lib/arm64-v8a/test.so")))
        assertNull(parse(ApkTool.FIND, "class", "query" to JsonPrimitive(" ")))
        assertNull(parse(ApkTool.STRINGS, "resources", "query" to JsonPrimitive("Hello"), entry))
        assertNull(parse(ApkTool.CALL_GRAPH, "callees", owner))
        assertNull(parse(ApkTool.CLASS_TREE, "children", owner, "depth" to JsonPrimitive(5)))
        assertNull(parse(ApkTool.CLASS_TREE, "parents", owner, "packagePrefix" to JsonPrimitive("demo..bad")))
        assertNull(parse(ApkTool.INFO, "summary", "depth" to JsonPrimitive(1)))
        assertNull(parse(ApkTool.DEX, "methods", "query" to JsonPrimitive("  ")))
        assertNull(parse(ApkTool.DEX, "classes", "dex" to JsonPrimitive("classes01.dex")))
        assertNull(parse(ApkTool.INFO, "manifest", "offset" to JsonPrimitive(1)))
        assertNull(parse(ApkTool.RESOURCES, "files", "expectedSha256" to JsonPrimitive("g".repeat(64))))
        assertNull(parse(ApkTool.INFO, "summary", "extra" to JsonPrimitive(true)))
        val selection = arrayOf("dex" to JsonPrimitive("classes.dex"), "methodIndex" to JsonPrimitive(1))
        assertNull(parse(ApkTool.DEX, "instructions", *selection))
        assertNotNull(parse(ApkTool.DEX, "instructions", *selection, "expectedSha256" to hash))
    }

    @Test fun crashTraceRequiresMatchingApkAndMappingOnEveryContinuation() {
        val data = apk("classes.dex" to dexCode(insns = intArrayOf(0x000e)).bytes)
        val map = "demo.Home -> com.example.Owner:\n    void run(int) -> target\n".toByteArray()
        val stack = "stackTrace" to JsonPrimitive("at com.example.Owner.target(SourceFile:1)")
        val mapping = "mappingPath" to JsonPrimitive("~/workspace/app.mapping")
        val expected = "expectedSha256" to digest(data)
        val expectedMapping = "expectedMappingSha256" to digest(map)
        val offset = "offset" to JsonPrimitive(1)
        fun query(vararg options: Pair<String, JsonElement>) = parse(ApkTool.CRASH_TRACE, "stack", stack, *options)
        assertNotNull(query(mapping))
        assertNull(query(mapping, offset, expected))
        assertNull(query(mapping, "startDex" to JsonPrimitive(1), expected))
        assertNull(query(mapping, expectedMapping))
        assertNull(query(expected, expectedMapping))
        assertNull(query("mappingPath" to JsonPrimitive("~/workspace/../app.map")))
        assertNull(query("mappingPath" to JsonPrimitive("~/workspace/home.apk")))
        val request = requireNotNull(query(mapping, offset, expected, expectedMapping))
        assertThrows(ApkSourceChanged::class.java) {
            request.inspect(cache.root, { data.inputStream() }, {}, openMapping = { (map + 32.toByte()).inputStream() }) { null }
        }
        assertThrows(ApkSourceChanged::class.java) {
            request.inspect(cache.root, { apk().inputStream() }, {}, openMapping = { error("Unexpected mapping read") }) { null }
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun keepsDiagnosticsSpecificToTheirSections() {
        val owner = "className" to JsonPrimitive("demo.Home")
        val dex = "dex" to JsonPrimitive("classes.dex")
        val expected = "expectedSha256" to hash
        val index = "methodIndex" to JsonPrimitive(0)
        assertNull(parse(ApkTool.DECOMPILE, "paired", owner, dex, expected))
        assertNull(parse(ApkTool.DECOMPILE, "paired", owner, dex, index))
        assertNotNull(parse(ApkTool.DECOMPILE, "paired", owner, dex, expected, index))
        assertNotNull(parse(ApkTool.DECOMPILE, "related", owner, dex))
        for ((key, bad) in listOf("register" to 65536, "address" to 32768)) {
            assertNotNull(parse(ApkTool.DATA_FLOW, "uses", owner, dex, expected, index, key to JsonPrimitive(0)))
            assertNull(parse(ApkTool.CONTROL_FLOW, "blocks", owner, dex, expected, index, key to JsonPrimitive(0)))
            for (value in listOf(JsonPrimitive(-1), JsonPrimitive(bad), JsonPrimitive("0"), JsonNull)) {
                assertNull(parse(ApkTool.DATA_FLOW, "uses", owner, dex, expected, index, key to value))
            }
        }
        val term = "query" to JsonPrimitive("Home")
        val start = "startDex" to JsonPrimitive(1)
        assertNull(parse(ApkTool.UI_TRACE, "all", term, "resourceId" to JsonPrimitive("0x7f010000")))
        assertNull(parse(ApkTool.UI_TRACE, "xml", term, start, expected))
        assertNull(parse(ApkTool.COMPONENT_GRAPH, "manifest", start, expected))
        assertNull(parse(ApkTool.DEPENDENCY_GRAPH, "native", start, expected))
        assertNotNull(parse(ApkTool.UI_TRACE, "dex", term, start, expected))
        for (entry in listOf("res/../file", "assets//logo.png", "assets/https:logo", "/assets/home", "classes.dex")) {
            assertNull(parse(ApkTool.ASSET_PREVIEW, "preview", "entry" to JsonPrimitive(entry)))
        }
        assertNull(parse(ApkTool.REPORT, "html", "outputPath" to JsonPrimitive("~/workspace/report.html")))
        assertNull(parse(ApkTool.REPORT, "html", expected, "offset" to JsonPrimitive(1)))
        assertNull(parse(ApkTool.SIZE_DIFF, "abi", expected, "basePath" to JsonPrimitive("~/workspace/base.apk")))
    }

    @Test fun diagnosticPagesRespectCharacterAndByteBudgetsWithoutLosingRows() {
        val request = parse(ApkTool.DEPENDENCY_GRAPH, "packages", "expectedSha256" to hash)!!
        for (text in listOf("a".repeat(3900), "界".repeat(3900), "\"".repeat(3900))) {
            val seen = mutableListOf<Int>()
            var offset = 0
            do {
                val page = ApkPage(request.copy(offset = offset))
                for (id in 0 until 25) {
                    if (!page.add { JsonArray(listOf(JsonPrimitive(id), JsonPrimitive(text))) }) break
                }
                val json = page.items.toString()
                assertTrue(json.length < 40_000)
                assertTrue(json.toByteArray().size < 64 * 1024)
                assertTrue(page.items.isNotEmpty())
                seen.addAll(page.items.map { it.jsonArray.first().toString().toInt() })
                val next = page.nextOffset ?: break
                assertTrue(next > offset && next < 25)
                assertEquals(seen.size, next)
                offset = next
            } while (true)
            assertEquals((0 until 25).toList(), seen)
        }
    }

    @Test fun pagesFilteredFilesAndRejectsChangedBytesBeforeParsing() {
        val data = apk("res/raw/one" to ByteArray(16), "res/raw/two" to ByteArray(8), "assets/three" to ByteArray(12))
        val options = arrayOf("query" to JsonPrimitive("RAW"), "limit" to JsonPrimitive(1))
        val first = parse(ApkTool.RESOURCES, "files", *options)!!.read(data)
        assertEquals(JsonPrimitive(2), first["matched"])
        assertEquals(JsonPrimitive("res/raw/one"), first.item()["path"])
        val next = parse(ApkTool.RESOURCES, "files", *options, "offset" to first.getValue("nextOffset"),
            "expectedSha256" to first.getValue("sha256"))!!
        val last = next.read(data)
        assertEquals(JsonPrimitive("res/raw/two"), last.item()["path"])
        assertEquals(JsonNull, last["nextOffset"])
        assertThrows(ApkSourceChanged::class.java) { next.read(byteArrayOf(1, 2, 3)) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun switchesDexAtPageBoundaryAndResolvesOnlySelectedMethod() {
        val firstDex = dexCode(insns = intArrayOf(0x000e)).bytes
        val secondDex = dexCode(insns = intArrayOf(0x001c, 0, 0x000e), owner = "Ldemo/Second;").bytes
        val data = apk("classes.dex" to firstDex, "classes2.dex" to secondDex)
        val filter = arrayOf("query" to JsonPrimitive("target"), "limit" to JsonPrimitive(1))
        val first = parse(ApkTool.DEX, "methods", *filter)!!.read(data)
        assertEquals(JsonPrimitive("classes.dex"), first.item()["dex"])
        val expected = "expectedSha256" to first.getValue("sha256")
        val second = parse(ApkTool.DEX, "methods", *filter, expected, "offset" to first.getValue("nextOffset"))!!.read(data)
        assertEquals(JsonPrimitive("classes2.dex"), second.item()["dex"])
        assertEquals(JsonPrimitive("defined"), second.item()["definition"])
        assertEquals(JsonNull, second["nextOffset"])
        val code = arrayOf(expected, "dex" to second.item().getValue("dex"), "methodIndex" to second.item().getValue("methodIndex"),
            "limit" to JsonPrimitive(1))
        val page = parse(ApkTool.DEX, "instructions", *code)!!.read(data)
        assertEquals(JsonPrimitive("demo.Second"), page["ownerClass"])
        assertEquals(JsonPrimitive("const-class"), page.item()["mnemonic"])
        assertEquals(JsonPrimitive(2), page["nextOffset"])
        val end = parse(ApkTool.DEX, "instructions", *code, "offset" to page.getValue("nextOffset"))!!.read(data)
        assertEquals(JsonPrimitive("return-void"), end.item()["mnemonic"])
        assertEquals(JsonNull, end["nextOffset"])
        assertThrows(InvalidDexPosition::class.java) {
            parse(ApkTool.DEX, "instructions", *code, "offset" to JsonPrimitive(1))!!.read(data)
        }
        val members = parse(ApkTool.DEX, "members", "dex" to JsonPrimitive("classes2.dex"),
            "className" to JsonPrimitive("demo.Second"))!!.read(data)
        assertEquals(second.item()["methodIndex"], members.item()["methodIndex"])
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    private fun dexWithMethods(owner: String, methods: List<ImmutableMethod>): ByteArray {
        val cls = ImmutableClassDef(owner, 1, "Ljava/lang/Object;", emptyList(), null, emptySet(), emptyList(), methods)
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), listOf(cls)))
        return store.data
    }

    @Test fun pagesLongMethodSignaturesByEncodedSizeAtFirstUnreturnedGlobalId() {
        val dexNames = listOf("classes.dex", "classes2.dex")
        val expectedIds = (0 until 50).filter { it % 25 % 2 == 1 }
        for (symbol in listOf("a", "界", "\"")) {
            val type = "Ldemo/${symbol.repeat(320)};"
            val parameters = List(12) { ImmutableMethodParameter(type, emptySet(), null) }
            fun dex(owner: String) = dexWithMethods(owner, List(25) { i ->
                val suffix = if (i % 2 == 0) "skip" else "wanted"
                ImmutableMethod(owner, "m${100 + i}$suffix", parameters, "V", 0x109, emptySet(), emptySet(), null)
            })
            val data = apk(dexNames[0] to dex("Ldemo/A;"), dexNames[1] to dex("Ldemo/B;"))
            val query = "query" to JsonPrimitive("wanted")
            val seen = mutableListOf<Int>()
            var offset = 0
            do {
                val page = parse(ApkTool.DEX, "methods", query, "offset" to JsonPrimitive(offset), "expectedSha256" to digest(data))!!.read(data)
                val encoded = page.toString()
                assertTrue(encoded.length <= 40_000)
                assertTrue(encoded.toByteArray().size <= 64 * 1024)
                val rows = page.getValue("items").jsonArray
                assertTrue(rows.size in 1..19)
                for (row in rows.map { it.jsonObject }) {
                    val dex = dexNames.map(::JsonPrimitive).indexOf(row.getValue("dex"))
                    val local = row.getValue("methodIndex").toString().toInt()
                    seen += dex * 25 + local
                    assertEquals(JsonPrimitive("m${100 + local}wanted"), row["name"])
                }
                assertEquals(JsonPrimitive(expectedIds.getOrNull(seen.size)), page["nextOffset"])
                offset = expectedIds.getOrNull(seen.size) ?: break
            } while (true)
            assertEquals(expectedIds, seen)
        }
    }

    @Test fun pagesLargeInstructionLabelsAndMethodMetadataAtCodeUnitBoundaries() {
        val owner = "Ldemo/Calls;"
        val reference = ImmutableMethodReference(owner, "z" + "界".repeat(1990), emptyList(), "V")
        val calls = List(20) { ImmutableInstruction35c(Opcode.INVOKE_STATIC, 0, 0, 0, 0, 0, 0, reference) }
        val body = ImmutableMethodImplementation(15, calls + ImmutableInstruction10x(Opcode.RETURN_VOID), emptyList(), emptyList())
        val parameters = List(15) { ImmutableMethodParameter("Ldemo/${"界".repeat(490)};", emptySet(), null) }
        val method = ImmutableMethod(owner, "a" + "界".repeat(3900), parameters, "V", 9, emptySet(), emptySet(), body)
        val data = apk("classes.dex" to dexWithMethods(owner, listOf(method)))
        val args = arrayOf("dex" to JsonPrimitive("classes.dex"), "methodIndex" to JsonPrimitive(0), "expectedSha256" to digest(data))
        val addresses = (0..60 step 3).toList()
        val seen = mutableListOf<Int>()
        var offset = 0
        do {
            val page = parse(ApkTool.DEX, "instructions", *args, "offset" to JsonPrimitive(offset))!!.read(data)
            assertTrue(page.toString().length <= 40_000)
            assertTrue(page.toString().toByteArray().size <= 64 * 1024)
            assertEquals(JsonNull, page["stopReason"])
            val rows = page.getValue("items").jsonArray
            assertTrue(rows.size in 1..19)
            for (row in rows.map { it.jsonObject }) {
                val address = row.getValue("address").toString().toInt()
                seen += address
                if (address < 60) assertTrue(row.getValue("references").jsonArray.single().toString().length > 1900)
            }
            assertEquals(JsonPrimitive(addresses.getOrNull(seen.size)), page["nextOffset"])
            offset = addresses.getOrNull(seen.size) ?: break
        } while (true)
        assertEquals(addresses, seen)
    }

    @Test fun readsAnExactClassAndPagesASingleSmaliMethod() {
        val owner = "Lcom/example/Owner;"
        val code = ImmutableMethodImplementation(1, listOf(ImmutableInstruction10x(Opcode.RETURN_VOID)), emptyList(), emptyList())
        val method = ImmutableMethod(owner, "target", listOf(ImmutableMethodParameter("I", emptySet(), "number")),
            "V", 9, emptySet(), emptySet(), code)
        val classes = listOf(
            ImmutableClassDef(owner, 1, "Ljava/lang/Object;", emptyList(), null, emptyList(), emptyList(), listOf(method)),
            ImmutableClassDef("Ldemo/Another;", 1, "Ljava/lang/Object;", emptyList(), null, emptyList(), emptyList(), emptyList()),
        )
        val store = MemoryDataStore()
        DexPool.writeTo(store, ImmutableDexFile(Opcodes.getDefault(), classes))
        val data = apk("classes.dex" to store.data)
        val selected = arrayOf("className" to JsonPrimitive("com.example.Owner"), "dex" to JsonPrimitive("classes.dex"))
        val decompile = parse(ApkTool.DECOMPILE, "java", *selected)!!
        val otherCache = cache.newFile("unrelated")
        val java = decompile.read(data)
        assertTrue(otherCache.isFile)
        assertThrows(CancellationException::class.java) {
            decompile.inspect(cache.root, { data.inputStream() }, {
                if (cache.root.listFiles()!!.any { it.isDirectory }) throw CancellationException()
            }) { null }
        }
        assertEquals(listOf(otherCache), cache.root.listFiles()!!.toList())
        assertEquals(JsonPrimitive("jadx"), java["engine"])
        assertTrue(java.getValue("items").toString().contains("target("))
        assertEquals(JsonPrimitive(false), java["incomplete"])
        assertFalse(java.getValue("items").toString().contains("Another"))
        val options = arrayOf("methodIndex" to JsonPrimitive(0), "expectedSha256" to java.getValue("sha256"),
            "limit" to JsonPrimitive(1))
        val first = parse(ApkTool.SMALI, "smali", *selected, *options)!!.read(data)
        assertTrue(first.item().getValue("text").toString().contains("target(I)V"))
        val next = parse(ApkTool.SMALI, "smali", *selected, *options, "offset" to first.getValue("nextOffset"))!!.read(data)
        assertEquals(JsonPrimitive(2), next.item()["line"])
        assertThrows(ApkEntryMissing::class.java) {
            parse(ApkTool.SMALI, "smali", *selected, *options, "methodIndex" to JsonPrimitive(2))!!.read(data)
        }
        assertThrows(ApkEntryMissing::class.java) {
            parse(ApkTool.DECOMPILE, "java", *selected, "className" to JsonPrimitive("other.Owner"))!!.read(data)
        }
        assertEquals(listOf(otherCache), cache.root.listFiles()!!.toList())
    }

    @Test fun checksDeclaredDexStringLengthsBeforeInvokingEitherEngine() {
        val bytes = dexCode(insns = intArrayOf(0x000e)).bytes
        val dex = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        DexCodeFixture.uleb(bytes.size + 1).copyInto(bytes, dex.getInt(dex.getInt(60)))
        val data = apk("classes.dex" to bytes)
        val owner = "className" to JsonPrimitive("com.example.Owner")
        for (tool in listOf(ApkTool.SMALI, ApkTool.DECOMPILE)) {
            val view = parse(tool, tool.sections.first(), owner, "dex" to JsonPrimitive("classes.dex"))!!
            assertThrows(InvalidApk::class.java) { view.read(data) }
        }
        val refs = parse(ApkTool.XREF, "class", owner)!!.read(data)
        assertEquals(JsonPrimitive(false), refs["complete"])
        assertEquals(JsonPrimitive(1), refs["skipped"])
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun distinguishesMethodFieldTypeAndIntegerReferencesAcrossDexFiles() {
        val body = intArrayOf(0x001c, 0, 0x0060, 0, 0x1071, 1, 0, 0x0014, 0x0002, 0x7f01, 0x000e)
        val data = apk("classes.dex" to ByteArray(112), "classes2.dex" to dexCode(insns = body, referencedName = "next").bytes)
        val owner = "className" to JsonPrimitive("com.example.Owner")
        val caller = "dex" to JsonPrimitive("classes2.dex")
        val sites = parse(ApkTool.XREF, "class", owner)!!.read(data)
        assertEquals(JsonPrimitive(false), sites["complete"])
        assertEquals(JsonPrimitive(1), sites["skipped"])
        assertEquals(listOf("type", "field", "method").map(::JsonPrimitive), sites.getValue("items").jsonArray.map { it.jsonObject["kind"] })
        val member = "memberName" to JsonPrimitive("next")
        val method = parse(ApkTool.XREF, "method", owner, caller, member, "descriptor" to JsonPrimitive("(I)V"))!!.read(data)
        assertEquals(JsonPrimitive(true), method["complete"])
        assertEquals(JsonPrimitive(4), method.item()["address"])
        assertEquals(JsonPrimitive("classes2.dex"), method.item()["dex"])
        val overload = parse(ApkTool.XREF, "method", owner, caller, member, "descriptor" to JsonPrimitive("()V"))!!.read(data)
        assertTrue(overload.getValue("items").jsonArray.isEmpty())
        val field = parse(ApkTool.XREF, "field", owner, caller, "memberName" to JsonPrimitive("count"))!!.read(data)
        assertEquals(JsonPrimitive("I"), field.item()["targetDescriptor"])
        val ref = parse(ApkTool.RESOURCE_REF, "dex", caller, "resourceId" to JsonPrimitive("0x7f010002"))!!.read(data)
        assertEquals(JsonPrimitive("integer_candidate"), ref.item()["kind"])
        assertEquals(JsonPrimitive(7), ref.item()["address"])
    }

    @Test fun pagesBinaryLayoutsAndPreservesTypedReferencesEvenWhenRawTextExists() {
        val xml = BinaryXmlFixture.encodedManifest(layout = true)
        assertNull(parseBinaryManifest(xml))
        val name = "res/layout/main.xml"
        val entry = "entry" to JsonPrimitive(name)
        val malformed = "entry" to JsonPrimitive("res/layout/broken.xml")
        val resource = "resourceId" to JsonPrimitive("0x7f010000")
        val data = apk(name to xml, "res/layout/broken.xml" to byteArrayOf(1, 2))
        val first = parse(ApkTool.XML, "xml", entry, "limit" to JsonPrimitive(1))!!.read(data)
        assertEquals(JsonPrimitive("FrameLayout"), first.item()["name"])
        val child = parse(ApkTool.XML, "xml", entry, "offset" to first.getValue("nextOffset"),
            "expectedSha256" to first.getValue("sha256"))!!.read(data).item()
        assertEquals(JsonPrimitive(0), child["parent"])
        val attribute = child.getValue("attributes").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("@color/sky"), attribute["value"])
        assertEquals(resource.second, attribute["resourceId"])
        val nullXml = BinaryXmlFixture.encodedManifest(layout = true, referenceId = 0)
        val nullNode = parse(ApkTool.XML, "xml", entry)!!.read(apk(name to nullXml)).getValue("items").jsonArray.last().jsonObject
        val nullAttribute = nullNode.getValue("attributes").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive("@null"), nullAttribute["value"])
        assertFalse("resourceId" in nullAttribute)
        val refs = parse(ApkTool.RESOURCE_REF, "xml", resource, entry)!!.read(data)
        assertEquals(JsonPrimitive(true), refs["complete"])
        assertEquals(JsonPrimitive("xml_attribute"), refs.item()["kind"])
        assertEquals(child["index"], refs.item()["index"])
        val partial = parse(ApkTool.RESOURCE_REF, "xml", resource)!!.read(data)
        assertEquals(JsonPrimitive(false), partial["complete"])
        assertEquals(JsonPrimitive(2), partial["skipped"])
        assertThrows(ApkDecodeFailed::class.java) { parse(ApkTool.XML, "xml", malformed)!!.read(data) }
        assertThrows(ApkEntryMissing::class.java) { parse(ApkTool.XML, "xml", entry)!!.read(apk()) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun comparesBothSnapshotsAndChecksBothFingerprintsOnEveryPage() {
        val older = apk("assets/gone" to byteArrayOf(1), "res/a" to byteArrayOf(2))
        val newer = apk("assets/new" to byteArrayOf(1), "res/a" to byteArrayOf(3))
        val base = "basePath" to JsonPrimitive("~/workspace/old.apk")
        val options = arrayOf(base, "limit" to JsonPrimitive(1))
        fun ApkQuery.compare(old: ByteArray, new: ByteArray) = inspect(cache.root, { new.inputStream() }, {}, { old.inputStream() }) { null }
        val first = parse(ApkTool.DIFF, "resources", *options)!!.compare(older, newer)
        for (kind in listOf("added", "removed", "modified")) {
            assertEquals(JsonPrimitive(1), first.getValue("changes").jsonObject[kind])
        }
        assertEquals(JsonPrimitive("removed"), first.item()["change"])
        val second = parse(ApkTool.DIFF, "resources", *options, "offset" to first.getValue("nextOffset"),
            "expectedBaseSha256" to first.getValue("baseSha256"), "expectedSha256" to first.getValue("sha256"))!!
        assertEquals(JsonPrimitive("added"), second.compare(older, newer).item()["change"])
        assertThrows(ApkSourceChanged::class.java) { second.compare(newer, newer) }
        assertThrows(ApkSourceChanged::class.java) { second.compare(older, older) }
        val summary = parse(ApkTool.DIFF, "summary", base)!!.compare(older, newer)
        assertEquals(JsonPrimitive(false), summary.getValue("permissions").jsonObject["available"])
        assertEquals(JsonNull, summary["sameSignerSet"])
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun methodDiffFollowsSymbolReferencesAcrossPoolAndDexReordering() {
        fun dex(text: String, shifted: Boolean) = dexCode(
            insns = intArrayOf(0x001a, if (shifted) 7 else 6, 0x000e),
            extraStrings = if (shifted) listOf("extra", text) else listOf(text),
        ).bytes
        val base = apk("classes.dex" to dex("before", false))
        val request = parse(ApkTool.METHOD_DIFF, "changes", "basePath" to JsonPrimitive("~/workspace/old.apk"))!!
        fun compare(new: ByteArray) = request.inspect(cache.root, { new.inputStream() }, {}, { base.inputStream() }) { fail(); null }
        val moved = compare(apk("classes2.dex" to dex("before", true)))
        assertTrue(moved.getValue("items").jsonArray.isEmpty())
        assertEquals(JsonPrimitive(true), moved["complete"])
        val changed = compare(apk("classes2.dex" to dex("after", false))).item()
        assertEquals(JsonPrimitive("modified"), changed["change"])
        assertEquals(JsonPrimitive("classes.dex"), changed["baseDex"])
        assertEquals(JsonPrimitive("classes2.dex"), changed["dex"])
        val uncertain = compare(apk("classes.dex" to ByteArray(112)))
        assertEquals(JsonPrimitive(false), uncertain["complete"])
        assertEquals(JsonPrimitive("uncertain"), uncertain.item()["change"])
        assertEquals(JsonPrimitive(0), uncertain["removed"])
    }

    @Test fun methodDiffKeepsDuplicateDefinitionsUncertainAndCleansUpOnCancellation() {
        val definition = dexCode(insns = intArrayOf(0x000e)).bytes
        val base = apk("classes.dex" to definition)
        val duplicate = apk("classes.dex" to definition, "classes2.dex" to definition)
        val request = parse(ApkTool.METHOD_DIFF, "changes", "basePath" to JsonPrimitive("~/workspace/old.apk"))!!
        val result = request.inspect(cache.root, { duplicate.inputStream() }, {}, { base.inputStream() }) { null }
        assertEquals(JsonPrimitive(1), result.getValue("after").jsonObject["ambiguous"])
        assertEquals(JsonPrimitive("uncertain"), result.item()["change"])
        assertEquals(JsonPrimitive(0), result["removed"])
        assertEquals(JsonPrimitive(false), result["complete"])
        var readingNew = false
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            request.inspect(cache.root, { readingNew = true; duplicate.inputStream() }, {
                if (readingNew) throw java.util.concurrent.CancellationException()
            }, { base.inputStream() }) { null }
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun methodDiffSeparatesOverloadsAndPinsBothInputsOnLaterPages() {
        val old = apk("classes.dex" to dexCode(insns = intArrayOf(0x000e)).bytes)
        val new = apk("classes.dex" to dexCode(insns = intArrayOf(0x000e), parameterCount = 0).bytes)
        val args = arrayOf("basePath" to JsonPrimitive("~/workspace/old.apk"), "limit" to JsonPrimitive(1))
        fun ApkQuery.compare(oldBytes: ByteArray, newBytes: ByteArray) =
            inspect(cache.root, { newBytes.inputStream() }, {}, { oldBytes.inputStream() }) { null }
        val page = parse(ApkTool.METHOD_DIFF, "changes", *args)!!.compare(old, new)
        assertEquals(JsonPrimitive(1), page["added"])
        assertEquals(JsonPrimitive(1), page["removed"])
        assertEquals(JsonPrimitive("()V"), page.item()["descriptor"])
        val next = parse(ApkTool.METHOD_DIFF, "changes", *args, "offset" to page.getValue("nextOffset"),
            "expectedBaseSha256" to page.getValue("baseSha256"), "expectedSha256" to page.getValue("sha256"))!!
        assertEquals(JsonPrimitive("(I)V"), next.compare(old, new).item()["descriptor"])
        assertThrows(ApkSourceChanged::class.java) { next.compare(new, new) }
        assertThrows(ApkSourceChanged::class.java) { next.compare(old, old) }
        val missing = parse(ApkTool.METHOD_DIFF, "added", *args, "className" to JsonPrimitive("demo.Other"))!!
        assertTrue(missing.compare(old, new).getValue("items").jsonArray.isEmpty())
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun comparesVersionsPermissionsAndQualifiedComponents() {
        val android = "http://schemas.android.com/apk/res/android"
        fun report(version: String, permission: String, component: String): ApkReport {
            val xml = ApkBinaryManifest(listOf(
                ApkManifestElement(0, null, "manifest", listOf(ApkManifestAttribute(null, "package", "dev.demo"),
                    ApkManifestAttribute(android, "versionCode", version))),
                ApkManifestElement(1, null, "uses-permission", listOf(ApkManifestAttribute(android, "name", permission))),
                ApkManifestElement(1, null, "application", emptyList()),
                ApkManifestElement(2, null, "activity", listOf(ApkManifestAttribute(android, "name", component))),
            ), 0, 4)
            val archive = ApkArchive(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), xml)
            return ApkReport(version.repeat(64), 128, archive, listOf("f".repeat(64)))
        }
        val old = report("1", "android.permission.INTERNET", ".Home")
        val new = report("2", "android.permission.CAMERA", "Preview")
        fun diff(section: String) = new.diff(old, parse(ApkTool.DIFF, section,
            "basePath" to JsonPrimitive("~/workspace/old.apk"))!!, {})
        val summary = diff("summary")
        assertEquals(JsonPrimitive(2), summary.getValue("after").jsonObject["versionCode"])
        assertEquals(JsonPrimitive(true), summary["sameSignerSet"])
        assertEquals(JsonPrimitive("not_performed"), summary["signatureVerification"])
        for (section in listOf("permissions", "components")) {
            assertEquals(JsonPrimitive(1), summary.getValue(section).jsonObject["removed"])
            assertEquals(JsonPrimitive(1), summary.getValue(section).jsonObject["added"])
        }
        assertEquals(JsonPrimitive("activity dev.demo.Home"), diff("components").getValue("items").jsonArray.first().jsonObject["name"])
        assertEquals(JsonPrimitive("added"), diff("permissions").getValue("items").jsonArray.first().jsonObject["change"])
    }

    @Test fun distinguishesUnresolvedMetadataAndExternalReferences() {
        val data = apk("classes.dex" to ByteArray(112), "classes2.dex" to dexCode(referencedName = "other").bytes)
        val result = parse(ApkTool.DEX, "methods", "query" to JsonPrimitive("other"))!!.read(data)
        assertEquals(JsonPrimitive("referenced"), result.item()["definition"])
        assertEquals(JsonPrimitive(true), result["hasGaps"])
        assertEquals(JsonPrimitive(false), parse(ApkTool.INFO, "permissions")!!.read(data)["available"])
        assertEquals(JsonPrimitive(false), parse(ApkTool.RESOURCES, "resources")!!.read(data)["available"])
        assertThrows(InvalidDexPosition::class.java) {
            parse(ApkTool.DEX, "classes", "dex" to JsonPrimitive("classes3.dex"))!!.read(data)
        }
    }

    @Test fun readsOnlyDeclaredManifestNodesAndResolvesShortClassNames() {
        val ns = "http://schemas.android.com/apk/res/android"
        fun node(depth: Int, tag: String, vararg attrs: Pair<String, String>) = ApkManifestElement(depth, null, tag,
            attrs.map { (key, value) -> ApkManifestAttribute(ns.takeUnless { key == "package" }, key, value) })
        val manifest = ApkBinaryManifest(listOf(
            node(0, "manifest", "package" to "dev.demo", "versionCode" to "6", "versionCodeMajor" to "1"),
            node(1, "uses-sdk", "minSdkVersion" to "26", "targetSdkVersion" to "35"),
            node(1, "uses-permission", "name" to "android.permission.INTERNET"),
            node(1, "application"), node(2, "activity", "name" to ".Home"), node(2, "service", "name" to "Runner"),
            node(2, "receiver", "name" to "@0x7f020000"), node(1, "queries"), node(2, "provider", "name" to "Ignored"),
        ), 0, 0).declarations()!!
        assertEquals(4294967302L, manifest.versionCode)
        assertEquals(26, manifest.minSdk)
        assertEquals(35, manifest.targetSdk)
        assertEquals(listOf("android.permission.INTERNET"), manifest.permissions)
        assertEquals(listOf("dev.demo.Home", "dev.demo.Runner"), manifest.components.map { it.name })
        assertFalse(manifest.componentsComplete)
    }

    @Test fun hashesTheSameSnapshotAsTheSignerAndCleansOnEveryExit() {
        val data = apk()
        val query = parse(ApkTool.INFO, "summary")!!
        val result = query.inspect(cache.root, { data.inputStream() }, {}) { file ->
            assertArrayEquals(data, file.readBytes())
            listOf("a".repeat(64))
        }
        assertEquals(JsonPrimitive(MessageDigest.getInstance("SHA-256").digest(data).digestHex()), result["sha256"])
        assertEquals(JsonPrimitive("a".repeat(64)), result.getValue("certificateSha256").jsonArray.single())
        assertEquals(JsonPrimitive("not_performed"), result["signatureVerification"])
        assertThrows(InvalidApk::class.java) { query.read(byteArrayOf(1, 2, 3)) }
        assertThrows(CancellationException::class.java) {
            query.inspect(cache.root, { data.inputStream() }, { throw CancellationException() }) { null }
        }
        assertThrows(ApkLimitExceeded::class.java) {
            withApkSnapshot(cache.root, { data.inputStream() }, {}, maxBytes = 8) { _, _ -> fail() }
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
