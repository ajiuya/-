package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

class ApkHtmlReportTest {
    @get:Rule val cache = TemporaryFolder()
    private val query = ApkQuery.parse(ApkTool.REPORT, mapOf("path" to JsonPrimitive("~/workspace/private-path.apk")))!!
    private val namespace = "http://schemas.android.com/apk/res/android"

    private fun apk(vararg files: Pair<String, ByteArray>, manifest: ByteArray = BinaryXmlFixture.encodedManifest()): ByteArray {
        val stream = ByteArrayOutputStream()
        ZipOutputStream(stream).use { zip ->
            for ((path, bytes) in listOf("AndroidManifest.xml" to manifest) + files) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return stream.toByteArray()
    }

    private fun report(data: ByteArray, source: String = "private-source", checkpoint: () -> Unit = {}): JsonObject {
        var opened = 0
        val result = query.inspect(cache.root, { opened++; data.inputStream() }, checkpoint, indexSource = source) {
            error("Unexpected signer lookup")
        }
        assertEquals(1, opened)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(data).digestHex(), result.value("sha256"))
        assertTrue(result.toString().length <= 40_000)
        assertTrue(result.toString().toByteArray().size <= 64 * 1024)
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
        return result
    }

    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.gaps() = getValue("gaps").jsonArray.map { it.jsonPrimitive.content }
    private fun JsonObject.summary() = getValue("summary").jsonObject

    @Test fun createsSelfContainedDocumentFromOneSnapshotAndReusesOnlyMatchingIndexes() {
        val dex = DexCodeFixture.dexCode(insns = intArrayOf(0x001a, 6, 0x000e),
            extraStrings = listOf("literal-should-not-appear"), owner = "Lokhttp3/Example;").bytes
        val data = apk("classes.dex" to dex, "res/layout/main.xml" to BinaryXmlFixture.encodedManifest(true),
            "assets/mapping.txt" to "a.b.ClassName -> d:".toByteArray(),
            "META-INF/maven/example/sdk/pom.properties" to "version=1.2.3\nprivateField=ignoreMe".toByteArray())
        val first = report(data)
        val html = first.value("html")
        assertEquals("html", first.value("section"))
        assertTrue(html.startsWith("<!doctype html>"))
        assertTrue(html.endsWith("</body></html>"))
        assertTrue(html.contains("<title>Offline APK report</title>"))
        assertTrue(html.contains("Content-Security-Policy"))
        assertTrue(html.contains("default-src 'none'"))
        assertTrue(html.contains("base-uri 'none'"))
        assertTrue(html.contains("form-action 'none'"))
        for (heading in listOf("Package", "Components", "Size", "Code", "Resources", "Dependency hints", "Gaps and limitations")) {
            assertTrue(heading, "<h2>$heading</h2>" in html)
        }
        assertTrue("<table>" in html && "<th>" in html && "<td>" in html)
        for (unsafe in listOf("<script", "<a ", "<link", "<form", "<style", "<img", "<iframe", "href=", "src=", "http:", "https:")) {
            assertFalse(unsafe, html.contains(unsafe, true))
        }
        assertEquals("com.example.app", first.summary().value("packageName"))
        assertEquals("1", first.summary().value("dexScanned"))
        assertEquals("1", first.summary().value("classesInReadableHeaders"))
        assertEquals("1", first.summary().value("resources"))
        assertEquals("1", first.summary().value("assets"))
        assertEquals("5", first.summary().value("files"))
        val hints = first.summary().getValue("dependencies").jsonArray.map { it.jsonObject.value("sdk") }
        assertTrue("OkHttp" in hints)
        assertTrue("example:sdk" in hints)
        assertTrue("1.2.3" in html)
        for (hidden in listOf("literal-should-not-appear", "private-path", "private-source", "mapping.txt", "ClassName", "ignoreMe", "pom.properties")) {
            assertFalse(hidden, hidden in first.toString())
        }
        assertEquals("0", first.value("indexHits"))
        assertEquals("1", report(data).value("indexHits"))
        assertEquals("0", report(data, source = "other").value("indexHits"))
    }

    @Test fun escapesEveryTextContextAndKeepsUntrustedNamesOutOfSummary() {
        val file = cache.newFile().apply { writeBytes(apk("META-INF/<img>.version" to "2.0".toByteArray())) }
        val archive = inspectApkArchive(file, indexClasses = false)
        fun attr(name: String, value: String) = ApkManifestAttribute(namespace, name, value)
        val manifest = ApkBinaryManifest(listOf(
            ApkManifestElement(0, null, "manifest", listOf(ApkManifestAttribute(null, "package", "com.example.demo"),
                attr("versionName", "<script>alert(1)</script>"), attr("versionCode", "42"))),
            ApkManifestElement(1, null, "uses-sdk", listOf(attr("minSdkVersion", "24"), attr("targetSdkVersion", "34"))),
            ApkManifestElement(1, null, "application", emptyList()),
            ApkManifestElement(2, null, "activity", listOf(attr("name", ".Main"))),
            ApkManifestElement(2, null, "service", listOf(attr("name", ".api_key_test"))),
            ApkManifestElement(2, null, "meta-data", listOf(attr("value", "never-copy-this"))),
        ), 0, 0)
        val table = ApkResourceTable(1, listOf(ApkResource(42, "demo:string/value", "private-resource", 9)))
        val report = ApkReport("d".repeat(64), file.length(), archive.copy(binaryManifest = manifest, resourceTable = table), null)
        val result = report.localizedHtmlReport(file, query, "", labels = {
            when (it) {
                ApkReportLabel.LANG -> "en\" onclick=\"alert(2)"
                ApkReportLabel.TITLE -> "A&B <C> \"D\" 'E'"
                else -> it.english
            }
        }) {}
        val html = result.value("html")
        assertTrue("<html lang=\"en\">" in html)
        assertTrue("A&amp;B &lt;C&gt; &quot;D&quot; &#39;E&#39;" in html)
        assertTrue("metadata_omitted" in result.gaps())
        assertEquals("false", result.value("complete"))
        assertEquals(JsonNull, result.summary()["versionName"])
        assertEquals("42", result.summary().value("versionCode"))
        assertEquals("24", result.summary().value("minSdk"))
        assertEquals("34", result.summary().value("targetSdk"))
        assertEquals("2", result.summary().value("components"))
        assertEquals("1", result.summary().value("resourceIds"))
        assertEquals("9", result.summary().value("configurations"))
        assertTrue("com.example.demo.Main" in html)
        for (hidden in listOf("onclick", "<script", "api_key_test", "<img", "never-copy-this", "private-resource")) {
            assertFalse(hidden, hidden in result.toString())
        }
        val ordinary = report.htmlReport(file, query, "") {}
        assertEquals(ordinary.summary(), result.summary())
        assertEquals(ordinary.gaps(), result.gaps())
        assertThrows(CancellationException::class.java) { report.htmlReport(file, query, "") { throw CancellationException() } }
    }

    @Test fun reportsGapsForUnavailableTablesDexAndSkippedMetadataWithoutLeakingPaths() {
        val data = apk("classes.dex" to ByteArray(112), "resources.arsc" to ByteArray(16),
            "META-INF/private-name.version" to ByteArray(8193), manifest = ByteArray(8))
        val result = report(data)
        assertTrue(result.gaps().containsAll(listOf("manifest_unavailable", "resource_table_unavailable", "partial_index", "partial_dependencies")))
        assertEquals("false", result.value("complete"))
        assertEquals("true", result.value("budgetReached"))
        assertTrue(result.value("skipped").toInt() >= 2)
        assertEquals(JsonNull, result.summary()["resourceIds"])
        assertFalse("private-name" in result.toString())
        assertTrue(ApkReportLabel.DEPENDENCY_GAP.english in result.value("html"))
    }

    @Test fun capsDependencyRowsAndPropagatesCancellationDuringMetadataRead() {
        val data = apk(*Array(128) { "META-INF/artifact-$it.version" to "5.6".toByteArray() })
        val result = report(data)
        assertEquals(20, result.summary().getValue("dependencies").jsonArray.size)
        assertTrue("dependency_limit" in result.gaps())
        assertEquals("false", result.value("complete"))
        var steps = 0
        assertThrows(CancellationException::class.java) { report(data) { if (++steps == 200) throw CancellationException() } }
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }
}
