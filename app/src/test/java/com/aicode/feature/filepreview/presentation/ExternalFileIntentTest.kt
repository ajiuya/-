package com.aicode.feature.filepreview.presentation

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.filepreview.data.PreviewPaths
import com.aicode.feature.filepreview.data.PreviewSource
import com.aicode.feature.filepreview.domain.CachedHtml
import com.aicode.feature.filepreview.domain.PreviewTypes
import io.mockk.mockk
import io.mockk.verify
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ExternalFileIntentTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val uri = Uri.parse("content://com.moli.fileprovider/cache/artifact.apk")

    @Test
    fun externalShareChooserCarriesStreamUriGrantAndNewTaskFlag() {
        val chooser = externalShareIntent(application, uri, "application/vnd.android.package-archive", "artifact.apk")
        val send = chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)

        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals(Intent.ACTION_SEND, send?.action)
        assertEquals(uri, send?.getParcelableExtra(Intent.EXTRA_STREAM))
        assertTrue(send!!.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertNotNull(send.clipData)
        assertEquals(uri, send.clipData!!.getItemAt(0).uri)
        assertTrue(chooser.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(chooser.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
    }

    @Test
    fun externalViewCarriesUriMimeGrantAndNewTaskFlag() {
        val intent = externalViewIntent(uri, "application/vnd.android.package-archive")

        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals(uri, intent.data)
        assertEquals("application/vnd.android.package-archive", intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertTrue(intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNotNull(intent.clipData)
        assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
    }

    @Test
    fun externalLaunchDelegatesToSystemWithoutPackageVisibilityPreflight() {
        val context = mockk<Context>(relaxed = true)
        val intent = externalViewIntent(uri, "application/vnd.android.package-archive")

        startExternalIntent(context, intent)

        verify(exactly = 0) { context.packageManager }
        verify(exactly = 1) { context.startActivity(intent) }
    }

    private fun sharedPreview(source: PreviewSource, file: File): ExternalPreviewFile {
        val authority = "${application.packageName}.fileprovider"
        // Robolectric 每个用例的缓存根不同，先挂接当前提供方，避免沿用上一用例的路径映射。
        return requireNotNull(application.contentResolver.acquireContentProviderClient(authority)).use {
            externalPreviewFile(application, source, file)
        }
    }

    @Test
    @Config(sdk = [35])
    fun htmlViewAndShareExposeOriginalNameTypeAndVerifiedBytesAfterPreviewCloses() = runBlocking {
        val cache = Files.createTempDirectory(application.cacheDir.toPath(), "html-share").toFile().canonicalFile
        try {
            val name = "pelican-ride.html"
            val paths = PreviewPaths.entry("~/workspace/$name")
            val sent = "<b>sent</b>"
            val snapshot = File(cache, "a".repeat(64) + ".copy").apply { writeText(sent) }
            val source = PreviewSource(paths, snapshot.length(), Job(), null, null, snapshot, cache, CachedHtml(sent.toByteArray())) {}
            val (uri, displayName) = source.use {
                snapshot.writeText("<b>edit</b>")
                sharedPreview(it, sharedFile(cache, it, paths.entry, name))
            }
            val resolver = application.contentResolver
            assertEquals("text/html", resolver.getType(uri))
            assertEquals(name, uri.lastPathSegment)
            requireNotNull(resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)).use {
                assertTrue(it.moveToFirst())
                assertEquals(name, it.getString(0))
            }
            assertEquals(sent, requireNotNull(resolver.openInputStream(uri)).bufferedReader().use { it.readText() })
            assertEquals("<b>edit</b>", snapshot.readText())

            val mime = PreviewTypes.mime(paths.entry, "text/plain")
            val view = externalViewIntent(uri, mime)
            val chooser = externalShareIntent(application, uri, mime, displayName)
            val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(uri, view.data)
            assertEquals(uri, send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            for (intent in listOf(view, send)) {
                assertEquals("text/html", intent.type)
                assertEquals(uri, intent.clipData!!.getItemAt(0).uri)
                assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals(0, intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    @Config(sdk = [35])
    fun verifiedHtmlPreservesTheRawEntryNameWithinFileNameLimits() = runBlocking {
        val cache = Files.createTempDirectory(application.cacheDir.toPath(), "html-original").toFile().canonicalFile
        try {
            val sent = "<p>sent</p>"
            val snapshot = File(cache, "sent.copy").apply { writeText("<p>edit</p>") }
            val resolver = application.contentResolver
            for ((paths, expected) in listOf(
                PreviewPaths.entry("~/workspace/report%20v2.HTML") to "report%20v2.HTML",
                PreviewPaths.entry("~/workspace/完成100%.html", literal = true) to "完成100%.html",
                PreviewPaths.entry("~/workspace/" + "海".repeat(84) + ".XHTML") to "海".repeat(83) + ".XHTML",
                PreviewPaths.entry("~/workspace/" + "海".repeat(83) + "\uD842\uDFB7.HTML") to "海".repeat(83) + ".HTML",
                PreviewPaths.entry("~/workspace/" + "a".repeat(154) + "\uD842\uDFB7.HTML") to "a".repeat(154) + ".HTML",
            )) {
                val html = CachedHtml(sent.toByteArray())
                val source = PreviewSource(paths, snapshot.length(), Job(), null, null, snapshot, cache, html) {}
                val (uri, displayName) = source.use {
                    val file = sharedFile(cache, it, it.entryPath, "../alias.apk")
                    assertTrue(file.name.toByteArray().size <= 255)
                    sharedPreview(it, file)
                }
                val mime = PreviewTypes.mime(paths.entry)
                assertEquals(mime, resolver.getType(uri))
                requireNotNull(resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)).use {
                    assertTrue(it.moveToFirst())
                    assertEquals(expected, it.getString(0))
                }
                assertEquals(sent, requireNotNull(resolver.openInputStream(uri)).bufferedReader().use { it.readText() })
                val chooser = externalShareIntent(application, uri, mime, displayName)
                val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
                assertEquals(expected, send.clipData!!.description.label)
                assertEquals(uri, send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
                assertEquals(uri, externalViewIntent(uri, mime).data)
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    @Config(sdk = [35])
    fun htmlExportUsesTheEntrySuffixRatherThanTheDisplayAlias() = runBlocking {
        val cache = Files.createTempDirectory(application.cacheDir.toPath(), "html-alias").toFile().canonicalFile
        try {
            val snapshot = File(cache, "sent.copy").apply { writeText("<p/>") }
            for (name in listOf("海风.htm", "page.xhtml", "index.xht", "a".repeat(180) + ".HTML")) {
                val paths = PreviewPaths.entry("~/workspace/$name")
                PreviewSource(paths, snapshot.length(), Job(), null, null, snapshot, cache) {}.use {
                    val file = sharedFile(cache, it, paths.entry, "../alias.apk")
                    if (name.length <= 160) assertEquals(name, file.name)
                    else assertEquals("a".repeat(155) + ".html", file.name)
                    assertTrue(file.canonicalFile.startsWith(File(cache, "shared_previews")))
                    val uri = sharedPreview(it, file).uri
                    assertEquals(PreviewTypes.mime(paths.entry), application.contentResolver.getType(uri))
                    assertEquals("<p/>", file.readText())
                }
            }
        } finally {
            cache.deleteRecursively()
        }
    }

    @Test
    fun sharedFileUsesTheExistingLocalSnapshotWithoutCopyingIt() = runBlocking {
        val file = File(application.cacheDir, "artifact.apk").canonicalFile.apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val source = PreviewSource(
            PreviewPaths.entry("artifact.apk"), file.length(), Job(), null, null, file,
            application.cacheDir.canonicalFile,
        ) {}

        try {
            assertEquals(file, sharedFile(application.cacheDir, source, source.entryPath, "published-name.apk"))
            assertEquals(4L, file.length())
        } finally {
            source.close()
            file.delete()
        }
    }
}
