package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.resources
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkResourceResolveTest {
    @get:Rule val cache = TemporaryFolder()
    private val tool = ApkTool.RESOURCE_RESOLVE
    private val name = "query" to "@string/title"
    private val id = "resourceId" to "0x7f010000"

    private fun sample(vararg variants: Variant, configure: ByteBuffer.(Int, Int) -> Unit = { _, _ -> }): ByteArray {
        val data = resources("string", listOf("title", "alias"), *variants)
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var pos = 12 + buffer.getInt(16) + 288
        repeat(3) { pos += buffer.getInt(pos + 4) }
        for (i in variants.indices) {
            assertEquals(0x201, buffer.getShort(pos).toInt())
            buffer.configure(i, pos + 20)
            pos += buffer.getInt(pos + 4)
        }
        return apk("resources.arsc" to data)
    }

    private fun resolve(bytes: ByteArray, vararg options: Pair<String, Any>) = inspect(cache.root, tool, bytes, *options)

    @Test fun matchesLocaleBeforeScreenQualifiersAndFollowsAliasesWithSameDevice() {
        val bytes = sample(Variant("default", 0x7f010000), Variant("portrait", orientation = 1, language = "zh"),
            Variant("wide", orientation = 2, language = "zh"), Variant("night", night = 0x20, language = "zh"),
            Variant("day", orientation = 2, night = 0x10, language = "zh"),
            Variant("traditional", language = "zh", script = "Hant"), Variant("exact", language = "zh", region = "CN"))
        val row = resolve(bytes, name, "locale" to "zh-CN", "orientation" to "land", "night" to JsonPrimitive(false)).rows().single()
        assertEquals("exact", row.value("value"))
        assertEquals("zh-CN", row.value("locale"))
        assertEquals("default", resolve(bytes, id, "locale" to "fr").rows().single().value("value"))
        val alias = resolve(bytes, "query" to "R.string.alias", "locale" to "zh-Hans", "orientation" to "land",
            "night" to JsonPrimitive(false)).rows().single()
        assertEquals("@0x7f010000", alias.value("value"))
        assertEquals("day", alias.value("resolvedValue"))
        assertEquals("0x7f010000", alias.value("targetId"))
    }

    @Test fun prefersLargestCompatibleWidthThenDensityThenSdkIncludingAnyDpi() {
        val bytes = sample(Variant("default"), Variant("tablet"), Variant("exact"), Variant("new"), Variant("any")) { i, at ->
            putShort(at + 30, listOf(0, 600, 600, 600, 600)[i].toShort())
            putShort(at + 14, listOf(320, 480, 320, 320, 0xfffe)[i].toShort())
            putShort(at + 24, listOf(0, 0, 21, 28, 33)[i].toShort())
        }
        fun value(width: Int, sdk: Int, density: Int) = resolve(bytes, id, "smallestWidthDp" to width, "density" to density,
            "sdk" to sdk).rows().single().value("value")
        assertEquals("default", value(599, 33, 480))
        assertEquals("tablet", value(700, 20, 320))
        assertEquals("exact", value(600, 27, 320))
        assertEquals("new", value(700, 28, 320))
        assertEquals("tablet", value(700, 32, 420))
        assertEquals("any", value(700, 33, 320))
    }

    @Test fun recordsUnknownQualifiersMissingInputsTiesAndCyclesInsteadOfCertainty() {
        val bytes = sample(Variant("first"), Variant("second"), Variant("other", orientation = 2), Variant("mcc")) { i, at ->
            if (i == 3) putShort(at + 4, 460)
        }
        val result = resolve(bytes, name)
        val row = result.rows().single()
        assertEquals("false", result.value("complete"))
        assertEquals("true", row.value("uncertain"))
        assertEquals("first", row.value("value"))
        assertEquals("2", row.value("bestMatchCount"))
        for (why in listOf("orientation_unspecified", "unsupported_qualifiers", "tied_configurations")) {
            assertTrue(row.getValue("uncertainty").toString().contains(why))
        }
        val loop = resolve(sample(Variant(0x7f010001, 0x7f010000)), id).rows().single()
        assertTrue(loop.getValue("uncertainty").toString().contains("reference_cycle"))
        assertNull(loop["resolvedValue"])
        val none = resolve(sample(Variant("land", orientation = 2)), id, "orientation" to "port")
        assertTrue(none.rows().isEmpty())
        assertEquals("false", none.value("complete"))
        assertTrue(none.getValue("gaps").toString().contains("no_matching_configuration"))
    }

    @Test fun rejectsMalformedTablesAndAmbiguousRequests() {
        val path = mapOf("path" to JsonPrimitive("~/workspace/app.apk"))
        assertNull(ApkQuery.parse(tool, path))
        assertNull(ApkQuery.parse(tool, path + ("query" to JsonPrimitive("title")) + ("resourceId" to JsonPrimitive("0x7f010000"))))
        assertThrows(ApkDecodeFailed::class.java) { resolve(apk("resources.arsc" to ByteArray(15)), name) }
        assertThrows(ApkEntryMissing::class.java) { resolve(apk(), id) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
