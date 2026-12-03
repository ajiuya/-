package com.aicode.feature.agent.domain.container

import android.content.ContextWrapper
import android.content.res.AssetManager
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import com.aicode.feature.settings.data.repository.ExecutionMode
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.nio.file.Files

/**
 * 重置容器时 rootfs 的删除行为。
 *
 * 回归点：重置曾在主线程递归删除 rootfs，装满工具的容器有十万级 inode，界面冻结几十秒直到 ANR。
 * 现在删除在 IO 线程进行并回报进度；标记文件先删，中途进程被杀不会留下「标记有效、内容残缺」的容器。
 */
class ContainerInstallerResetTest {

    private val root = File(System.getProperty("java.io.tmpdir"), "installer-test-${System.nanoTime()}")
    private val filesDir = File(root, "files").apply { mkdirs() }
    private val cacheDir = File(root, "cache").apply { mkdirs() }
    private val context = FakeContext(filesDir, cacheDir)
    private val osDetector = ContainerOsDetector(context)
    private val installer = ContainerInstaller(context, osDetector)

    @After
    fun tearDown() {
        unmockkObject(installer)
        root.deleteRecursively()
    }

    @Test
    fun resetRootfs_内置容器_返回时目录已彻底删除() = runTest {
        val rootfs = fakeRootfs(File(filesDir, "rootfs"), ".installed")

        installer.resetRootfs(ContainerProfile.BUILTIN_ALPINE)

        assertFalse("重置返回时 rootfs 必须已删完", rootfs.exists())
        assertFalse(installer.isInstalled())
    }

    @Test
    fun resetRootfs_回报已删条目数() = runTest {
        fakeRootfs(File(filesDir, "rootfs"), ".installed")
        val reported = mutableListOf<Int>()

        installer.resetRootfs(ContainerProfile.BUILTIN_ALPINE) { reported += it }

        // rootfs 本身 + usr + usr/bin + busybox；安装标记在删除前先删，不计入
        assertEquals(4, reported.last())
    }

    @Test
    fun resetRootfs_自定义容器_只删自己的目录并清系统缓存() = runTest {
        val custom = localProfile("custom-1")
        val customRootfs = fakeRootfs(File(filesDir, "rootfs_custom-1"), ".installed_custom")
        val builtinRootfs = fakeRootfs(File(filesDir, "rootfs"), ".installed")
        osDetector.cacheOs("custom-1", "ubuntu")

        installer.resetRootfs(custom)

        assertFalse(customRootfs.exists())
        assertTrue("不能连带动到内置 rootfs", builtinRootfs.exists())
        assertNull("rootfs 已删，系统识别缓存要一起失效", osDetector.cachedOs("custom-1"))
    }

    @Test
    fun resetRootfs_远程SSH容器_不碰同名本地目录() = runTest {
        val remote = ContainerProfile(
            id = "custom-2",
            name = "远程",
            rootfsSource = RootfsSource.RemoteSsh("conn-1", "/home/u/workspace"),
            shellPath = null,
            isBuiltin = false,
            mode = ExecutionMode.REMOTE_SSH
        )
        val strayDir = fakeRootfs(File(filesDir, "rootfs_custom-2"), ".installed_custom")

        installer.resetRootfs(remote)

        assertTrue("远程 profile 无本地 rootfs，不应删任何本地目录", strayDir.exists())
    }

    @Test
    fun resetRootfs_目录不存在时静默返回() = runTest {
        installer.resetRootfs(localProfile("custom-3"))

        assertFalse(File(filesDir, "rootfs_custom-3").exists())
    }

    @Test
    fun resetRootfs_不跟随符号链接删到链接目标() = runTest {
        val outside = File(root, "outside").apply { mkdirs() }
        val keep = File(outside, "important.txt").apply { writeText("keep me") }
        val rootfs = fakeRootfs(File(filesDir, "rootfs"), ".installed")
        Files.createSymbolicLink(File(rootfs, "mnt").toPath(), outside.toPath())

        installer.resetRootfs(ContainerProfile.BUILTIN_ALPINE)

        assertFalse(rootfs.exists())
        assertTrue("符号链接指向的目录不能被跟着删掉", outside.exists())
        assertEquals("keep me", keep.readText())
    }

    @Test
    fun prootTmpDirFor_按容器隔离_重置内置不影响自定义容器的临时目录() = runTest {
        val custom = localProfile("custom-4")
        fakeRootfs(File(filesDir, "rootfs_custom-4"), ".installed_custom")
        File(filesDir, "rootfs_custom-4/tmp").mkdirs()
        fakeRootfs(File(filesDir, "rootfs"), ".installed")
        File(filesDir, "rootfs/tmp").mkdirs()

        installer.resetRootfs(ContainerProfile.BUILTIN_ALPINE)

        // PROOT_TMP_DIR 曾固定取内置 rootfs 的 tmp，重置内置容器会让所有容器报 can't canonicalize。
        val customTmp = installer.prootTmpDirFor(custom)
        assertEquals(File(filesDir, "rootfs_custom-4/tmp"), customTmp)
        assertTrue("自定义容器的 PROOT_TMP_DIR 不能随内置容器重置而消失", customTmp.isDirectory)
    }

    @Test
    fun chrootProfileCannotUseProotInstallResetDeleteOrPaths() = runTest {
        val profile = localProfile("chroot-1").copy(localRuntime = LocalContainerRuntime.CHROOT)
        val stray = fakeRootfs(File(filesDir, "rootfs_chroot-1"), ".installed_custom")
        val builtin = fakeRootfs(File(filesDir, "rootfs"), ".installed")
        osDetector.cacheOs(profile.id, "alpine")
        val progress = mutableListOf<Int>()

        suspend fun rejected(block: suspend () -> Unit) {
            try {
                block()
                throw AssertionError("CHROOT entered the PRoot lifecycle")
            } catch (_: IllegalArgumentException) {
                assertTrue(stray.isDirectory)
                assertTrue(builtin.isDirectory)
                assertEquals("alpine", osDetector.cachedOs(profile.id))
            }
        }

        assertFalse(installer.isInstalledFor(profile))
        rejected { installer.rootfsDirFor(profile) }
        rejected { installer.prootTmpDirFor(profile) }
        rejected { installer.installRootfsIfNeed(profile) }
        rejected { installer.resetRootfs(profile) { progress += it } }
        rejected { installer.deleteCustomRootfs(profile) { progress += it } }
        rejected { installer.resetRootfs(profile.copy(isBuiltin = true)) }
        assertTrue(progress.isEmpty())
    }

    @Test
    fun installationCleanupAndPublicationHoldOneDirectoryUntilTheNewSourceIsPublished() = runBlocking {
        val old = localProfile("replace").copy(rootfsSource = RootfsSource.Asset("old.bin"))
        val replacement = old.copy(rootfsSource = RootfsSource.Asset("new.bin"))
        val other = localProfile("unrelated")
        fakeRootfs(installer.rootfsDirFor(other), ".installed_custom")
        val current = AtomicReference(old)
        val events = CopyOnWriteArrayList<String>()
        val writerEntered = CompletableDeferred<Unit>()
        val releaseWriter = CompletableDeferred<Unit>()
        val publicationEntered = CompletableDeferred<Unit>()
        val releasePublication = CompletableDeferred<Unit>()
        mockkObject(installer)
        every { installer.ASSET_DIR } returns "fixture"
        every { context.assets.open("fixture/old.bin") } answers { ByteArrayInputStream(fakeArchive()) }
        val installing = async(Dispatchers.Default) {
            installer.installRootfsIfNeed(old) { progress ->
                if (progress is ContainerInitState.ExtractingRootfs) {
                    events += "old-write"
                    writerEntered.complete(Unit)
                    runBlocking { withTimeout(5_000) { releaseWriter.await() } }
                }
            }
        }
        var staleChecks = 0
        try {
            withTimeout(5_000) { writerEntered.await() }
            osDetector.cacheOs(old.id, "old-fixture-os")
            val cleanupChecks = AtomicInteger()
            val replacing = async(start = CoroutineStart.UNDISPATCHED) {
                installer.replaceCustomRootfs(old, checkSource = {
                    assertEquals(old, current.get())
                    if (cleanupChecks.incrementAndGet() == 1) {
                        assertTrue(installer.isInstalledFor(old))
                        assertEquals("old-fixture-os", osDetector.cachedOs(old.id))
                    }
                }, onProgress = {
                    events += "cleanup"
                }) {
                    assertFalse(installer.rootfsDirFor(old).exists())
                    assertFalse(installer.isInstalledFor(old))
                    assertNull(osDetector.cachedOs(old.id))
                    events += "publication-enter"
                    publicationEntered.complete(Unit)
                    releasePublication.await()
                    current.set(replacement)
                    events += "publication-exit"
                }
            }
            assertFalse(publicationEntered.isCompleted)
            assertTrue(File(installer.rootfsDirFor(old), "fixture.txt").isFile)
            releaseWriter.complete(Unit)
            withTimeout(5_000) { installing.await(); publicationEntered.await() }
            val stale = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    installer.installRootfsIfNeed(old, checkSource = {
                        staleChecks++
                        events += "stale-check"
                        if (current.get() != old) throw CancellationException("Fixture source was replaced")
                    })
                }.exceptionOrNull()
            }
            assertTrue(withTimeout(5_000) { installer.withInstalledRootfs(other, {}, {}) })
            assertEquals(0, staleChecks)
            assertFalse(stale.isCompleted)
            releasePublication.complete(Unit)
            withTimeout(5_000) { replacing.await() }
            assertTrue(withTimeout(5_000) { stale.await() } is CancellationException)
            assertEquals(1, staleChecks)
            assertEquals(listOf("old-write", "cleanup", "publication-enter", "publication-exit", "stale-check"), events)
            assertFalse(installer.rootfsDirFor(old).exists())
        } finally {
            releaseWriter.complete(Unit)
            releasePublication.complete(Unit)
            withTimeout(5_000) { installing.await() }
        }
    }

    @Test
    fun installedRepairAndFinalizationExcludeEverySameDirectoryMutation() = runBlocking {
        val custom = localProfile("locked")
        val cases: List<Pair<ContainerProfile, suspend () -> Unit>> = listOf(
            ContainerProfile.BUILTIN_ALPINE to { installer.installRootfsIfNeed() },
            ContainerProfile.BUILTIN_ALPINE to { installer.installRootfsIfNeed(ContainerProfile.BUILTIN_ALPINE) },
            ContainerProfile.BUILTIN_ALPINE to { installer.resetBuiltinRootfs() },
            ContainerProfile.BUILTIN_ALPINE to { installer.resetRootfs(ContainerProfile.BUILTIN_ALPINE) },
            custom to { installer.installRootfsIfNeed(custom) },
            custom to { installer.deleteCustomRootfs(custom) },
            custom to { installer.resetRootfs(custom) }
        )
        for ((profile, mutate) in cases) {
            val marker = if (profile.isBuiltin) ".installed" else ".installed_custom"
            val rootfs = fakeRootfs(installer.rootfsDirFor(profile), marker)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val owner = async {
                installer.withInstalledRootfs(profile, {}, {
                    entered.complete(Unit)
                    release.await()
                    assertTrue(rootfs.isDirectory)
                    assertTrue(File(rootfs, marker).exists())
                })
            }
            withTimeout(5_000) { entered.await() }
            val blocked = async(start = CoroutineStart.UNDISPATCHED) { mutate() }
            try {
                val other = localProfile("other-${profile.id}")
                fakeRootfs(installer.rootfsDirFor(other), ".installed_custom")
                assertTrue(withTimeout(5_000) { installer.withInstalledRootfs(other, {}, {}) })
                assertFalse(blocked.isCompleted)
                assertTrue(rootfs.isDirectory)
            } finally {
                release.complete(Unit)
            }
            withTimeout(5_000) { assertTrue(owner.await()); blocked.await() }
        }
    }

    @Test
    fun installedFastPathRechecksTheSourceAfterWaitingAndDoesNotRepairAReplacedRootfs() = runBlocking {
        val profile = localProfile("fast-path")
        val rootfs = fakeRootfs(installer.rootfsDirFor(profile), ".installed_custom")
        val packageJson = File(rootfs, "usr/share/nodejs/glob/package.json").apply {
            parentFile.mkdirs()
            writeText("dist/cjs/src/index.js")
        }
        val publicationEntered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val current = AtomicReference(profile)
        val replacing = async {
            installer.replaceCustomRootfs(profile, {}, {}) {
                fakeRootfs(rootfs, ".installed_custom")
                packageJson.parentFile.mkdirs()
                packageJson.writeText("dist/cjs/src/index.js")
                publicationEntered.complete(Unit)
                release.await()
                current.set(profile.copy(env = mapOf("REV" to "new")))
            }
        }
        withTimeout(5_000) { publicationEntered.await() }
        val finalizations = AtomicInteger()
        val fastPath = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                installer.withInstalledRootfs(profile, {
                    if (current.get() != profile) throw CancellationException("Fixture source changed")
                }) { finalizations.incrementAndGet() }
            }.exceptionOrNull()
        }
        release.complete(Unit)
        withTimeout(5_000) { replacing.await() }
        assertTrue(withTimeout(5_000) { fastPath.await() } is CancellationException)
        assertEquals(0, finalizations.get())
        assertEquals("dist/cjs/src/index.js", packageJson.readText())
    }

    private fun fakeArchive(): ByteArray = ByteArrayOutputStream().use { bytes ->
        GZIPOutputStream(bytes).use { gzip ->
            TarArchiveOutputStream(gzip).use { tar ->
                val payload = "fake container content".toByteArray()
                val entry = TarArchiveEntry("fixture.txt").apply { size = payload.size.toLong() }
                tar.putArchiveEntry(entry)
                tar.write(payload)
                tar.closeArchiveEntry()
            }
        }
        bytes.toByteArray()
    }

    private fun localProfile(id: String) = ContainerProfile(
        id = id,
        name = id,
        rootfsSource = RootfsSource.LocalFile("file:///tmp/$id.tar.gz"),
        shellPath = null,
        isBuiltin = false
    )

    /** 造一个有层级的假 rootfs，含安装标记。 */
    private fun fakeRootfs(dir: File, marker: String): File {
        File(dir, "usr/bin").mkdirs()
        File(dir, "usr/bin/busybox").writeText("bin")
        File(dir, marker).writeText("alpine-3.21.3-v6")
        return dir
    }

    /**
     * 已发布出去的标记值必须继续被认作「已安装」。
     *
     * 回归点：`INSTALL_VERSION` 是**重装触发器**，值一变，所有已装用户下次进容器就会被整体清空重装——
     * 容器里 `apk add` 装的包、初始化菜单装的 Android / Flutter SDK、JDK 全没，且清理前没有任何预警。
     * 这里刻意把标记字面量写死，就是为了让「顺手把标记跟着 assets 的 Alpine 版本一起 +1」这种改动
     * 在单测阶段就被拦住。若确实要强制重装，请连同本测试一起改，并在发版说明里写明用户代价。
     */
    @Test
    fun 已发布的安装标记必须继续被认作已安装() {
        val rootfs = File(filesDir, "rootfs").apply { mkdirs() }
        File(rootfs, ".installed").writeText("alpine-3.21.3-v6")

        assertTrue("改了 INSTALL_VERSION 会让所有老用户被静默清空重装", installer.isInstalled())
    }

    private class FakeContext(private val files: File, private val cache: File) : ContextWrapper(null) {
        private val fakeAssets = mockk<AssetManager> {
            every { list(any()) } returns emptyArray()
            every { open(any()) } throws IOException("No asset outside the fixture")
        }
        override fun getAssets(): AssetManager = fakeAssets
        override fun getFilesDir(): File = files
        override fun getCacheDir(): File = cache
    }
}
