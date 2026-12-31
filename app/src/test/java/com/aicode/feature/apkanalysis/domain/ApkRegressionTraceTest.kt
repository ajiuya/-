package com.aicode.feature.apkanalysis.domain

import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkRegressionTraceTest {
    @get:Rule val cache = TemporaryFolder()

    private fun dex(value: String = "secret_literal", moved: Boolean = false, parameters: Int = 1) = DexCodeFixture.dexCode(
        owner = "Ldemo/Screen;", targetName = "show", parameterCount = parameters,
        insns = intArrayOf(0x001a, if (moved) 7 else 6, 14),
        extraStrings = if (moved) listOf("secret_padding", value) else listOf(value),
    ).bytes

    private fun apk(vararg files: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(8))
            for ((i, bytes) in files.withIndex()) {
                zip.putNextEntry(ZipEntry(if (i == 0) "classes.dex" else "classes${i + 1}.dex"))
                zip.write(bytes)
            }
        }
        return output.toByteArray()
    }

    private val trace = "java.lang.Exception: secret_message\n at module@2/demo.Screen.show(secret_file.kt:22)"
    private fun JsonObject.rows() = getValue("items").jsonArray.map { it.jsonObject }
    private fun compare(old: ByteArray, new: ByteArray, stack: String = trace, next: JsonObject? = null): JsonObject {
        val request = requireNotNull(ApkQuery.parse(ApkTool.REGRESSION_TRACE, buildJsonObject {
            put("path", "~/workspace/new.apk")
            put("basePath", "~/workspace/old.apk")
            put("stackTrace", stack)
            put("limit", 1)
            if (next != null) {
                put("offset", next.getValue("nextOffset"))
                put("expectedSha256", next.getValue("sha256"))
                put("expectedBaseSha256", next.getValue("baseSha256"))
                put("expectedSetSha256", next.getValue("setSha256"))
            }
        }))
        return request.inspect(cache.root, { new.inputStream() }, {}, openBase = { old.inputStream() }) { null }
    }

    @Test fun comparesResolvedReferencesWithoutEchoingFileNamesMessagesOrLiterals() {
        val old = apk(dex())
        val same = compare(old, apk(dex(moved = true))).rows().single()
        assertEquals(JsonPrimitive("unchanged"), same["change"])
        assertEquals(same["baseMethodSha256"], same["methodSha256"])
        assertEquals(JsonPrimitive(false), same["candidate"])
        val result = compare(old, apk(dex("secret_new")))
        assertFalse(result.toString().contains("secret"))
        val row = result.rows().single()
        assertEquals(JsonPrimitive("modified"), row["change"])
        assertEquals(JsonPrimitive(true), row["candidate"])
        assertEquals(JsonPrimitive("demo.Screen"), row["className"])
        assertEquals(JsonPrimitive("show"), row["memberName"])
        assertEquals(JsonPrimitive("(I)V"), row["descriptor"])
        assertEquals(JsonPrimitive(22), row["line"])
        assertNotEquals(row["baseMethodSha256"], row["methodSha256"])
        assertTrue(cache.root.listFiles()!!.none { it.isFile })
    }

    @Test fun keepsOverloadChangesDistinctAndPinsTheFrameSetOnResume() {
        val old = apk(dex())
        val new = apk(dex(parameters = 0))
        val first = compare(old, new)
        val added = first.rows().single()
        assertEquals(JsonPrimitive("added"), added["change"])
        assertEquals(JsonPrimitive("()V"), added["descriptor"])
        assertEquals(JsonPrimitive(true), added["overloaded"])
        val removed = compare(old, new, next = first).rows().single()
        assertEquals(JsonPrimitive("removed"), removed["change"])
        assertEquals(JsonPrimitive("(I)V"), removed["descriptor"])
        assertThrows(ApkSourceChanged::class.java) { compare(old, new, trace.replace(":22", ":30"), first) }
    }

    @Test fun partialAndDuplicateDefinitionsAreNotReportedAsRegressions() {
        for (new in listOf(apk(ByteArray(112)), apk(dex(), dex()))) {
            val result = compare(apk(dex()), new)
            assertEquals(JsonPrimitive(false), result["complete"])
            val row = result.rows().single()
            assertEquals(JsonPrimitive("uncertain"), row["change"])
            assertEquals(JsonPrimitive(false), row["candidate"])
        }
        val data = apk(dex())
        val row = compare(data, data, "at demo.Screen.missing(Unknown Source)").rows().single()
        assertEquals(JsonPrimitive("unresolved"), row["change"])
        assertThrows(InvalidDexPosition::class.java) { compare(data, data, "java.lang.Exception: secret_message") }
    }
}
