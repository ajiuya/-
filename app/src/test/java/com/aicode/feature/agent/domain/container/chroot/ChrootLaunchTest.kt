package com.aicode.feature.agent.domain.container.chroot

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootLaunchTest {
    private val instanceId = "0123456789abcdef01234567"
    private val launchId = "89abcdef0123456789abcdef"
    private val root = ChrootFileIdentity(65098, 8525637)

    private fun freeze(
        token: ByteArray = ByteArray(32) { (it + 1).toByte() },
        owner: String = "chat:session-one:call-one",
        identity: ChrootAppIdentity = ChrootAppIdentity(10445, 10445, listOf(3003)),
        cwd: String = "/root/workspace",
        argv: List<String> = listOf("/bin/sh", "-c", "printf done"),
        env: List<String> = listOf("HOME=/root", "PATH=/bin:/usr/bin"),
        mounts: List<ChrootMount> = emptyList(),
        leaseMs: Int = 15000,
        timeoutMs: Int = 120000,
        ioMode: ChrootIoMode = ChrootIoMode.STDIO,
        reviewedFile: ChrootReviewedFile? = null,
        reviewedHostDirectory: Boolean = false
    ) = ChrootLaunch.freeze(
        instanceId, launchId, owner, token, root, identity, ioMode,
        leaseMs, timeoutMs, cwd, argv, env, mounts,
        reviewedFile = reviewedFile, reviewedHostDirectory = reviewedHostDirectory
    )

    private fun rejects(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected rejected launch")
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun DataInputStream.string(): String = ByteArray(readInt()).also(::readFully).toString(Charsets.UTF_8)

    @Test
    fun encodesTheNativeWireLayoutWithoutImplicitPadding() {
        val launch = freeze()
        DataInputStream(ByteArrayInputStream(launch.payload())).use { input ->
            val token = ByteArray(32).also(input::readFully)
            assertArrayEquals(launch.token(), token)
            assertEquals(10445, input.readInt())
            assertEquals(10445, input.readInt())
            assertEquals(1, input.readInt())
            assertEquals(3003, input.readInt())
            assertEquals(0, input.readInt())
            assertEquals(15000, input.readInt())
            assertEquals(120000, input.readInt())
            assertEquals(root.device, input.readLong())
            assertEquals(root.inode, input.readLong())
            assertEquals(instanceId, input.string())
            assertEquals(launchId, input.string())
            assertEquals("chat:session-one:call-one", input.string())
            assertEquals("/root/workspace", input.string())
            assertEquals(3, input.readInt())
            assertEquals(listOf("/bin/sh", "-c", "printf done"), List(3) { input.string() })
            assertEquals(2, input.readInt())
            assertEquals(listOf("HOME=/root", "PATH=/bin:/usr/bin"), List(2) { input.string() })
            assertEquals(0, input.readInt())
            assertEquals(-1, input.read())
        }
    }

    private val reviewedFile = ChrootReviewedFile(
        "/data/user/0/com.moli.debug/cache/chroot-review-fixtures/$instanceId/original.txt",
        ChrootFileIdentity(5, 20), ChrootFileIdentity(5, 21), readOnly = false
    )

    @Test
    fun reviewedFileExtensionFreezesBothIdentitiesAccessModeAndLabel() {
        val ordinary = freeze().payload()
        val launch = freeze(reviewedFile = reviewedFile)
        assertTrue(launch.reviewedFileView)
        assertFalse(launch.reviewedHostDirectory)
        assertEquals("/run/ajiu-reviewed/original.txt", reviewedFile.guestPath)
        assertArrayEquals(ordinary, launch.payload().copyOf(ordinary.size))
        DataInputStream(ByteArrayInputStream(launch.payload(), ordinary.size, launch.payload().size - ordinary.size)).use { input ->
            assertEquals(0x52564631, input.readInt())
            assertEquals(1, input.readInt())
            assertEquals(5L, input.readLong())
            assertEquals(20L, input.readLong())
            assertEquals(5L, input.readLong())
            assertEquals(21L, input.readLong())
            assertEquals(reviewedFile.path, input.string())
            assertEquals(-1, input.read())
        }
        assertFalse(freeze().reviewedFileView)
        for (other in listOf(
            reviewedFile.copy(readOnly = true), reviewedFile.copy(parentIdentity = ChrootFileIdentity(5, 22)),
            reviewedFile.copy(fileIdentity = ChrootFileIdentity(5, 23)), reviewedFile.copy(path = reviewedFile.path + ".other")
        )) assertNotEquals(launch.digest, freeze(reviewedFile = other).digest)
    }

    @Test
    fun reviewedFileAllowsOnlyReadOnlyHostsOrOneUserScopedFixture() {
        val hosts = reviewedFile.copy(path = "/system/etc/hosts", readOnly = true)
        assertTrue(freeze(reviewedFile = hosts).reviewedFileView)
        rejects { freeze(reviewedFile = hosts.copy(readOnly = false)) }
        for (path in listOf(
            "/", "/system/etc/passwd", "/proc/version", "/data/system/settings.xml",
            reviewedFile.path.replace("/user/0/", "/user/1/"),
            reviewedFile.path.replace("com.moli.debug", "com.other"),
            reviewedFile.path.replace("/cache/", "/files/"),
            reviewedFile.path.replace(instanceId, "not-a-nonce"),
            reviewedFile.path + "/child", reviewedFile.path + "/..", reviewedFile.path + "\n"
        )) rejects { freeze(reviewedFile = reviewedFile.copy(path = path)) }
        rejects { freeze(reviewedFile = reviewedFile.copy(fileIdentity = reviewedFile.parentIdentity)) }
        rejects { freeze(reviewedFile = reviewedFile.copy(fileIdentity = ChrootFileIdentity(6, 21))) }
        rejects { freeze(owner = "terminal:one", reviewedFile = reviewedFile) }
        rejects { freeze(owner = "chat:\n", reviewedFile = reviewedFile) }
        rejects { freeze(argv = listOf("/run/ajiu-file-worker"), reviewedFile = reviewedFile) }
    }

    @Test
    fun reviewedHostDirectoryExtensionAppendsExactBigEndianFlagsAfterMounts() {
        for (mounts in listOf(emptyList(), listOf(phoneMount("Notes", 3)))) {
            val ordinary = freeze(mounts = mounts)
            val launch = freeze(mounts = mounts, reviewedHostDirectory = true)
            val prefix = ordinary.payload()
            val payload = launch.payload()
            assertEquals(prefix.size + 8, payload.size)
            assertArrayEquals(prefix, payload.copyOf(prefix.size))
            DataInputStream(ByteArrayInputStream(payload, prefix.size, 8)).use { input ->
                assertEquals(0x48564631, input.readInt())
                assertEquals(1, input.readInt())
                assertEquals(-1, input.read())
            }
            assertTrue(launch.reviewedHostDirectory)
            assertTrue(launch.reviewedFileView)
            assertNull(launch.reviewedFile)
            assertFalse(ordinary.reviewedHostDirectory)
            assertFalse(ordinary.reviewedFileView)
        }
    }

    @Test
    fun reviewedHostDirectoryExtensionIsCoveredByThePayloadDigest() {
        val ordinary = freeze()
        val launch = freeze(reviewedHostDirectory = true)
        val expected = MessageDigest.getInstance("SHA-256").digest(launch.payload())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(expected, launch.digest)
        assertNotEquals(ordinary.digest, launch.digest)
        assertNotEquals(freeze(reviewedFile = reviewedFile).digest, launch.digest)
        assertEquals(launch.digest, freeze(reviewedHostDirectory = true).digest)
    }

    @Test
    fun reviewedHostDirectoryRequiresChatStdioWithoutFileWorkerOrReviewedFile() {
        for (owner in listOf("terminal:one", "plugin:one", "chat:", "chat: ", "chat:\n", "chat:session\t")) {
            rejects { freeze(owner = owner, reviewedHostDirectory = true) }
        }
        rejects { freeze(ioMode = ChrootIoMode.PTY, reviewedHostDirectory = true) }
        rejects { freeze(argv = listOf("/run/ajiu-file-worker"), reviewedHostDirectory = true) }
        rejects { freeze(reviewedFile = reviewedFile, reviewedHostDirectory = true) }
    }

    @Test
    fun copiesAllCallerOwnedCollectionsAndTokenBytes() {
        val groups = mutableListOf(3003)
        val args = mutableListOf("/bin/sh", "")
        val env = mutableListOf("PATH=/bin")
        val mounts = mutableListOf<ChrootMount>()
        val token = ByteArray(32) { 1 }
        val launch = freeze(token, identity = ChrootAppIdentity(10445, 10445, groups), argv = args, env = env, mounts = mounts)
        val encoded = launch.payload()
        groups.clear()
        args[0] = "changed"
        env.clear()
        token.fill(0)
        launch.payload().fill(0)
        launch.token().fill(0)
        assertArrayEquals(encoded, launch.payload())
        assertEquals(listOf(3003), launch.appIdentity.groups)
        assertEquals(listOf("/bin/sh", ""), launch.argv)
        assertEquals(listOf("PATH=/bin"), launch.environment)
    }

    @Test
    fun payloadDigestChangesForOwnerArgvOrEnvironmentChanges() {
        val original = freeze()
        assertNotEquals(original.digest, freeze(owner = "chat:other:call").digest)
        assertNotEquals(original.digest, freeze(argv = listOf("/bin/true")).digest)
        assertNotEquals(original.digest, freeze(env = listOf("PATH=/usr/bin")).digest)
        assertEquals(original.digest, freeze().digest)
    }

    @Test
    fun rejectsRootIdentityAndForeignOrPrivilegedSupplementaryGroups() {
        for (uid in listOf(0, 1000, 9999)) rejects { ChrootAppIdentity(uid, uid, emptyList()) }
        rejects { ChrootAppIdentity(10445, 10446, emptyList()) }
        for (group in listOf(0, 1, 1000, 1001, 1010, 2000, 3004, 10446, 20446)) {
            rejects { ChrootAppIdentity(10445, 10445, listOf(group)) }
        }
        rejects { ChrootAppIdentity(10445, 10445, listOf(3003, 3003)) }
        assertEquals(6, ChrootAppIdentity(10445, 10445, listOf(1079, 3003, 9997, 20445, 50445, 99909997)).groups.size)
    }

    @Test
    fun rejectsMalformedTokensOwnerEnvironmentAndGuestPaths() {
        rejects { freeze(token = ByteArray(32)) }
        rejects { freeze(token = ByteArray(31) { 1 }) }
        rejects { freeze(owner = "") }
        rejects { freeze(owner = "x".repeat(513)) }
        rejects { freeze(env = listOf("PATH=/bin", "PATH=/usr/bin")) }
        rejects { freeze(env = listOf("1KEY=value")) }
        rejects { freeze(env = listOf("NOT_AN_ASSIGNMENT")) }
        rejects { freeze(argv = listOf("")) }
        rejects { freeze(argv = listOf("/bin/sh\u0000extra")) }
        rejects { freeze(argv = emptyList()) }
        for (path in listOf("relative", "/root/../etc", "/root//workspace", "/root/./workspace", "/root/")) {
            rejects { freeze(cwd = path) }
        }
        rejects { freeze(leaseMs = 4999) }
        rejects { freeze(timeoutMs = 1800001) }
    }

    @Test
    fun argumentAndEnvironmentLimitsApplyToEncodedBytes() {
        val body = "界".repeat(21_844)
        val argument = body + "\ud800\udc00"
        val variable = "KEY=$body"
        val launch = freeze(argv = listOf("/bin/sh", "", argument), env = listOf(variable))
        assertEquals(argument, launch.argv.last())
        assertEquals(variable, launch.environment.single())
        rejects { freeze(argv = listOf("/bin/sh", argument + "x")) }
        rejects { freeze(env = listOf(variable + "x")) }
        rejects { freeze(env = listOf("KEY=\u0000")) }
        org.junit.Assert.assertThrows(java.nio.charset.CharacterCodingException::class.java) {
            freeze(env = listOf("KEY=\udfff"))
        }
    }

    @Test
    fun rejectsMalformedUnicodeAndPayloadBeyondFrameBudget() {
        try {
            freeze(argv = listOf("/bin/echo", "\ud800"))
            throw AssertionError("Malformed UTF-16 must not be replaced")
        } catch (_: java.nio.charset.CharacterCodingException) {
        }
        rejects { freeze(argv = listOf("/bin/echo") + List(17) { "x".repeat(65536) }) }
        rejects { freeze(argv = List(257) { "x" }) }
    }

    @Test
    fun enforcesMountTargetsSourceScopeAndReadOnlyConfiguration() {
        val identity = ChrootFileIdentity(65098, 123)
        fun mount(source: String, target: String, readOnly: Boolean = false, kind: ChrootMountKind = ChrootMountKind.DIRECTORY) =
            ChrootMount(kind, readOnly, source, target, identity)
        val home = mount("/data/user/0/com.moli/files/chroot-home/$instanceId", "/root")
        val workspace = mount("/data/user/0/com.moli/files/projects/example", "/root/workspace")
        val docs = mount("/data/user/0/com.moli/files/aicode/docs", "/root/.aicode/docs", true)
        val launch = freeze(mounts = listOf(docs, workspace, home))
        assertEquals(listOf("/root", "/root/workspace", "/root/.aicode/docs"), launch.mounts.map { it.target })
        rejects { freeze(mounts = listOf(home, home)) }
        rejects { freeze(mounts = listOf(mount("/data", "/root"))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.moli", "/root/workspace"))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.moli/files/aicode", "/root/workspace"))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.moli/files/aicode/docs", "/root/.aicode/docs"))) }
        rejects { freeze(mounts = listOf(mount("/system", "/system", true))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.moli/files/aicode", "/root/.aicode"))) }
        rejects { freeze(mounts = listOf(mount("/tmp", "/proc", true))) }
    }

    private fun phoneMount(leaf: String, inode: Long, readOnly: Boolean = true) = ChrootMount(
        ChrootMountKind.DIRECTORY, readOnly, "/storage/emulated/0/Documents/$leaf", "/mnt/host/$leaf",
        ChrootFileIdentity(0x1_0000_0001L, inode)
    )

    @Test
    fun freezesBothPhoneDirectoryModesInTheNativeMountRecords() {
        val ro = phoneMount("Notes", 0x2_0000_0001L)
        val rw = phoneMount("Exports", 0x2_0000_0002L, readOnly = false)
        val requested = mutableListOf(ro, rw)
        val launch = freeze(mounts = requested)
        requested.clear()
        assertEquals(listOf(ro, rw), launch.mounts)
        assertNotEquals(launch.digest, freeze(mounts = listOf(ro, rw.copy(readOnly = true))).digest)
        assertNotEquals(launch.digest, freeze(mounts = listOf(ro, rw.copy(identity = ro.identity.copy(inode = 3)))).digest)

        // The empty launch ends with the same header followed by a 32-bit mount count.
        val headerSize = freeze().payload().size - Int.SIZE_BYTES
        DataInputStream(ByteArrayInputStream(launch.payload())).use { input ->
            assertEquals(headerSize, input.skipBytes(headerSize))
            assertEquals(2, input.readInt())
            for (expected in listOf(ro, rw)) {
                assertEquals(1, input.readInt())
                assertEquals(if (expected.readOnly) 1 else 0, input.readInt())
                assertEquals(expected.identity.device, input.readLong())
                assertEquals(expected.identity.inode, input.readLong())
                assertEquals(expected.source, input.string())
                assertEquals(expected.target, input.string())
            }
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun rootNamedPhoneFolderDoesNotGrantTheHostRoot() {
        for (readOnly in listOf(true, false)) {
            val folder = phoneMount("root", 31, readOnly)
            assertEquals(listOf(folder), freeze(mounts = listOf(folder)).mounts)
            rejects { freeze(mounts = listOf(folder.copy(source = "/"))) }
            rejects { freeze(mounts = listOf(folder.copy(kind = ChrootMountKind.HOST_ROOT_DIRECTORY))) }
            rejects { freeze(mounts = listOf(folder.copy(source = "/", kind = ChrootMountKind.HOST_ROOT_DIRECTORY))) }
        }
    }

    @Test
    fun phoneMountsMustBeDirectoriesWithAnExactTargetAndSourceForTheLaunchingUid() {
        val notes = phoneMount("Notes", 3)
        val secondary = ChrootAppIdentity(1_010_445, 1_010_445, emptyList())
        val userTen = notes.copy(source = "/storage/emulated/10/Documents/Notes")
        assertEquals(listOf(userTen), freeze(identity = secondary, mounts = listOf(userTen)).mounts)
        rejects { freeze(identity = secondary, mounts = listOf(notes)) }
        for (bad in listOf(userTen, notes.copy(kind = ChrootMountKind.FILE),
            notes.copy(target = "/mnt/host/notes"), notes.copy(target = "/mnt/host/Notes/child"),
            notes.copy(target = "/mnt/other/Notes"), notes.copy(source = "/storage/emulated/0/Android/media/Notes"),
            notes.copy(source = "/data/user/0/com.moli/files/projects/Notes"))) {
            rejects { freeze(mounts = listOf(bad)) }
        }
    }

    @Test
    fun freezeEnforcesPhoneFolderBudgetAndDisjointnessWithWorkspace() {
        val eight = (1L..8L).map { phoneMount("Folder$it", it) }
        val workspace = ChrootMount(ChrootMountKind.DIRECTORY, false, "/storage/emulated/0/Projects",
            "/root/workspace", ChrootFileIdentity(7, 99))
        assertEquals(9, freeze(mounts = eight + workspace).mounts.size)
        rejects { freeze(mounts = eight + phoneMount("Folder9", 9)) }
        rejects { freeze(mounts = eight + workspace.copy(source = "/storage/emulated/0/documents")) }
        rejects { freeze(mounts = listOf(workspace.copy(identity = eight.first().identity)) + eight) }
    }

    @Test
    fun toolOutputIsWritableWithoutExposingHostPrivateConfiguration() {
        fun mount(source: String, target: String, readOnly: Boolean = false) =
            ChrootMount(ChrootMountKind.DIRECTORY, readOnly, source, target, ChrootFileIdentity(65098, 123))
        val output = mount("/data/user/0/com.moli/files/aicode/tool-output", "/root/.aicode/tool-output")
        assertEquals(listOf(output), freeze(mounts = listOf(output)).mounts)
        for (source in listOf("/data/user/0/com.moli/files/aicode", "/data/user/0/com.moli/files/aicode/mcp-oauth",
            "/data/user/0/com.moli/files/credentials", "/data/user/0/com.other/files/aicode/tool-output",
            "/data/user/1/com.moli/files/aicode/tool-output")) {
            for (target in listOf("/root", "/root/.aicode", "/root/.aicode/tool-output", "/root/.aicode/mcp-oauth")) {
                rejects { freeze(mounts = listOf(mount(source, target))) }
            }
        }
        for (name in listOf("skills", "agents", "docs", "bin", "lib", "prompts.custom", "git-auth")) {
            val binding = mount("/data/user/0/com.moli/files/aicode/$name", "/root/.aicode/$name")
            rejects { freeze(mounts = listOf(binding)) }
            assertEquals(listOf(binding.copy(readOnly = true)), freeze(mounts = listOf(binding.copy(readOnly = true))).mounts)
        }
    }

    @Test
    fun gitAuthenticationAllowsOnlyItsExactReadOnlyApplicationDirectory() {
        fun mount(source: String, target: String) = ChrootMount(ChrootMountKind.DIRECTORY, true,
            source, target, ChrootFileIdentity(65098, 123))
        val source = "/data/user/0/com.moli/files/aicode/git-auth"
        val target = "/root/.aicode/git-auth"
        val valid = mount(source, target)
        assertEquals(listOf(valid), freeze(mounts = listOf(valid)).mounts)
        rejects { freeze(mounts = listOf(valid.copy(readOnly = false))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.moli/files/aicode", target))) }
        rejects { freeze(mounts = listOf(mount("/data/user/0/com.other/files/aicode/git-auth", target))) }
        rejects { freeze(mounts = listOf(mount(source, "$target/child"))) }
        rejects { freeze(mounts = listOf(mount(source, "/root/.aicode/credentials"))) }
    }

    @Test
    fun diagnosticStringDoesNotExposeArgumentsEnvironmentOrOwner() {
        val launch = freeze(owner = "private-owner", argv = listOf("/bin/echo", "private-argument"), env = listOf("TOKEN=private-value"))
        assertFalse(launch.toString().contains("private-"))
        assertTrue(launch.toString().contains("argc=2"))
    }
}
