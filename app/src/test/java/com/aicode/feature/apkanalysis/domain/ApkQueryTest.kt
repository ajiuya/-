package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.DexCodeFixture.dexCode
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction10x
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

    @Test fun separatesToolSectionsAndBoundsArguments() {
        val owner = "className" to JsonPrimitive("demo.Home")
        val entry = "dex" to JsonPrimitive("classes.dex")
        val resource = "resourceId" to JsonPrimitive("0x7f010000")
        val base = "basePath" to JsonPrimitive("~/workspace/old.apk")
        for (tool in ApkTool.entries) {
            val args = when (tool) {
                ApkTool.DECOMPILE, ApkTool.SMALI -> path + owner + entry
                ApkTool.XREF -> path + owner
                ApkTool.RESOURCE_REF -> path + resource
                ApkTool.DIFF, ApkTool.METHOD_DIFF -> path + base
                else -> path
            }
            assertEquals(tool.sections.first(), ApkQuery.parse(tool, args)?.section)
            if (args != path) assertNull(ApkQuery.parse(tool, path))
            for (section in ApkTool.entries.flatMap { it.sections }.toSet() - tool.sections) {
                assertNull(ApkQuery.parse(tool, args + ("section" to JsonPrimitive(section))))
            }
            for (bad in listOf("demo.apk", "/tmp/test.apk", "~/workspace/../app.apk", "~/workspace2/app.apk",
                "~/workspace//app.apk", "~/workspace/a\\b.apk", "~/workspace/a\n.apk", "~/workspace/demo.apks")) {
                assertNull(bad, ApkQuery.parse(tool, args + ("path" to JsonPrimitive(bad))))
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
        assertNull(parse(ApkTool.DEX, "methods", "query" to JsonPrimitive("  ")))
        assertNull(parse(ApkTool.DEX, "classes", "dex" to JsonPrimitive("classes01.dex")))
        assertNull(parse(ApkTool.INFO, "manifest", "offset" to JsonPrimitive(1)))
        assertNull(parse(ApkTool.RESOURCES, "files", "expectedSha256" to JsonPrimitive("g".repeat(64))))
        assertNull(parse(ApkTool.INFO, "summary", "extra" to JsonPrimitive(true)))
        val selection = arrayOf("dex" to JsonPrimitive("classes.dex"), "methodIndex" to JsonPrimitive(1))
        assertNull(parse(ApkTool.DEX, "instructions", *selection))
        assertNotNull(parse(ApkTool.DEX, "instructions", *selection, "expectedSha256" to hash))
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
