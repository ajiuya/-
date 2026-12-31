package com.aicode.feature.apkanalysis.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ApkArchiveTest {
    @get:Rule val temporary = TemporaryFolder()
    private val manifest = "AndroidManifest.xml" to byteArrayOf(3, 0, 8, 0, 8, 0, 0, 0)

    private fun zip(vararg entries: Pair<String, ByteArray>) = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { output ->
            for ((name, bytes) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(bytes)
                output.closeEntry()
            }
        }
    }

    @Test fun sortsByUnpackedSizeAndCountsOnlyFiles() {
        val file = zip(
            manifest, "res/" to byteArrayOf(), "assets/" to byteArrayOf(),
            "resources.arsc" to ByteArray(3), "res/raw/x" to ByteArray(32) { it.toByte() },
            "assets/data" to ByteArray(1024), "assets.txt" to byteArrayOf(),
        )
        val result = inspectApkArchive(file, indexClasses = false)
        assertEquals(
            listOf("assets/data", "res/raw/x", "AndroidManifest.xml", "resources.arsc", "assets.txt"),
            result.files.map { it.path },
        )
        assertEquals(listOf(1024L, 32L, 8L, 3L, 0L), result.files.map { it.bytes })
        ZipFile(file).use { zip ->
            for (item in result.files) assertEquals(zip.getEntry(item.path).compressedSize, item.packedBytes)
        }
        assertEquals(2, result.resourceCount)
        assertEquals(1, result.assetCount)
        assertTrue(result.frameworks.isEmpty())
    }

    @Test fun frameworkHintsDoNotRequireOrImplyValidBinaries() {
        val paths = listOf(
            "assets/flutter_assets/icon", "lib/x86/libflutter.so", "lib/x86/libhermes.so",
            "assets/bin/Data/Managed/game.dll", "assets/index.android.bundle", "assets/www/cordova.js",
        )
        val file = zip(manifest, *paths.map { it to ByteArray(64) }.toTypedArray())
        val result = inspectApkArchive(file, indexClasses = false)
        assertEquals(listOf("Cordova", "Flutter", "Hermes", "React Native", "Unity"), result.frameworks.sorted())
        assertEquals(2, result.libraries.size)
        assertTrue(result.libraries.all { it.header == null })
    }

    @Test fun recognizesOnlyCanonicalPathsAndKeepsInvalidHeadersUnknown() {
        val elf = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(0x7f, 0x45, 0x4c, 0x46, 1, 1, 1))
            putShort(16, 3).putShort(18, 3).putInt(20, 1).putShort(40, 52)
        }.array()
        val bad = ByteArray(112)
        val file = zip(
            manifest, "classes.dex" to bad, "classes2.dex" to bad, "classes10.dex" to bad,
            "classes1.dex" to bad, "classes02.dex" to bad, "assets/classes.dex" to bad, "foo.dex" to bad,
            "lib/x86/libok.so" to elf, "lib/arm64-v8a/libbad.so" to bad,
            "lib/x86/sub/libx.so" to elf, "lib/libx.so" to elf, "assets/lib/x86/libx.so" to elf,
        )
        val result = inspectApkArchive(file, indexClasses = true)
        assertEquals(listOf("classes.dex", "classes2.dex", "classes10.dex"), result.dex.map { it.file.path })
        assertTrue(result.dex.all { it.header == null })
        assertEquals(0L, result.classCount)
        assertTrue(result.classes.isEmpty())
        assertFalse(result.classesComplete)
        assertEquals(listOf("arm64-v8a", "x86"), result.abis)
        assertEquals(listOf("lib/x86/libok.so", "lib/arm64-v8a/libbad.so"), result.libraries.map { it.file.path })
        assertEquals("x86", result.libraries.first().header?.machine)
        assertNull(result.libraries.last().header)
    }

    @Test fun indexesClassesOnlyOnRequestAndRetainsSourceDex() {
        val dex = ByteBuffer.allocate(236).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("dex\n039\u0000".toByteArray())
            putInt(32, capacity()).putInt(36, 112).putInt(40, 0x12345678).putInt(52, 160)
            putInt(56, 1).putInt(60, 112).putInt(64, 1).putInt(68, 116)
            putInt(96, 1).putInt(100, 120).putInt(104, capacity() - 152).putInt(108, 152)
            putInt(112, 152)
            position(152)
            put("\u0005La/B;\u0000".toByteArray())
            position(160)
            putInt(6)
            for ((type, offset) in listOf(0 to 0, 1 to 112, 2 to 116, 6 to 120, 0x2002 to 152, 0x1000 to 160)) {
                putInt(type).putInt(1).putInt(offset)
            }
        }.array()
        val file = zip(manifest, "classes2.dex" to dex, "assets/classes.dex" to dex)
        val summary = inspectApkArchive(file, indexClasses = false)
        assertEquals(1L, summary.classCount)
        assertTrue(summary.classes.isEmpty())
        assertFalse(summary.classesComplete)
        val indexed = inspectApkArchive(file, indexClasses = true)
        assertEquals(listOf(ApkClass("a.B", "classes2.dex")), indexed.classes)
        assertTrue(indexed.classesComplete)
    }

    @Test fun rejectsOrdinaryZipsButKeepsArchiveWhenBinaryManifestIsMalformed() {
        val ordinary = zip("readme.txt" to byteArrayOf())
        assertThrows(InvalidApk::class.java) { inspectApkArchive(ordinary, false) }
        for (invalidXml in listOf(
            "<manifest/>".toByteArray(), manifest.second.copyOf(7), manifest.second.copyOf(9),
        )) {
            val file = zip(manifest.first to invalidXml, "classes.dex" to ByteArray(112))
            val archive = inspectApkArchive(file, indexClasses = false)
            assertNull(archive.binaryManifest)
            assertEquals(1, archive.dex.size)
        }
    }

    @Test fun resourceTableParsingIsOptInAndMalformedTableDoesNotHideArchive() {
        val file = zip(manifest, "resources.arsc" to byteArrayOf(1, 2, 3), "assets/keep.bin" to byteArrayOf(9))
        val summary = inspectApkArchive(file, indexClasses = false)
        assertFalse(summary.resourceTableIndexed)
        assertNull(summary.resourceTable)
        val requested = inspectApkArchive(file, indexClasses = false, indexResources = true)
        assertTrue(requested.resourceTableIndexed)
        assertNull(requested.resourceTable)
        assertTrue(requested.files.any { it.path == "assets/keep.bin" })
    }

    @Test fun boundsEntryNamesAndRejectsControlCharacters() {
        val path = "x".repeat(512)
        val file = zip(manifest, path to byteArrayOf())
        assertTrue(inspectApkArchive(file, false).files.any { it.path == path })
        val longName = zip(manifest, "${path}x" to byteArrayOf())
        assertThrows(ApkLimitExceeded::class.java) { inspectApkArchive(longName, false) }
        val control = zip(manifest, "assets/a\nb" to byteArrayOf())
        assertThrows(InvalidApk::class.java) { inspectApkArchive(control, false) }
    }

    @Test fun boundsMetadataBeforeAndroidMayTryToParseJarCertificates() {
        val chunk = ByteArray(4 * 1024 * 1024)
        val file = zip(manifest, "META-INF/a" to chunk, "META-INF/b" to chunk, "META-INF/c" to byteArrayOf(1))
        assertThrows(ApkLimitExceeded::class.java) { inspectApkArchive(file, false) }
    }

    @Test fun rejectsTruncatedZipDirectory() {
        val file = zip(manifest)
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 1) }
        assertThrows(InvalidApk::class.java) { inspectApkArchive(file, false) }
    }

    @Test fun propagatesCancellationDuringTraversal() {
        val file = zip(manifest, "assets/a" to byteArrayOf(), "assets/b" to byteArrayOf())
        val cancellation = CancellationException()
        var calls = 0
        val thrown = assertThrows(CancellationException::class.java) {
            inspectApkArchive(file, false) { if (++calls == 3) throw cancellation }
        }
        assertSame(cancellation, thrown)
    }
}
