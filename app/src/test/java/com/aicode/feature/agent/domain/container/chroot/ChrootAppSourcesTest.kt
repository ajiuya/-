package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.ChrootInstance
import com.aicode.feature.agent.domain.container.MobileBuildGradleFiles
import com.aicode.feature.agent.domain.container.MobileBuildInitScriptConflict
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption.READ
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChrootAppSourcesTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun uid(file: File): Int = (Files.getAttribute(file.toPath(), "unix:uid", NOFOLLOW_LINKS) as Number).toInt()

    private val instance = ChrootInstance("a".repeat(24), 37, 81, 12345)
    private val enabled = MobileBuildSettings(enabled = true)

    @Test
    fun gradleChangesAddressTheMountedInstanceAndRestoreAllOriginalBytes() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val gradle = File(home, ".gradle").also { assertTrue(it.mkdir()) }
        val prop = File(gradle, "gradle.properties")
        val original = byteArrayOf(0xe9.toByte(), 0xff.toByte()) + "=before\r\norg.gradle.jvmargs=-Xmx6g".toByteArray()
        prop.writeBytes(original)
        val manager = ChrootMobileBuildHomes(files, uid(files), ::openHostChrootEntry)
        val identity = openHostChrootEntry(home, true).use { it.identity }
        val replacement = instance.copy(id = "b".repeat(24), inode = 82, installGeneration = 12346)
        val nextHome = mobileHome(files, replacement)

        manager.changes(instance, identity, enabled).forEach { it.write(it.after) }
        assertTrue(File(gradle, "init.d/${MobileBuildGradleFiles.INIT_SCRIPT_NAME}").isFile)
        assertTrue(prop.readText(Charsets.ISO_8859_1).contains("aicodeMobileTestHeap=3072m"))
        manager.changes(instance, identity, enabled.copy(gradleHeapMb = 2560)).forEach { it.write(it.after) }
        assertTrue(prop.readText(Charsets.ISO_8859_1).contains("-Xmx2560m"))
        assertThrows(IOException::class.java) { manager.changes(replacement, identity, enabled) }
        assertFalse(File(nextHome, ".gradle").exists())
        manager.changes(instance, identity, enabled.copy(enabled = false)).forEach { it.write(it.after) }
        assertArrayEquals(original, prop.readBytes())
        assertFalse(File(gradle, "init.d/${MobileBuildGradleFiles.INIT_SCRIPT_NAME}").exists())
        manager.changes(replacement, null, enabled).forEach { it.write(it.after) }
        assertTrue(File(nextHome, ".gradle/gradle.properties").readText().contains("aicodeMobileBuild=true"))
        assertArrayEquals(original, prop.readBytes())
        assertFalse(File(files, "rootfs_${instance.id}").exists())
    }

    @Test
    fun damagedManagedBlockKeepsTheReceiptAndFilesUntilManualRepairThenOrdinarySyncAndDisableWork() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val identity = openHostChrootEntry(home, true).use { it.identity }
        val manager = ChrootMobileBuildHomes(files, uid(files), ::openHostChrootEntry)
        val properties = File(home, ".gradle/gradle.properties")
        assertTrue(properties.parentFile!!.mkdir())
        val original = "user=keep\r\nother=original".toByteArray()
        properties.writeBytes(original)
        val receipt = File(files, "chroot-dns/${instance.id}/.mobile-build")
        val init = File(home, ".gradle/init.d/${MobileBuildGradleFiles.INIT_SCRIPT_NAME}")
        manager.changes(instance, identity, enabled).forEach { it.write(it.after) }
        val backup = properties.readText()
        val damaged = backup.substringBefore(MobileBuildGradleFiles.END)
        val receiptBefore = receipt.readBytes()
        val scriptBefore = init.readBytes()
        properties.writeText(damaged)
        assertThrows(IOException::class.java) { manager.changes(instance, identity, enabled) }
        assertThrows(IOException::class.java) { manager.changes(instance, null, MobileBuildSettings()) }
        assertEquals(damaged, properties.readText())
        assertArrayEquals(receiptBefore, receipt.readBytes())
        assertArrayEquals(scriptBefore, init.readBytes())
        properties.writeText(backup.removeSuffix("\n"))
        manager.changes(instance, identity, enabled).forEach { it.write(it.after) }
        assertEquals(backup, properties.readText())
        manager.changes(instance, null, MobileBuildSettings()).forEach { it.write(it.after) }
        assertArrayEquals(original, properties.readBytes())
        assertFalse(init.exists())
        assertEquals("", receipt.readText())
    }

    @Test
    fun gradleRejectsMissingStaleAndSymlinkedIdentityAndDirectories() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val manager = ChrootMobileBuildHomes(files, uid(files), ::openHostChrootEntry)
        val marker = File(home, ".instance")
        val expected = marker.readText()
        val dnsMarker = File(files, "chroot-dns/${instance.id}/.instance")
        dnsMarker.writeText(expected.replace("12345", "12346"))
        assertThrows(IOException::class.java) { manager.changes(instance, null, enabled) }
        dnsMarker.writeText(expected)
        assertThrows(IOException::class.java) { manager.changes(instance.copy(inode = 82), null, enabled) }
        Files.delete(marker.toPath())
        assertThrows(IOException::class.java) { manager.changes(instance, null, enabled) }
        Files.createSymbolicLink(marker.toPath(), dnsMarker.toPath())
        assertThrows(IOException::class.java) { manager.changes(instance, null, enabled) }
        Files.delete(marker.toPath())
        marker.writeText(expected)
        val external = temporary.newFolder()
        Files.createSymbolicLink(File(home, ".gradle").toPath(), external.toPath())
        assertThrows(IOException::class.java) { manager.changes(instance, null, enabled) }
        assertTrue(external.list()!!.isEmpty())
    }

    @Test
    fun foreignRootGradleHomeIsDeferredOnlyForItsInstanceAndNeverReadWhileUnmanagedAndOff() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val gradle = File(home, ".gradle").also { assertTrue(it.mkdir()) }
        val appUid = 10445
        var guestOwned = true
        var gradleReads = 0
        val manager = ChrootMobileBuildHomes(files, appUid) { file, directory ->
            val fd = openHostChrootEntry(file, directory)
            val isGradle = Files.isSameFile(fd.path.toPath(), gradle.toPath())
            if (isGradle) gradleReads++
            PinnedChrootEntry(fd.path, fd.identity, if (guestOwned && isGradle) 0 else appUid, fd.links, fd.size, fd)
        }
        assertTrue(manager.changes(instance, null, MobileBuildSettings()).isEmpty())
        assertEquals(0, gradleReads)
        assertThrows(ChrootGradleAccessRequired::class.java) { manager.changes(instance, null, enabled) }
        manager.changes(instance, null, enabled, deferPrivateHome = true).forEach { it.write(it.after) }
        assertThrows(ChrootGradleAccessRequired::class.java) { manager.changes(instance, null, enabled) }
        assertTrue(gradle.list()!!.isEmpty())
        guestOwned = false
        manager.changes(instance, null, enabled).forEach { it.write(it.after) }
        val properties = File(gradle, "gradle.properties")
        assertTrue(properties.readText().contains("aicodeMobileBuild=true"))
        guestOwned = true
        manager.changes(instance, null, MobileBuildSettings(), deferPrivateHome = true).forEach { it.write(it.after) }
        guestOwned = false
        manager.changes(instance, null, MobileBuildSettings()).forEach { it.write(it.after) }
        assertEquals("", properties.readText())
    }

    @Test
    fun deferredOldHomeSyncReportsUserInitConflictAndPreservesAllOriginalFiles() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val gradle = File(home, ".gradle").also { assertTrue(it.mkdir()) }
        val init = File(gradle, "init.d").also { assertTrue(it.mkdir()) }
        val properties = File(gradle, "gradle.properties").also { it.writeText("user=keep\n") }
        val custom = File(init, MobileBuildGradleFiles.INIT_SCRIPT_NAME).also { it.writeText("// user-owned script\n") }
        val propertiesBefore = properties.readBytes()
        val customBefore = custom.readBytes()
        val mounted = openHostChrootEntry(home, true).use { it.identity }
        val gradleIdentity = openHostChrootEntry(gradle, true).use { it.identity }
        val receipt = File(files, "chroot-dns/${instance.id}/.mobile-build")
        val appUid = 10445
        var guestOwned = true
        val manager = ChrootMobileBuildHomes(files, appUid) { file, directory ->
            val entry = openHostChrootEntry(file, directory)
            val owner = if (guestOwned && entry.identity == gradleIdentity) 0 else appUid
            PinnedChrootEntry(entry.path, entry.identity, owner, entry.links, entry.size, entry)
        }

        assertThrows(ChrootGradleAccessRequired::class.java) { manager.changes(instance, null, enabled) }
        val pending = manager.changes(instance, null, enabled, deferPrivateHome = true).single()
        assertEquals(receipt, pending.file)
        pending.write(pending.after)
        assertEquals("pending\n${instance.homeMarker()}", receipt.readText())
        assertArrayEquals(propertiesBefore, properties.readBytes())
        assertArrayEquals(customBefore, custom.readBytes())

        guestOwned = false
        val conflict = assertThrows(MobileBuildInitScriptConflict::class.java) {
            manager.changes(instance, mounted, enabled)
        }
        assertTrue(conflict.message.orEmpty().contains("init script"))
        assertArrayEquals(propertiesBefore, properties.readBytes())
        assertArrayEquals(customBefore, custom.readBytes())
        assertEquals("pending\n${instance.homeMarker()}", receipt.readText())

        val disabled = enabled.copy(enabled = false)
        manager.changes(instance, null, disabled).forEach { it.write(it.after) }
        assertEquals("", receipt.readText())
        assertTrue(manager.changes(instance, mounted, disabled).isEmpty())
        assertArrayEquals(propertiesBefore, properties.readBytes())
        assertArrayEquals(customBefore, custom.readBytes())
    }

    @Test
    fun replacingTheGuestDirectoryDuringPublicationCannotRedirectAnAppWrite() {
        val files = temporary.newFolder()
        val home = mobileHome(files, instance)
        val gradle = File(home, ".gradle").also { assertTrue(it.mkdir()) }
        val properties = File(gradle, "gradle.properties").also { it.writeText("user=preserved") }
        File(gradle, "init.d").mkdir()
        File(gradle, "init.d/${MobileBuildGradleFiles.INIT_SCRIPT_NAME}").writeText(MobileBuildGradleFiles.INIT_SCRIPT)
        val outside = temporary.newFolder()
        val sentinel = File(outside, "gradle.properties").also { it.writeText("user=preserved") }
        var swap = false
        val manager = ChrootMobileBuildHomes(files, uid(files)) { file, directory ->
            val fd = openHostChrootEntry(file, directory)
            if (swap && Files.isSameFile(fd.path.toPath(), properties.toPath())) {
                swap = false
                Files.move(gradle.toPath(), File(home, ".old-gradle").toPath())
                Files.createSymbolicLink(gradle.toPath(), outside.toPath())
            }
            fd
        }
        val change = manager.changes(instance, null, enabled).single { it.file == properties }
        swap = true
        change.write(change.after)
        assertThrows(IOException::class.java) { change.verifyApplied() }
        assertThrows(IOException::class.java) { change.rollback() }
        assertEquals("user=preserved", sentinel.readText())
        assertEquals(listOf("gradle.properties"), outside.list()!!.toList())
    }

    private fun mobileHome(files: File, instance: ChrootInstance): File {
        for (name in listOf("chroot-home", "chroot-dns")) {
            val directory = File(files, "$name/${instance.id}")
            assertTrue(directory.mkdirs())
            File(directory, ".instance").writeText(instance.homeMarker())
        }
        return File(files, "chroot-home/${instance.id}")
    }

    @Test
    fun firstCapturePreparesTheSameOutputDirectoryUsedByAppCleanupAndReusesIt() {
        val files = temporary.newFolder()
        val output = prepareChrootToolOutputDirectory(files, uid(files))
        assertEquals(File(files, "aicode/tool-output"), output)
        assertTrue(Files.isDirectory(output.toPath(), NOFOLLOW_LINKS))
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(output.toPath(), NOFOLLOW_LINKS))
        val saved = File(output, "previous.log").apply { writeText("kept") }
        val inode = Files.getAttribute(output.toPath(), "unix:ino", NOFOLLOW_LINKS)
        assertEquals(output, prepareChrootToolOutputDirectory(files, uid(files)))
        assertEquals(inode, Files.getAttribute(output.toPath(), "unix:ino", NOFOLLOW_LINKS))
        assertEquals("kept", saved.readText())
        assertFalse(File(files, "chroot-home").exists())
    }

    @Test
    fun chrootMenuIsOneExecutableFromBundledAssetsAndNeverReplacesTheProotEntry() {
        val files = temporary.newFolder()
        val assets = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        val proot = File(files, "aicode/bin/aicode").apply { parentFile.mkdirs(); writeText("proot") }
        val bundle = ChrootEnvironmentTool { File(assets, it).readText() }
        val entry = File(files, "aicode/bin/chroot/aicode")
        bundle.prepare(files, uid(files))
        val script = entry.readText()
        assertTrue(script.startsWith("#!/bin/sh\n"))
        assertTrue(script.contains("install_scenario_node()"))
        assertTrue(script.contains("chroot_android_install()"))
        assertTrue(script.contains("chroot_mirror_menu()"))
        assertTrue(script.contains("chroot_gradle()"))
        assertTrue(script.contains("--first-run"))
        assertFalse(script.contains("provision.sh"))
        assertTrue(entry.canExecute())
        val inode = Files.getAttribute(entry.toPath(), "unix:ino")
        bundle.prepare(files, uid(files))
        assertEquals(inode, Files.getAttribute(entry.toPath(), "unix:ino"))
        entry.appendText("stale")
        bundle.prepare(files, uid(files))
        assertEquals(script, entry.readText())
        assertEquals("proot", proot.readText())
        assertEquals(listOf("aicode"), entry.parentFile.list()!!.toList())
        assertEquals(0, ProcessBuilder("/bin/sh", "-n", entry.path).inheritIO().start().waitFor())
    }

    @Test
    fun partialAssetReadOrSymlinkNeverDestroysThePreviousEntryOrWritesOutsideBin() {
        for (part in listOf("bin", "bin/chroot", "bin/chroot/aicode")) {
            val files = temporary.newFolder()
            val target = temporary.newFolder()
            val entry = File(files, "aicode/$part").apply { parentFile.mkdirs() }
            Files.createSymbolicLink(entry.toPath(), target.toPath())
            assertThrows(IOException::class.java) { ChrootEnvironmentTool { "true" }.prepare(files, uid(files)) }
            assertTrue(target.list()!!.isEmpty())
        }
        val files = temporary.newFolder()
        val entry = File(files, "aicode/bin/chroot/aicode").apply { parentFile.mkdirs(); writeText("previous") }
        assertThrows(IOException::class.java) {
            ChrootEnvironmentTool { if (it.endsWith("android.sh")) throw IOException("missing asset") else "true" }.prepare(files, uid(files))
        }
        assertEquals("previous", entry.readText())
    }

    @Test
    fun hostConfigAndOutputRejectSymlinksAndFilesWithoutChangingTheirTargets() {
        for (name in listOf("aicode", "aicode/tool-output")) {
            for (symbolic in listOf(false, true)) {
                val root = temporary.newFolder()
                val target = temporary.newFolder()
                val sentinel = File(target, "private").apply { writeText("preserved") }
                val entry = File(root, name)
                if (entry.parentFile != root) assertTrue(entry.parentFile.mkdir())
                if (symbolic) Files.createSymbolicLink(entry.toPath(), target.toPath()) else entry.writeText("ordinary file")
                assertThrows(IOException::class.java) { prepareChrootToolOutputDirectory(root, uid(root)) }
                assertEquals("preserved", sentinel.readText())
                assertEquals(listOf("private"), target.list()!!.toList())
                if (symbolic) assertTrue(Files.isSymbolicLink(entry.toPath())) else assertEquals("ordinary file", entry.readText())
            }
        }
    }

    @Test
    fun foreignOwnerAndSymlinkedAncestorAreRejectedBeforeCreatingDirectories() {
        val files = temporary.newFolder()
        assertThrows(IOException::class.java) { prepareChrootToolOutputDirectory(files, uid(files) + 1) }
        val alias = File(temporary.root, "alias")
        Files.createSymbolicLink(alias.toPath(), files.toPath())
        assertThrows(IOException::class.java) { prepareChrootToolOutputDirectory(alias, uid(files)) }
        assertFalse(File(files, "aicode").exists())
        assertFalse(File(files, ".aicode").exists())
    }
}

internal fun openHostChrootEntry(file: File, directory: Boolean): PinnedChrootEntry {
    val proc = File("/proc/self/fd")
    fun matchingDescriptors() = proc.listFiles().orEmpty().filterTo(mutableSetOf()) {
        runCatching { Files.isSameFile(it.toPath(), file.toPath()) }.getOrDefault(false)
    }
    val before = matchingDescriptors()
    val channel = FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS)
    try {
        val descriptor = (matchingDescriptors() - before).single()
        val attributes = Files.readAttributes(descriptor.toPath(), "unix:isDirectory,isRegularFile,dev,ino,uid,nlink,size")
        if (attributes[if (directory) "isDirectory" else "isRegularFile"] != true) throw IOException("Unexpected fixture entry type")
        fun number(key: String) = (attributes.getValue(key) as Number).toLong()
        return PinnedChrootEntry(descriptor, ChrootFileIdentity(number("dev"), number("ino")), number("uid").toInt(),
            number("nlink"), number("size"), channel)
    } catch (failure: Throwable) {
        channel.close()
        throw failure
    }
}
