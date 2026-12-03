package com.aicode.feature.settings.presentation

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.core.util.MediaRedactor
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalDate
import java.util.zip.ZipFile
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LogViewerExportTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var appRoot: File
    private lateinit var aiRoot: File
    private lateinit var crashRoot: File
    private lateinit var cacheRoot: File
    private lateinit var context: Context
    private val providedFiles = ArrayList<File>()
    private val appName = "log-2026-11-29.txt"
    private val crashName = "tombstone-20261129-090000.pb"
    private val uri: Uri get() = Uri.parse("content://synthetic.logs.fileprovider/cache/shared")

    @Before
    fun setUp() {
        appRoot = temporary.newFolder("logs")
        aiRoot = temporary.newFolder("ai-logs")
        crashRoot = File(appRoot, "crash-traces").apply { mkdir() }
        cacheRoot = temporary.newFolder("cache")
        context = mockk {
            every { cacheDir } returns cacheRoot
            every { packageName } returns "synthetic.logs"
        }
        mockkObject(FileLogger, AILogger)
        every { FileLogger.logDirectory() } returns appRoot
        every { AILogger.logDirectory() } returns aiRoot
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(context, "synthetic.logs.fileprovider", any()) } answers {
            providedFiles += thirdArg<File>()
            uri
        }
    }

    @After
    fun tearDown() {
        Thread.interrupted()
        unmockkObject(FileLogger, AILogger, MediaRedactor)
        unmockkStatic(FileProvider::class)
    }

    @Test
    fun singleFileSharingRedactsRecognizedCredentialsAndPreservesMediaOmission() {
        val values = listOf(
            "synthetic-api-value", "synthetic-access-value", "synthetic-refresh-value", "synthetic-secret-value",
            "synthetic-password-value", "synthetic-header-value", "synthetic-bearer-value", "synthetic-query-value",
            "synthetic-cookie-value", "synthetic-escaped-key-value", "synthetic-object-value", "synthetic-userinfo-value"
        )
        File(appRoot, appName).writeText(
            """
            {
              "api_key": "${values[0]}",
              "accessToken":
                "${values[1]}",
              "refresh_token": "${values[2]}",
              "client-secret": "${values[3]}",
              "password": "${values[4]}",
              "api\u005fkey": "${values[9]}",
              "credentials": {"nested": ["${values[10]}"]},
              "message": "ordinary diagnostic text remains"
            }
            Authorization: Custom ${values[5]}
            request with Bearer ${values[6]}
            POST https://synthetic.invalid/path?api%5fkey=${values[7]}&safe=keep
            Cookie: sid=${values[8]}
            https://synthetic:${values[11]}@synthetic.invalid/path
            {"data":"${"a".repeat(300)}","caption":"media caption"}
            """.trimIndent()
        )
        val intent = LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        val output = providedFiles.single()
        val text = output.readText()
        for (value in values) assertFalse("Leaked synthetic credential: $value", text.contains(value))
        assertTrue(text.contains("[REDACTED]"))
        assertTrue(text.contains("ordinary diagnostic text remains"))
        assertTrue(text.contains("safe=keep"))
        assertTrue(text.contains("media caption"))
        assertTrue(text.contains("base64 omitted"))
        assertFalse(text.contains("a".repeat(300)))
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals(uri, intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        verify(exactly = 0) { context.startActivity(any()) }
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(output.toPath())))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(output.parentFile!!.toPath())))
    }

    @Test
    fun multilineCredentialValuesAndHeaderContinuationsAreRedactedAcrossLines() {
        File(appRoot, appName).writeText(
            "{\"token\":\n\"synthetic-token-one\nsynthetic-token-two\",\n\"visible\":\"retained\"}\n" +
                "Authorization:\n  synthetic-folded-authorization\n" +
                "token=synthetic-assignment\n" +
                "{\"private_key\":[\"synthetic-private-one\",{\"nested\":\"synthetic-private-two\"}]}\n"
        )
        LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        val text = providedFiles.single().readText()
        for (value in listOf("synthetic-token-one", "synthetic-token-two", "synthetic-folded-authorization", "synthetic-assignment", "synthetic-private-one", "synthetic-private-two")) {
            assertFalse(text.contains(value))
        }
        assertTrue(text.contains("retained"))
    }

    @Test
    fun isolatedQuotesDoNotHideCredentialKeysFromSingleOrZipRedaction() {
        val diagnostic = "diagnostic: unexpected '\"'"
        val fixtures = listOf(
            listOf(
                "ordinary before",
                diagnostic,
                "{\"api_key\":\"synthetic-secret\",\"visible\":\"after first key\"}",
                "ordinary after"
            ).joinToString("\n"),
            listOf(
                "ordinary before",
                diagnostic + " " + "{\"api_key\":\"synthetic-secret\",\"visible\":\"after first key\"}",
                "ordinary after"
            ).joinToString("\n"),
            listOf(
                "ordinary before",
                diagnostic + " " + """{"api\u005fkey":"synthetic-secret","visible":"after first key"}""",
                "{\"api\\u005fkey\"",
                "  :",
                "  \"synthetic-pretty-secret\",",
                "  \"visible\": \"after pretty key\"}",
                "ordinary after"
            ).joinToString("\n"),
            listOf(
                "ordinary before",
                diagnostic + " " + "{\"api_key\":\"synthetic-secret\",\"visible\":\"after first key\"}",
                "{\"credentials\"",
                "  :",
                "  {\"nested\": [",
                "    \"synthetic-container-secret\",",
                "    {\"more\": \"synthetic-nested-secret\"}",
                "  ]},",
                "  \"api_key\":",
                "  \"synthetic-multiline-first",
                "synthetic-multiline-second\",",
                "  \"visible\": \"after multiline values\"}",
                "ordinary after"
            ).joinToString("\n"),
            listOf(
                "ordinary before",
                diagnostic,
                "{\"api_key\":\"first",
                "Authorization: Custom",
                "  continuation\"}",
                "{\"api_key\":\"synthetic-secret\"}",
                "{\"visible\":\"after first key\"}",
                "ordinary after"
            ).joinToString("\n")
        )
        for (fixture in fixtures) {
            assertSingleAndZipText(
                fixture,
                secrets = listOf(
                    "synthetic-secret", "synthetic-pretty-secret", "synthetic-container-secret",
                    "synthetic-nested-secret", "synthetic-multiline-first", "synthetic-multiline-second"
                ),
                preserved = listOf("ordinary before", diagnostic, "after first key", "ordinary after") +
                    (if (fixture.contains("synthetic-pretty-secret")) listOf("after pretty key") else emptyList()) +
                    (if (fixture.contains("synthetic-container-secret")) listOf("after multiline values") else emptyList())
            )
        }
    }

    @Test
    fun credentialHeadersHideEveryFoldedFragmentAndStopAtOrdinaryLinesOrNewHeaders() {
        val secretValues = listOf(
            "synthetic-first-fragment", "synthetic-second-fragment", "synthetic-nonempty-first",
            "synthetic-nonempty-second", "synthetic-nonempty-third", "synthetic-key-first", "synthetic-key-second"
        )
        val source = listOf(
            "ordinary before headers",
            "Authorization:",
            "  ${secretValues[0]}",
            "\t${secretValues[1]}",
            "ordinary after empty authorization",
            "Proxy-Authorization: Custom ${secretValues[2]}",
            "  ${secretValues[3]}",
            "\t${secretValues[4]}",
            "ordinary after nonempty authorization",
            "X-Api-Key: ${secretValues[5]}",
            "  ${secretValues[6]}",
            "  Content-Type: application/json",
            "  ordinary after new header",
            "ordinary after headers"
        ).joinToString("\n")
        assertSingleAndZipText(
            source,
            secrets = secretValues,
            preserved = listOf(
                "ordinary before headers", "ordinary after empty authorization", "ordinary after nonempty authorization",
                "Content-Type: application/json", "ordinary after new header", "ordinary after headers"
            )
        )
    }

    @Test
    fun everyShareUsesAnIndependentPrivateDirectoryWithoutDeletingEarlierShares() {
        File(appRoot, appName).writeText("first version")
        LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        val first = providedFiles.single()
        val sentinel = File(first.parentFile, "unrelated-sentinel").apply { writeText("preserve") }
        File(appRoot, appName).writeText("second version")
        LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        val second = providedFiles.last()
        assertNotEquals(first.parentFile, second.parentFile)
        assertEquals("first version\n", first.readText())
        assertEquals("second version\n", second.readText())
        assertEquals("preserve", sentinel.readText())
        assertEquals(File(cacheRoot, "shared-logs").canonicalFile, first.parentFile!!.parentFile!!.canonicalFile)
        assertTrue(first.parentFile!!.name.startsWith("export-"))
    }

    @Test
    fun zipContainsOnlySafeSourceEntriesAndParsedProtobufByDefault() {
        File(appRoot, appName).writeText("{\"api_key\":\"synthetic-app-key\"}\n")
        File(aiRoot, "session-synthetic.log.1").writeText("POST https://synthetic.invalid/?token=synthetic-ai-token\n")
        File(crashRoot, crashName).writeBytes(byteArrayOf(0x08, 0x01, 0x28, 0x7b, 0x30, 0x7b))
        File(crashRoot, "tombstone-20261129-100000.txt").writeText("readable trace")
        File(appRoot, "ignored.txt").writeText("must not be exported")
        val outside = temporary.newFile("outside.txt").apply { writeText("synthetic outside") }
        Files.createSymbolicLink(appRoot.resolve("log-2026-11-27.txt").toPath(), outside.toPath())
        val intent = LogViewerHelper.buildShareAllZipIntent(context)
        assertNotNull(intent)
        assertEquals("application/zip", intent!!.type)
        ZipFile(providedFiles.single()).use { zip ->
            val entries = zip.entries().toList()
            assertEquals(
                setOf("app/$appName", "ai/session-synthetic.log.1", "crash/$crashName.parsed.txt", "crash/tombstone-20261129-100000.txt"),
                entries.map { it.name }.toSet()
            )
            assertTrue(entries.none { it.name.startsWith('/') || it.name.contains("..") || it.name.contains('\\') })
            assertNull(zip.getEntry("crash/$crashName"))
            val text = entries.joinToString("\n") { zip.getInputStream(it).bufferedReader().use { reader -> reader.readText() } }
            assertFalse(text.contains("synthetic-app-key"))
            assertFalse(text.contains("synthetic-ai-token"))
            assertFalse(text.contains("synthetic outside"))
            assertTrue(text.contains("pid=123 tid=123"))
        }
        verify(exactly = 0) { context.startActivity(any()) }
    }

    @Test
    fun rawProtobufIsIncludedOnlyWhenExplicitlyRequestedForSingleAndZipExports() {
        val bytes = byteArrayOf(0x08, 0x01, 0x28, 0x7b, 0x30, 0x7b)
        File(crashRoot, crashName).writeBytes(bytes)
        val parsed = LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.CRASH, crashName)
        assertEquals("text/plain", parsed.type)
        assertTrue(providedFiles.last().name.endsWith(".parsed.txt"))
        assertTrue(providedFiles.last().readText().contains("pid=123"))
        val raw = LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.CRASH, crashName, includeRawCrash = true)
        assertEquals("application/octet-stream", raw.type)
        assertArrayEquals(bytes, providedFiles.last().readBytes())
        LogViewerHelper.buildShareAllZipIntent(context, includeRawCrash = true)
        ZipFile(providedFiles.last()).use { zip ->
            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry("crash/$crashName")).use { it.readBytes() })
            assertNotNull(zip.getEntry("crash/$crashName.parsed.txt"))
        }
    }

    @Test
    fun zipFailureAfterTheFirstEntryPropagatesAndRemovesOnlyItsOwnFiles() {
        val shared = File(cacheRoot, "shared-logs").apply { mkdir() }
        val sibling = File(shared, "prior-export").apply { mkdir() }
        val sentinel = File(sibling, "retained.txt").apply { writeText("existing export") }
        val first = File(appRoot, appName).apply { writeText("first succeeds") }
        val second = File(appRoot, "log-2026-11-28.txt").apply { writeText("second fails") }
        Files.setLastModifiedTime(first.toPath(), FileTime.fromMillis(2_000))
        Files.setLastModifiedTime(second.toPath(), FileTime.fromMillis(1_000))
        mockkObject(MediaRedactor)
        every { MediaRedactor.redact("first succeeds") } answers { callOriginal() }
        every { MediaRedactor.redact("second fails") } throws IOException("synthetic export interruption")
        val failure = assertThrows(IOException::class.java) { LogViewerHelper.buildShareAllZipIntent(context) }
        assertEquals("synthetic export interruption", failure.message)
        assertEquals(listOf("prior-export"), shared.list()!!.toList())
        assertEquals("existing export", sentinel.readText())
        assertTrue(providedFiles.isEmpty())
    }

    @Test
    fun sourceMutationDuringExportInvalidatesTheWholeZipRatherThanReturningPartialSuccess() {
        val file = File(appRoot, appName).apply { writeText("change source now") }
        mockkObject(MediaRedactor)
        every { MediaRedactor.redact("change source now") } answers {
            file.appendText("\nchanged")
            callOriginal()
        }
        assertThrows(LogViewerHelper.SourceChangedException::class.java) { LogViewerHelper.buildShareAllZipIntent(context) }
        assertTrue(providedFiles.isEmpty())
        assertEquals(emptyList<String>(), File(cacheRoot, "shared-logs").list()!!.toList())
    }

    @Test
    fun providerFailureAlsoCleansUpItsOwnTemporaryExport() {
        File(appRoot, appName).writeText("synthetic")
        every { FileProvider.getUriForFile(context, "synthetic.logs.fileprovider", any()) } throws IllegalArgumentException("synthetic provider failure")
        assertThrows(IllegalArgumentException::class.java) {
            LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        }
        assertEquals(emptyList<String>(), File(cacheRoot, "shared-logs").list()!!.toList())
    }

    @Test
    fun exportRejectsTraversalLeafAndCacheSymlinksWithoutFollowingThem() {
        val outside = temporary.newFile("outside-export.txt").apply { writeText("synthetic outside") }
        Files.createSymbolicLink(appRoot.resolve(appName).toPath(), outside.toPath())
        assertThrows(IOException::class.java) { LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName) }
        assertThrows(IOException::class.java) { LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, "../$appName") }
        assertTrue(providedFiles.isEmpty())
        Files.delete(appRoot.resolve(appName).toPath())
        File(appRoot, appName).writeText("synthetic inside")
        val outsideDir = temporary.newFolder("outside-cache")
        Files.createSymbolicLink(cacheRoot.resolve("shared-logs").toPath(), outsideDir.toPath())
        assertThrows(IOException::class.java) { LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName) }
        assertTrue(outsideDir.list()!!.isEmpty())
    }

    @Test
    fun longLinesFailClosedInsteadOfExportingAnIncompleteRedactionState() {
        File(appRoot, appName).bufferedWriter().use { writer ->
            writer.append("{\"message\":\"").append("x".repeat(70_000)).append("\",\"api_key\":\"synthetic-must-not-leak\"}\n")
        }
        val failure = assertThrows(IOException::class.java) {
            LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        }
        assertTrue(failure.message.orEmpty().contains("单行超过"))
        assertTrue(providedFiles.isEmpty())
        assertEquals(emptyList<String>(), File(cacheRoot, "shared-logs").list()!!.toList())
    }

    @Test
    fun sourceByteAndFileCountBudgetsFailAndLeaveNoPartialExport() {
        for (index in 0..128) {
            val day = LocalDate.of(2026, 1, 1).plusDays(index.toLong())
            File(appRoot, "log-$day.txt").writeText("synthetic $index")
        }
        assertThrows(IOException::class.java) { LogViewerHelper.buildShareAllZipIntent(context) }
        assertFalse(File(cacheRoot, "shared-logs").exists())
        val raw = File(crashRoot, crashName)
        RandomAccessFile(raw, "rw").use { it.setLength(33L * 1024 * 1024) }
        val failure = assertThrows(IOException::class.java) {
            LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.CRASH, crashName, includeRawCrash = true)
        }
        assertTrue(failure.message.orEmpty().contains("32 MiB"))
        assertEquals(emptyList<String>(), File(cacheRoot, "shared-logs").list()!!.toList())
        assertTrue(providedFiles.isEmpty())
    }

    private fun assertSingleAndZipText(source: String, secrets: List<String>, preserved: List<String>) {
        File(appRoot, appName).writeText(source)
        LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
        val singleText = providedFiles.last().readText()
        assertNotNull(LogViewerHelper.buildShareAllZipIntent(context))
        val zipText = ZipFile(providedFiles.last()).use { zip ->
            zip.getInputStream(zip.getEntry("app/$appName")).bufferedReader().use { it.readText() }
        }
        for (text in listOf(singleText, zipText)) {
            for (secret in secrets) assertFalse("Leaked synthetic credential: $secret", text.contains(secret))
            for (fragment in preserved) assertTrue("Lost diagnostic text: $fragment", text.contains(fragment))
            assertTrue(text.contains("[REDACTED]"))
        }
    }

    @Test
    fun emptySourcesReturnNullAndCancelledExportsDoNotCreateTemporaryFiles() {
        assertNull(LogViewerHelper.buildShareAllZipIntent(context))
        assertFalse(File(cacheRoot, "shared-logs").exists())
        File(appRoot, appName).writeText("synthetic")
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedIOException::class.java) {
                LogViewerHelper.buildShareSingleFileIntent(context, LogSourceTab.APP, appName)
            }
            assertThrows(InterruptedIOException::class.java) { LogViewerHelper.buildShareAllZipIntent(context) }
        } finally {
            Thread.interrupted()
        }
        assertFalse(File(cacheRoot, "shared-logs").exists())
        assertTrue(providedFiles.isEmpty())
    }
}
