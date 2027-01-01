package com.aicode.feature.apkanalysis.domain

import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference
import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.dex
import com.aicode.feature.apkanalysis.domain.TracingFixture.inspect
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import java.util.concurrent.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkApiCompatTest {
    @get:Rule val cache = TemporaryFolder()
    private val apiPath = "~/workspace/sdk/data/api-versions.xml"
    private val manifest = xml(Node("manifest", mapOf("package" to "sample"), listOf(
        Node("uses-sdk", mapOf("minSdkVersion" to "24", "targetSdkVersion" to "35")), Node("application"),
    )))
    private val create = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0,
        ImmutableMethodReference("Landroid/app/NotificationManager;", "createNotificationChannel", listOf("Landroid/app/NotificationChannel;"), "V"))
    private val metrics = ImmutableInstruction35c(Opcode.INVOKE_INTERFACE, 1, 0, 0, 0, 0, 0,
        ImmutableMethodReference("Landroid/view/WindowManager;", "getCurrentWindowMetrics", emptyList(), "Landroid/view/WindowMetrics;"))
    private val data = apk("classes.dex" to dex(listOf(create, metrics)), manifest = manifest)
    private val xmlText = """<?xml version="1.0" encoding="UTF-8"?>
        <api version="3">
            <class name="android/app/NotificationManager" since="1">
                <method name="createNotificationChannel(Landroid/app/NotificationChannel;)V" since="26"/>
                <method name="createNotificationChannel(Ljava/lang/String;)V" since="29"/>
            </class>
            <class name="android/view/WindowManager" since="30">
                <method name="getCurrentWindowMetrics()Landroid/view/WindowMetrics;" removed="34"/>
            </class>
        </api>""".trimIndent()

    private fun custom(xml: String, vararg extra: Pair<String, JsonElement>, bytes: ByteArray = data) =
        ApkQuery.parse(ApkTool.API_COMPAT, mapOf(
            "path" to JsonPrimitive("~/workspace/sample.apk"), "apiPath" to JsonPrimitive(apiPath), *extra,
        ))!!.inspect(cache.root, { bytes.inputStream() }, {}, openSplit = {
            assertEquals(apiPath, it)
            xml.byteInputStream()
        }) { null }

    @Test fun builtinsRequireExactSignaturesAndNeverClaimCompleteCoverage() {
        val result = inspect(cache.root, ApkTool.API_COMPAT, data)
        assertEquals("false", result.value("complete"))
        assertTrue(result.getValue("gaps").toString().contains("builtin_rules_incomplete"))
        assertEquals(listOf("26", "30"), result.rows().map { it.value("requiredApi") })
        for (row in result.rows()) {
            assertEquals("builtin_sdk_subset", row.value("source"))
            assertEquals("24", row.value("sdk"))
            assertEquals("35", row.value("targetSdk"))
            assertEquals("manifest_min_sdk", row.value("sdkSource"))
            assertEquals("false", row.value("compatibleByLevel"))
        }
        val other = ImmutableInstruction35c(Opcode.INVOKE_VIRTUAL, 2, 0, 1, 0, 0, 0,
            ImmutableMethodReference("Landroid/app/NotificationManager;", "createNotificationChannel", listOf("Ljava/lang/String;"), "V"))
        val bytes = apk("classes.dex" to dex(listOf(other, create)), manifest = manifest)
        val hit = inspect(cache.root, ApkTool.API_COMPAT, bytes, "sdk" to 26, "query" to "CHANNEL").rows().single()
        assertEquals("3", hit.value("address"))
        assertEquals("true", hit.value("compatibleByLevel"))
        assertEquals("request", hit.value("sdkSource"))
        assertEquals("24", hit.value("minSdk"))
    }

    @Test fun suppliedXmlUsesMethodThenClassSinceAndRemovalWithoutMergingBuiltins() {
        val result = custom(xmlText, "sdk" to JsonPrimitive(34))
        assertEquals("true", result.value("complete"))
        assertEquals(listOf("26", "30"), result.rows().map { it.value("requiredApi") })
        assertEquals(listOf("available_by_level", "removed_api"), result.rows().map { it.value("status") })
        val removed = result.rows().last()
        assertEquals("api-versions.xml", removed.value("source"))
        assertEquals("34", removed.value("removedApi"))
        assertEquals("false", removed.value("compatibleByLevel"))
        val incomplete = custom(xmlText.replace("getCurrentWindowMetrics()", "getCurrentWindowMetrics(I)"))
        assertEquals("false", incomplete.value("complete"))
        assertEquals("26", incomplete.rows().single().value("requiredApi"))
        assertTrue(incomplete.getValue("gaps").toString().contains("unmatched_platform_signatures"))
    }

    @Test fun handlesEscapedConstructorNamesAndExtensionOnlyEntriesConservatively() {
        val ctor = ImmutableInstruction35c(Opcode.INVOKE_DIRECT, 1, 0, 0, 0, 0, 0,
            ImmutableMethodReference("Landroid/os/Bundle;", "<init>", emptyList(), "V"))
        val bytes = apk("classes.dex" to dex(listOf(ctor)), manifest = manifest)
        val text = """<api><class name="android/os/Bundle" since="1"><method name="&lt;init&gt;()V"/></class></api>"""
        val hit = custom(text, bytes = bytes).rows().single()
        assertEquals("<init>", hit.value("calleeName"))
        assertEquals("1", hit.value("requiredApi"))
        val extension = custom(text.replace("<method ", "<method sdks=\"30:2\" "), bytes = bytes)
        assertTrue(extension.rows().isEmpty())
        assertEquals("false", extension.value("complete"))
    }

    @Test fun rejectsDoctypeEntitiesAndBadDocumentsIncludingSplitDelimitersWithoutPartialRows() {
        val body = xmlText.substringAfter("?>")
        val dtd = """<!DOCTYPE api [<!ENTITY label "not-expanded">]>"""
        for (text in listOf(dtd + body, " ".repeat(8191) + dtd + body,
            """<!DOCTYPE api SYSTEM "file:///invalid-sdk-ref">""" + body, xmlText.dropLast(6), "<wrong/>", "<api/>")) {
            val result = custom(text)
            assertFalse(result.toString().contains("not-expanded"))
            assertFalse(result.toString().contains("invalid-sdk-ref"))
            assertTrue(result.rows().isEmpty())
            assertEquals("false", result.value("complete"))
            assertTrue(result.getValue("gaps").toString().contains("invalid_or_forbidden_xml"))
        }
    }

    @Test fun bindsPagedResultsToBothHashesAndPropagatesCancellation() {
        val first = custom(xmlText, "limit" to JsonPrimitive(1))
        val args = arrayOf("expectedSha256" to first.getValue("sha256"), "expectedSetSha256" to first.getValue("setSha256"),
            "offset" to first.getValue("nextOffset"))
        assertEquals("30", custom(xmlText, *args).rows().single().value("requiredApi"))
        assertThrows(ApkSourceChanged::class.java) { custom(xmlText + " ", *args) }
        val query = ApkQuery.parse(ApkTool.API_COMPAT, mapOf("path" to JsonPrimitive("~/workspace/app.apk")))!!
        assertThrows(CancellationException::class.java) {
            ApkStudy(query, cache.root, "", "", emptyMap()) { throw CancellationException() }.apiCompat()
        }
    }
}
