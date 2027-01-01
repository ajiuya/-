package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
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

class ApkAssetPreviewTest {
    @get:Rule val cache = TemporaryFolder()
    private val layout = "res/layout/main.xml"
    private val image = "assets/photo.png"
    private val png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=")

    private fun apk(vararg files: Pair<String, ByteArray>): ByteArray {
        val data = ByteArrayOutputStream()
        ZipOutputStream(data).use { zip ->
            for ((name, bytes) in listOf("AndroidManifest.xml" to BinaryXmlFixture.encodedManifest()) + files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return data.toByteArray()
    }

    private fun query(entry: String, section: String? = null, offset: Int = 0, limit: Int = 20, hash: String? = null) =
        ApkQuery.parse(ApkTool.ASSET_PREVIEW, buildMap {
            put("path", JsonPrimitive("~/workspace/app.apk"))
            put("entry", JsonPrimitive(entry))
            if (section != null) put("section", JsonPrimitive(section))
            if (hash != null) put("expectedSha256", JsonPrimitive(hash))
            put("offset", JsonPrimitive(offset))
            put("limit", JsonPrimitive(limit))
        })

    private fun preview(bytes: ByteArray, request: ApkQuery, checkpoint: () -> Unit = {}) =
        request.inspect(cache.root, { bytes.inputStream() }, checkpoint) { error("Unexpected signer lookup") }

    private fun JsonObject.rows(key: String = "items") = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content

    @Test fun acceptsOnlyExactSafeResourcePathsAndPinnedPagination() {
        assertNull(ApkQuery.parse(ApkTool.ASSET_PREVIEW, mapOf("path" to JsonPrimitive("~/workspace/app.apk"))))
        for (bad in listOf("/res/test.png", "assets/../test.png", "assets//a", "res/.", "assets/", "assets/https:example", "classes.dex", "AndroidManifest.xml")) {
            assertNull(bad, query(bad))
        }
        assertNull(query(image, offset = 1))
        assertEquals("preview", query(image)!!.section)
        assertThrows(ApkEntryMissing::class.java) { preview(apk(image to png), query("assets/Photo.png")!!) }
    }

    @Test fun readsStaticPngStructureWithoutDecodingOrReturningOriginalBytes() {
        val result = preview(apk(image to png), query(image, "structure")!!)
        assertEquals("bitmap", result.value("kind"))
        assertEquals("png", result.value("format"))
        assertEquals("1", result.value("width"))
        assertEquals("1", result.value("height"))
        assertEquals("true", result.value("complete"))
        assertFalse("thumbnailPng" in result)
        assertFalse("iVBOR" in result.toString())
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun readsWebpDimensionsAndRejectsConflictingExtendedCanvas() {
        val path = "res/drawable/icon.webp"
        val webp = Base64.getDecoder().decode("UklGRiIAAABXRUJQVlA4IBYAAAAwAQCdASoBAAEADsD+JaQAA3AAAAAA")
        val result = preview(apk(path to webp), query(path, "structure")!!)
        assertEquals("webp", result.value("format"))
        assertEquals("1", result.value("width"))
        assertEquals("1", result.value("height"))
        val extended = webp.copyOf(12) + "VP8X".toByteArray() + byteArrayOf(10, 0, 0, 0) + ByteArray(10) + webp.copyOfRange(12, webp.size)
        extended[4] = (extended.size - 8).toByte()
        extended[24] = 1
        assertThrows(ApkDecodeFailed::class.java) { preview(apk(path to extended), query(path)!!) }
        extended[24] = 0
        extended[20] = 2
        assertThrows(ApkDecodeFailed::class.java) { preview(apk(path to extended), query(path)!!) }
    }

    @Test fun rejectsWrongFormatTruncationBadCrcAndExcessiveDimensionsBeforeDecode() {
        for (bad in listOf("<svg/>".toByteArray(), png.copyOf(25), png.copyOf().apply { this[40] = 0 })) {
            assertThrows(ApkDecodeFailed::class.java) { preview(apk(image to bad), query(image)!!) }
        }
        val huge = png.copyOf().apply { ByteBuffer.wrap(this).putInt(16, 4096).putInt(20, 4096) }
        assertThrows(ApkLimitExceeded::class.java) { preview(apk(image to huge), query(image)!!) }
        assertThrows(ApkLimitExceeded::class.java) { preview(apk(image to ByteArray(4 * 1024 * 1024 + 1)), query(image)!!) }
        assertThrows(ApkDecodeFailed::class.java) { preview(apk("res/raw/x.jpg" to png), query("res/raw/x.jpg")!!) }
        assertThrows(ApkDecodeFailed::class.java) { preview(apk("assets/x.webp" to png), query("assets/x.webp")!!) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun pagesBinaryLayoutsWithQualifierHintsAndBindsHashToSnapshot() {
        val xml = BinaryXmlFixture.encodedManifest(layout = true)
        val alternate = "res/layout-zh-rCN-land-night/main.xml"
        val data = apk(layout to xml, alternate to xml, "res/layout/other.xml" to xml)
        val first = preview(data, query(layout, limit = 1)!!)
        assertEquals("layout", first.value("kind"))
        assertEquals("axml", first.value("format"))
        assertEquals("FrameLayout", first.rows().single().value("name"))
        assertEquals("16dp", first.rows().single().getValue("attributes").jsonObject.value("padding"))
        assertEquals("1", first.value("nextOffset"))
        assertEquals("false", first.value("complete"))
        assertEquals("directory_hint", first.value("configurationSource"))
        assertEquals("2", first.value("configurationCount"))
        val next = query(layout, offset = 1, limit = 1, hash = first.value("sha256"))!!
        val second = preview(data, next)
        assertEquals("TextView", second.rows().single().value("name"))
        assertEquals("0", second.rows().single().value("parent"))
        assertEquals("@0x7f010000", second.rows().single().getValue("attributes").jsonObject.value("color"))
        assertEquals(JsonNull, second["nextOffset"])
        val row = second.rows("configurations").single()
        assertEquals(alternate, row.value("entry"))
        assertEquals("zh-CN", row.value("locale"))
        assertEquals("landscape", row.value("orientation"))
        assertEquals("dark", row.value("theme"))
        assertThrows(ApkSourceChanged::class.java) { preview(apk(layout to xml), next) }
    }

    @Test fun recognizesShortenedLayoutsOnlyFromAnExactFileResourceMatchAcrossPages() {
        val path = "res/P4.xml"
        val table = TracingFixture.resources("layout", listOf("main"), TracingFixture.Variant(path))
        for (root in listOf("Button", "TextView", "merge")) {
            val children = if (root == "merge") listOf(TracingFixture.Node("Button")) else emptyList()
            val xml = TracingFixture.xml(TracingFixture.Node(root, children = children))
            val data = apk("resources.arsc" to table, path to xml, "res/P5.xml" to xml)
            val result = preview(data, query(path, limit = 1)!!)
            assertEquals("resource_table", result.value("configurationSource"))
            assertEquals("layout", result.value("kind"))
            assertEquals("axml", result.value("format"))
            assertEquals(root, result.value("root"))
            assertEquals("xml", preview(data, query("res/P5.xml")!!).value("kind"))
            if (children.isNotEmpty()) {
                val next = preview(data, query(path, offset = 1, limit = 1, hash = result.value("sha256"))!!)
                assertTrue(next.rows("configurations").isEmpty())
                assertEquals("layout", next.value("kind"))
                assertEquals("Button", next.rows().single().value("name"))
            }
        }
        val nonLayout = TracingFixture.resources("xml", listOf("main"), TracingFixture.Variant(path))
        val data = apk("resources.arsc" to nonLayout, path to "<FakeLayout/>".toByteArray())
        assertEquals("xml", preview(data, query(path, "structure")!!).value("kind"))
    }

    @Test fun usesCompiledConfigurationsEvenWhenPathsAreShortenedAndNeverShowsLiteralValues() {
        val data = apk(layout to BinaryXmlFixture.encodedManifest(true), "res/a.xml" to ByteArray(0))
        val file = cache.newFile().apply { writeBytes(data) }
        val archive = inspectApkArchive(file, indexClasses = false)
        fun config(locale: String, orientation: Byte, theme: Byte) = ResourceConfig(locale, 480, 26,
            ByteArray(32).apply { this[12] = orientation; this[29] = theme }.digestHex())
        val first = config("en", 1, 0x10)
        val second = config("fr", 2, 0x20)
        val id = 0x7f010000L
        val table = ApkResourceTable(1, listOf(ApkResource(id, "test:layout/main", layout, 3)), mapOf(id to listOf(
            ResourceValue(first, 3, layout), ResourceValue(second, 3, "res/a.xml"), ResourceValue(second, 3, "not-file-text"),
        )))
        val report = ApkReport("b".repeat(64), file.length(), archive.copy(resourceTable = table), null)
        val result = report.assetPreview(file, query(layout)!!) {}
        val rows = result.rows("configurations")
        assertEquals("resource_table", result.value("configurationSource"))
        assertEquals(listOf("en", "fr"), rows.map { it.value("locale") })
        assertEquals(listOf("portrait", "landscape"), rows.map { it.value("orientation") })
        assertEquals(listOf("light", "dark"), rows.map { it.value("theme") })
        assertEquals("480", rows.last().value("density"))
        assertEquals("26", rows.last().value("sdk"))
        assertEquals("false", result.value("complete"))
        assertFalse("not-file-text" in result.toString())
        assertThrows(CancellationException::class.java) { report.assetPreview(file, query(layout)!!) { throw CancellationException() } }
    }

    @Test fun describesVectorsAndFontFamiliesWithoutInterpretingTextOrResolvingReferences() {
        val vector = "res/drawable/shape.xml"
        val bytes = "<vector width='24dp' viewportHeight='16'><path fillColor='#abcdef' pathData='M0 1Z'/></vector>".toByteArray()
        val result = preview(apk(vector to bytes), query(vector)!!)
        assertEquals("vector", result.value("kind"))
        assertEquals("1", result.value("pathCount"))
        assertEquals("5", result.rows().last().value("pathDataLength"))
        assertEquals("#abcdef", result.rows().last().getValue("attributes").jsonObject.value("fillColor"))
        assertFalse("M0 1Z" in result.toString())
        val font = "res/font/family.xml"
        val xml = "<font-family><font font='@font/sample' fontWeight='500' fontProviderAuthority='privateText'/></font-family>".toByteArray()
        val family = preview(apk(font to xml), query(font)!!)
        assertEquals("font", family.value("kind"))
        assertFalse("privateText" in family.toString())
        assertFalse("thumbnailPng" in family)
        val unsafe = "<!DOCTYPE vector [<!ENTITY text 'ignored'>]><vector>&text;</vector>".toByteArray()
        assertThrows(ApkDecodeFailed::class.java) { preview(apk(vector to unsafe), query(vector)!!) }
    }

    @Test fun validatesFontTableBoundsAndReadsMetricsWithoutLoadingTheFont() {
        val font = "assets/test.ttf"
        val bytes = ByteBuffer.allocate(72).apply {
            putInt(0x00010000).putShort(2)
            position(12)
            put("head".toByteArray()).putInt(0).putInt(44).putInt(20)
            put("maxp".toByteArray()).putInt(0).putInt(64).putInt(6)
            putShort(62, 2048).putShort(68, 145)
        }.array()
        val result = preview(apk(font to bytes), query(font)!!)
        assertEquals("ttf", result.value("format"))
        assertEquals("2048", result.value("unitsPerEm"))
        assertEquals("145", result.value("glyphCount"))
        assertEquals(listOf("head", "maxp"), result.rows().map { it.value("tag") })
        ByteBuffer.wrap(bytes).putInt(36, Int.MAX_VALUE)
        assertThrows(ApkDecodeFailed::class.java) { preview(apk(font to bytes), query(font)!!) }
    }

    @Test fun keepsLargePagesWithinBothSerializedBudgetsAndPropagatesCancellation() {
        val path = "assets/list.xml"
        val attrs = (0..9).joinToString(" ") { "a${it}${"b".repeat(92)}='@id/${"x".repeat(42)}'" }
        val xml = "<LinearLayout>${"<View $attrs/>".repeat(30)}</LinearLayout>".toByteArray()
        val data = apk(path to xml)
        val result = preview(data, query(path)!!)
        assertTrue(result.toString().length <= 40_000)
        assertTrue(result.toString().toByteArray().size <= 64 * 1024)
        assertEquals(result.rows().size.toString(), result.value("nextOffset"))
        var steps = 0
        assertThrows(CancellationException::class.java) {
            preview(data, query(path)!!) { if (++steps > 20) throw CancellationException() }
        }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
