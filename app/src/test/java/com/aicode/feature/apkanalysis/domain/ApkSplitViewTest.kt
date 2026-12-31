package com.aicode.feature.apkanalysis.domain

import com.aicode.feature.apkanalysis.domain.TracingFixture.Node
import com.aicode.feature.apkanalysis.domain.TracingFixture.Variant
import com.aicode.feature.apkanalysis.domain.TracingFixture.apk
import com.aicode.feature.apkanalysis.domain.TracingFixture.dex
import com.aicode.feature.apkanalysis.domain.TracingFixture.resources
import com.aicode.feature.apkanalysis.domain.TracingFixture.rows
import com.aicode.feature.apkanalysis.domain.TracingFixture.value
import com.aicode.feature.apkanalysis.domain.TracingFixture.xml
import com.android.apksig.ApkSigner
import com.android.apksig.util.DataSinks
import com.android.apksig.util.DataSources
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.util.Date
import java.util.concurrent.CancellationException
import javax.security.auth.x500.X500Principal
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.bouncycastle.x509.X509V3CertificateGenerator
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ApkSplitViewTest {
    @get:Rule val cache = TemporaryFolder()
    private val basePath = "~/workspace/base.apk"
    private val featurePath = "~/workspace/feature.apk"
    private val localePath = "~/workspace/zh.apk"
    private val args = mapOf("path" to JsonPrimitive(basePath),
        "splitPaths" to JsonArray(listOf(featurePath, localePath).map(::JsonPrimitive)))

    private fun signer(): ApkSigner.SignerConfig {
        val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val issuer = X500Principal("CN=APK analysis fixture")
        val certificate = X509V3CertificateGenerator().apply {
            setIssuerDN(issuer)
            setSubjectDN(issuer)
            setSerialNumber(BigInteger.ONE)
            setNotBefore(Date(1_700_000_000_000L))
            setNotAfter(Date(2_500_000_000_000L))
            setPublicKey(keys.public)
            setSignatureAlgorithm("SHA256withRSA")
        }.generate(keys.private)
        return ApkSigner.SignerConfig.Builder("test", keys.private, listOf(certificate)).build()
    }

    private val key by lazy { signer() }

    private fun part(
        split: String? = null, dependency: String? = null, version: String = "17", signing: ApkSigner.SignerConfig? = key,
        pkg: String = "app.sample", requiredTypes: String? = null,
    ): ByteArray {
        val attrs = linkedMapOf("package" to pkg, "versionCode" to version)
        if (split != null) attrs["split"] = split
        if (dependency != null) attrs["configForSplit"] = dependency
        if (requiredTypes != null) attrs["requiredSplitTypes"] = requiredTypes
        val manifest = xml(Node("manifest", attrs, listOf(Node("application"))))
        val buffer = ByteBuffer.wrap(manifest).order(ByteOrder.LITTLE_ENDIAN)
        val first = 8 + buffer.getInt(12) + 36
        for ((i, name) in attrs.keys.withIndex()) {
            if (name == "split" || name == "configForSplit") buffer.putInt(first + 20 * i, -1)
        }
        val file = if (split == "feature") "classes.dex" to dex(emptyList()) else
            "resources.arsc" to resources("string", listOf("label"), if (split == null) Variant("Hello") else Variant("你好", language = "zh"))
        val bytes = apk(file, manifest = manifest)
        if (signing == null) return bytes
        val output = DataSinks.newInMemoryDataSink()
        ApkSigner.Builder(listOf(signing)).setMinSdkVersion(1).setV1SigningEnabled(true).setV2SigningEnabled(true)
            .setV3SigningEnabled(false).setV4SigningEnabled(false).setInputApk(DataSources.asDataSource(ByteBuffer.wrap(bytes)))
            .setOutputApk(output).build().sign()
        return ByteArray(output.size().toInt()).also { output.getByteBuffer(0, it.size).get(it) }
    }

    private val base by lazy { part() }
    private val feature by lazy { part("feature") }
    private val locale by lazy { part("config.zh", "feature") }

    private fun view(
        options: Map<String, JsonElement> = emptyMap(), main: ByteArray = base, first: ByteArray = feature,
        second: ByteArray = locale, checkpoint: () -> Unit = {},
    ): JsonObject {
        val parts = mapOf(featurePath to first, localePath to second)
        return ApkQuery.parse(ApkTool.SPLIT_VIEW, args + options)!!.inspect(cache.root, { main.inputStream() }, checkpoint,
            openSplit = { parts.getValue(it).inputStream() }) { null }
    }

    @Test fun indexesOnlyASignedMatchingSetAndRetainsEveryOriginAcrossPages() {
        val result = view()
        assertEquals(result.toString(), "true", result.value("complete"))
        assertEquals(listOf(basePath, featurePath, localePath), result.rows().map { it.value("apk") })
        assertEquals(listOf("resource", "class", "resource"), result.rows().map { it.value("kind") })
        assertEquals(listOf("feature", "config.zh"), result.rows().drop(1).map { it.value("split") })
        assertEquals(3, result.rows().map { it.value("apkSha256") }.distinct().size)
        val first = view(mapOf("limit" to JsonPrimitive(1)))
        val more = mapOf("offset" to first.getValue("nextOffset"), "expectedSha256" to first.getValue("sha256"),
            "expectedSetSha256" to first.getValue("setSha256"))
        assertEquals(result.rows(), first.rows() + view(more).rows())
        assertThrows(ApkSourceChanged::class.java) { view(more, second = part("config.fr")) }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun filtersClassNamesResourceIdsAndTranslatedValues() {
        fun find(section: String, term: String) = view(mapOf("section" to JsonPrimitive(section), "query" to JsonPrimitive(term)))
        assertEquals("sample.Home", find("classes", "home").rows().single().value("className"))
        assertEquals(listOf(basePath, localePath), find("resources", "0x7f010000").rows().map { it.value("apk") })
        val translated = find("all", "你好").rows().single()
        assertEquals(localePath, translated.value("apk"))
        assertEquals("你好", translated.value("text"))
    }

    @Test fun blocksLookupForAnyMismatchUnknownSignerMissingDependencyOrCycle() {
        fun blocked(result: JsonObject, why: String) {
            assertTrue(result.rows().isEmpty())
            assertEquals("false", result.value("complete"))
            assertTrue(result.toString(), result.getValue("gaps").toString().contains(why))
        }
        blocked(view(first = part("feature", version = "18")), "version_mismatch")
        blocked(view(first = part("feature", pkg = "app.other")), "package_mismatch")
        blocked(view(second = part("config.zh", "other")), "missing_dependency")
        blocked(view(first = part("feature", "config.zh")), "dependency_cycle")
        blocked(view(main = part(requiredTypes = "base__abi")), "missing_dependency")
        blocked(view(main = feature, first = base), "invalid_base_assignment")
        blocked(view(first = part("feature", signing = signer())), "signer_mismatch")
        blocked(view(second = part("config.zh", signing = null)), "unverified")
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }

    @Test fun rejectsDuplicatePathsAndDoesNotSwallowCancellation() {
        assertNull(ApkQuery.parse(ApkTool.SPLIT_VIEW, args - "splitPaths"))
        assertNull(ApkQuery.parse(ApkTool.SPLIT_VIEW, args + ("splitPaths" to JsonArray(listOf(JsonPrimitive(basePath))))))
        var checks = 0
        assertThrows(CancellationException::class.java) { view { if (++checks == 20) throw CancellationException() } }
        assertTrue(cache.root.listFiles()!!.isEmpty())
    }
}
