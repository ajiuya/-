package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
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
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkBundleTest {
    @get:Rule val cache = TemporaryFolder()
    private val dist = "http://schemas.android.com/apk/distribution"
    private val path = mapOf("path" to JsonPrimitive("~/workspace/sample.aab"))
    private val baseEntry = "base/manifest/AndroidManifest.xml"

    private fun message(vararg fields: Pair<Int, Any>) = ByteArrayOutputStream().apply {
        fun varint(value: Int) {
            var n = value
            while (n >= 128) { write((n and 127) or 128); n = n ushr 7 }
            write(n)
        }
        for ((index, value) in fields) {
            if (value is Int) {
                varint(index * 8)
                varint(value)
            } else {
                val data = if (value is String) value.toByteArray() else value as ByteArray
                varint(index * 8 + 2)
                varint(data.size)
                write(data)
            }
        }
    }.toByteArray()

    private fun attr(name: String, value: String, ns: String = dist) = message(1 to ns, 2 to name, 3 to value)

    private fun node(name: String, vararg children: ByteArray, attrs: List<ByteArray> = emptyList(), ns: String = dist): ByteArray {
        val element = message(2 to ns, 3 to name, *attrs.map { 4 to it }.toTypedArray(), *children.map { 5 to it }.toTypedArray())
        return message(1 to element, 3 to message(1 to 1))
    }

    private fun manifest(vararg children: ByteArray) = node("manifest", *children, ns = "",
        attrs = listOf(attr("package", "app.sample", ""), attr("versionCode", "1", ANDROID_NAMESPACE)))

    private fun table(): ByteArray {
        val text = message(4 to message(2 to message(1 to "app name")))
        val value = message(2 to text)
        val first = message(2 to "title", 6 to value, 1 to message(), 6 to message(1 to message(3 to "zh"), 2 to text))
        val second = message(2 to "unassigned", 6 to value)
        val type = message(3 to first, 1 to message(1 to 1), 2 to "string", 3 to second)
        return message(2 to message(1 to message(1 to 127), 3 to type, 2 to "app.sample"))
    }

    private fun bundle(vararg entries: Pair<String, ByteArray>, config: ByteArray = message(1 to message(2 to "1.17.2"))): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, data) in listOf("BundleConfig.pb" to config) + entries) {
                zip.putNextEntry(ZipEntry(name).apply { time = 0 })
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val sample by lazy {
        val min = node("min-sdk", attrs = listOf(attr("value", "30")))
        val countries = node("user-countries", node("country", attrs = listOf(attr("code", "JP"))))
        val install = node("install-time", node("conditions", min, countries))
        val feature = manifest(node("module", node("delivery", install), node("fusing", attrs = listOf(attr("include", "false")))),
            node("uses-split", attrs = listOf(attr("name", "camera", ANDROID_NAMESPACE)), ns = ""))
        val camera = manifest(node("module", node("delivery", node("on-demand")), attrs = listOf(attr("instant", "true"))))
        val pack = manifest(node("module", node("delivery", node("fast-follow")), attrs = listOf(attr("type", "asset-pack"))))
        bundle("camera/manifest/AndroidManifest.xml" to camera, baseEntry to manifest(),
            "theme/manifest/AndroidManifest.xml" to feature, "pack/manifest/AndroidManifest.xml" to pack,
            "base/resources.pb" to table(), "base/res/layout/main.xml" to node("TextView", ns = ""),
            "pack/assets/title.bin" to byteArrayOf(1), "base/dex/classes.dex" to byteArrayOf(1, 2, 3),
            "META-INF/MANIFEST.MF" to ByteArray(0), "BUNDLE-METADATA/tools/ignored.pb" to ByteArray(0))
    }

    private fun inspect(
        section: String, bytes: ByteArray = sample, options: Map<String, JsonElement> = emptyMap(), checkpoint: () -> Unit = {},
    ): JsonObject = ApkQuery.parse(ApkTool.BUNDLE, path + ("section" to JsonPrimitive(section)) + options)!!
        .inspect(cache.root, { bytes.inputStream() }, checkpoint) { null }

    @Test fun readsDistributionNamespaceAndConditionalDeliveryWithoutDecodingDex() {
        val result = inspect("modules")
        assertEquals(result.toString(), "true", result.value("complete"))
        val modules = result.rows().associateBy { it.value("module") }
        assertEquals(setOf("base", "camera", "pack", "theme"), modules.keys)
        val base = modules.getValue("base")
        assertEquals("install-time", base.value("delivery"))
        assertEquals("1", base.value("dexFiles"))
        assertEquals("0", result.value("dexScanned"))
        assertEquals("1", base.value("resourceFiles"))
        assertEquals("on-demand", modules.getValue("camera").value("delivery"))
        assertEquals("true", modules.getValue("camera").value("instant"))
        assertEquals("fast-follow", modules.getValue("pack").value("delivery"))
        assertEquals("asset-pack", modules.getValue("pack").value("moduleType"))
        val theme = inspect("delivery", options = mapOf("query" to JsonPrimitive("min-sdk"))).rows().single()
        assertEquals("theme", theme.value("module"))
        assertEquals("false", theme.value("fusing"))
        assertEquals("true", theme.value("conditional"))
        assertEquals(JsonPrimitive("camera"), theme.getValue("dependencies").jsonArray.single())
        assertEquals("30", theme.getValue("conditions").jsonArray.first().jsonObject.value("value"))
        assertEquals(JsonPrimitive("JP"), theme.getValue("conditions").jsonArray.last().jsonObject.getValue("targets").jsonArray.single())
    }

    @Test fun decodesNamedResourcesIdsZeroEntryMissingIdsAndPagesAssetsAndFiles() {
        val all = inspect("resources")
        assertEquals(listOf("resource", "resource", "resource_file", "asset"), all.rows().map { it.value("kind") })
        val title = all.rows().first()
        assertEquals("app.sample:string/title", title.value("name"))
        assertEquals("0x7f010000", title.value("resourceId"))
        assertEquals("2", title.value("configurations"))
        assertEquals(JsonNull, all.rows()[1]["resourceId"])
        val first = inspect("resources", options = mapOf("limit" to JsonPrimitive(2)))
        val more = inspect("resources", options = mapOf("expectedSha256" to first.getValue("sha256"),
            "expectedSetSha256" to first.getValue("setSha256"), "offset" to first.getValue("nextOffset")))
        assertEquals(all.rows(), first.rows() + more.rows())
        val filtered = inspect("resources", options = mapOf("query" to JsonPrimitive("title")))
        assertEquals(listOf("base", "pack"), filtered.rows().map { it.value("module") })
    }

    @Test fun supportsCompiledLegacyFlagsAndIgnoresSpoofedNamespaces() {
        val legacy = message(1 to dist, 2 to "onDemand", 6 to message(7 to message(8 to 1)))
        val bytes = bundle(baseEntry to manifest(), "other/manifest/AndroidManifest.xml" to manifest(node("module", attrs = listOf(legacy))),
            "fake/manifest/AndroidManifest.xml" to manifest(node("module", node("delivery", node("on-demand")), ns = "other")))
        val result = inspect("delivery", bytes)
        val modules = result.rows().associateBy { it.value("module") }
        assertEquals("on-demand", modules.getValue("other").value("delivery"))
        assertEquals("unknown", modules.getValue("fake").value("delivery"))
        assertEquals("false", result.value("complete"))
    }

    @Test fun boundsMalformedAndOversizedMetadataRejectsUnsafePathsAndPropagatesCancellation() {
        val bytes = bundle(baseEntry to byteArrayOf(10, 100), "base/resources.pb" to byteArrayOf(18, 1, 0),
            "base/res/drawable/icon.png" to byteArrayOf(1))
        val result = inspect("resources", bytes)
        assertEquals("2", result.value("skipped"))
        assertEquals("false", result.value("complete"))
        assertEquals("resource_file", result.rows().single().value("kind"))
        val large = inspect("modules", bundle(baseEntry to ByteArray(XML_ENTRY_LIMIT.toInt() + 1)))
        assertEquals("true", large.value("budgetReached"))
        assertEquals(JsonNull, large.rows().single()["delivery"])
        val nested = (1..35).fold(node("application", ns = "")) { child, _ -> node("nested", child, ns = "") }
        assertEquals("true", inspect("delivery", bundle(baseEntry to manifest(nested))).value("budgetReached"))
        assertThrows(InvalidApk::class.java) { inspect("modules", bundle(baseEntry to manifest(), "base/res/../file" to ByteArray(1))) }
        assertThrows(InvalidApk::class.java) { inspect("modules", bundle("wrong/manifest/AndroidManifest.xml" to manifest())) }
        var calls = 0
        assertThrows(CancellationException::class.java) { inspect("modules") { if (++calls == 30) throw CancellationException() } }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
