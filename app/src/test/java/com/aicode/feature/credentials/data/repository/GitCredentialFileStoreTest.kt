package com.aicode.feature.credentials.data.repository

import com.aicode.feature.credentials.domain.model.GitCredential
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths
import java.nio.file.StandardOpenOption.READ
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/** All credential values and filesystem objects in this suite are synthetic fixtures. */
class GitCredentialFileStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun freshReadCreatesPrivateEmptyCanonicalFileAndExactRelativeLegacyAlias() {
        val fixture = fixture()
        // An application filesDir need not itself be mode 0700.
        Files.setPosixFilePermissions(fixture.root.toPath(), permissions("rwxr-xr-x"))

        assertTrue(fixture.store.read().isEmpty())
        assertTrue(fixture.canonical.isFile)
        assertEquals(0L, fixture.canonical.length())
        assertEquals(permissions("rwx------"), Files.getPosixFilePermissions(fixture.directory.toPath()))
        assertPrivateFile(fixture.canonical, "rw-------")
        assertLegacyAlias(fixture)
        assertTrue(fixture.store.read().isEmpty())
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun legacyPlainAndReverseBase64MigrateSynchronouslyIncludingEmptyLegacyFile() {
        val expected = listOf(credential())
        val plain = "https://fixture-user:fixture-value@git.example.invalid\n"
        val sources = listOf(plain.toByteArray(Charsets.UTF_8), reverseBase64(plain), byteArrayOf())

        sources.forEachIndexed { index, bytes ->
            val fixture = fixture()
            privateFile(fixture.legacy, bytes)
            val migrated = if (index == 2) emptyList() else expected

            assertEquals(migrated, fixture.store.read())
            assertEquals(migrated, GitCredentialFileCodec.decode(Files.readAllBytes(fixture.canonical.toPath())))
            assertPrivateFile(fixture.canonical, "rw-------")
            assertLegacyAlias(fixture)
            assertEquals(migrated, reopened(fixture).read())
            assertNoTemporaryFiles(fixture)
        }
    }

    @Test
    fun publishedEmptyCanonicalFileNeverResurrectsLegacyRowsAfterInterruptedMigration() {
        val plain = "https://fixture-user:fixture-value@git.example.invalid\n"
        listOf(plain.toByteArray(Charsets.UTF_8), reverseBase64(plain)).forEach { oldBytes ->
            val fixture = fixture()
            // Simulate a crash after canonical publication and before replacing the old regular file.
            privateFile(fixture.canonical, byteArrayOf())
            privateFile(fixture.legacy, oldBytes)
            val canonicalIdentity = identity(fixture.canonical)

            assertTrue(fixture.store.read().isEmpty())
            assertEquals(canonicalIdentity, identity(fixture.canonical))
            assertEquals(0L, fixture.canonical.length())
            assertLegacyAlias(fixture)
            assertTrue(reopened(fixture).read().isEmpty())
        }
    }

    @Test
    fun malformedLegacyDataFailsClosedWithoutPublishingOrOverwritingItsSource() {
        val fixture = fixture()
        val malformed = "invalid synthetic credential data".toByteArray(Charsets.UTF_8)
        privateFile(fixture.legacy, malformed)
        val legacyIdentity = identity(fixture.legacy)

        assertThrows(IOException::class.java) { fixture.store.read() }
        assertThrows(IOException::class.java) { fixture.store.write(listOf(credential())) }

        assertFalse(Files.exists(fixture.canonical.toPath(), NOFOLLOW_LINKS))
        assertFalse(Files.isSymbolicLink(fixture.legacy.toPath()))
        assertEquals(legacyIdentity, identity(fixture.legacy))
        assertArrayEquals(malformed, Files.readAllBytes(fixture.legacy.toPath()))
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun corruptCanonicalDataNeverFallsBackToValidLegacyOrAcceptsWrite() {
        val fixture = fixture()
        val malformed = "invalid synthetic canonical data".toByteArray(Charsets.UTF_8)
        val oldBytes = "https://fixture-user:fixture-value@git.example.invalid\n".toByteArray(Charsets.UTF_8)
        privateFile(fixture.canonical, malformed)
        privateFile(fixture.legacy, oldBytes)
        val canonicalIdentity = identity(fixture.canonical)
        val legacyIdentity = identity(fixture.legacy)

        assertThrows(IOException::class.java) { fixture.store.read() }
        assertThrows(IOException::class.java) { fixture.store.write(listOf(credential())) }
        assertThrows(IOException::class.java) { reopened(fixture).read() }

        assertEquals(canonicalIdentity, identity(fixture.canonical))
        assertEquals(legacyIdentity, identity(fixture.legacy))
        assertArrayEquals(malformed, Files.readAllBytes(fixture.canonical.toPath()))
        assertArrayEquals(oldBytes, Files.readAllBytes(fixture.legacy.toPath()))
        assertFalse(Files.isSymbolicLink(fixture.legacy.toPath()))
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun writesAndDeletionReplaceOnlyTheChildWhileNextReadAndAliasSeeLatestValues() {
        val fixture = fixture()
        fixture.store.read()
        val directoryIdentity = identity(fixture.directory)
        val first = listOf(credential())
        fixture.store.write(first)
        val second = listOf(credential().copy(username = "replacement-user", token = "replacement-fixture"))

        // An already-open reader retains the old complete file when the pathname is replaced.
        FileChannel.open(fixture.canonical.toPath(), READ, NOFOLLOW_LINKS).use { previous ->
            val previousIdentity = identity(fixture.canonical)
            fixture.store.write(second)
            assertNotEquals(previousIdentity, identity(fixture.canonical))
            assertEquals(first, GitCredentialFileCodec.decode(readChannel(previous)))
        }
        assertEquals(second, fixture.store.read())
        assertEquals(second, reopened(fixture).read())
        assertEquals(second, GitCredentialFileCodec.decode(Files.readAllBytes(fixture.legacy.toPath())))

        FileChannel.open(fixture.canonical.toPath(), READ, NOFOLLOW_LINKS).use { previous ->
            val previousIdentity = identity(fixture.canonical)
            fixture.store.write(emptyList())
            assertNotEquals(previousIdentity, identity(fixture.canonical))
            assertEquals(second, GitCredentialFileCodec.decode(readChannel(previous)))
        }
        assertTrue(fixture.store.read().isEmpty())
        assertTrue(reopened(fixture).read().isEmpty())
        assertEquals(0L, fixture.legacy.length())
        assertEquals(directoryIdentity, identity(fixture.directory))
        assertLegacyAlias(fixture)
        assertPrivateFile(fixture.canonical, "rw-------")
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun foreignSymbolicLinksAtCredentialAndDirectoryPathsAreRejectedWithoutTouchingTargets() {
        for (location in listOf("legacy", "canonical", "aicode", "git-auth")) {
            val fixture = fixture()
            val outside = privateFile(File(temporary.newFolder(), "outside"), GitCredentialFileCodec.encode(listOf(credential())))
            val outsideBytes = Files.readAllBytes(outside.toPath())
            val target = when (location) {
                "legacy" -> fixture.legacy
                "canonical" -> fixture.canonical
                "aicode" -> fixture.base
                else -> fixture.directory
            }
            Files.createDirectories(target.parentFile!!.toPath(), PosixFilePermissions.asFileAttribute(permissions("rwx------")))
            val linkTarget = if (location == "aicode" || location == "git-auth") outside.parentFile!!.toPath() else outside.toPath()
            Files.createSymbolicLink(target.toPath(), linkTarget)

            assertThrows(IOException::class.java) { fixture.store.read() }
            assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }
            assertTrue(Files.isSymbolicLink(target.toPath()))
            assertEquals(linkTarget, Files.readSymbolicLink(target.toPath()))
            assertArrayEquals(outsideBytes, Files.readAllBytes(outside.toPath()))
            assertEquals(setOf("outside"), outside.parentFile!!.list()!!.toSet())
        }
        // An absolute link to the right file still is not the permitted relative alias.
        val fixture = fixture()
        fixture.store.read()
        Files.delete(fixture.legacy.toPath())
        Files.createSymbolicLink(fixture.legacy.toPath(), fixture.canonical.toPath())
        assertThrows(IOException::class.java) { fixture.store.read() }
        assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }
        assertEquals(fixture.canonical.toPath(), Files.readSymbolicLink(fixture.legacy.toPath()))
    }

    @Test
    fun hardLinkedLegacyAndCanonicalFilesAreRejectedWithoutMutatingEitherLink() {
        for (legacy in listOf(true, false)) {
            val fixture = fixture()
            val source = privateFile(File(temporary.newFolder(), "outside"), GitCredentialFileCodec.encode(listOf(credential())))
            val target = if (legacy) fixture.legacy else fixture.canonical
            Files.createDirectories(target.parentFile!!.toPath(), PosixFilePermissions.asFileAttribute(permissions("rwx------")))
            Files.createLink(target.toPath(), source.toPath())
            val bytes = Files.readAllBytes(source.toPath())
            val fileIdentity = identity(source)

            assertThrows(IOException::class.java) { fixture.store.read() }
            assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }

            assertEquals(fileIdentity, identity(source))
            assertEquals(fileIdentity, identity(target))
            assertEquals(2, (Files.getAttribute(source.toPath(), "unix:nlink", NOFOLLOW_LINKS) as Number).toInt())
            assertArrayEquals(bytes, Files.readAllBytes(source.toPath()))
            if (legacy) assertFalse(Files.exists(fixture.canonical.toPath(), NOFOLLOW_LINKS))
            assertNoTemporaryFiles(fixture)
        }
    }

    @Test
    fun unsafeFileAndDirectoryPermissionsAreRejectedRatherThanRepaired() {
        for (legacy in listOf(true, false)) {
            for (mode in listOf("rw-r--r--", "rw-rw----", "rwx------")) {
                val fixture = fixture()
                val file = if (legacy) fixture.legacy else fixture.canonical
                val bytes = GitCredentialFileCodec.encode(listOf(credential()))
                privateFile(file, bytes)
                Files.setPosixFilePermissions(file.toPath(), permissions(mode))

                assertThrows(IOException::class.java) { fixture.store.read() }
                assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }
                assertEquals(permissions(mode), Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS))
                assertArrayEquals(bytes, Files.readAllBytes(file.toPath()))
                assertNoTemporaryFiles(fixture)
            }
        }
        for (location in listOf("root", "aicode", "git-auth")) {
            val fixture = fixture()
            fixture.store.read()
            val bytes = Files.readAllBytes(fixture.canonical.toPath())
            val target = when (location) {
                "root" -> fixture.root
                "aicode" -> fixture.base
                else -> fixture.directory
            }
            val mode = if (location == "git-auth") "rwxr-xr-x" else "rwxrwxrwx"
            Files.setPosixFilePermissions(target.toPath(), permissions(mode))

            assertThrows(IOException::class.java) { fixture.store.read() }
            assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }
            assertEquals(permissions(mode), Files.getPosixFilePermissions(target.toPath(), NOFOLLOW_LINKS))
            assertArrayEquals(bytes, Files.readAllBytes(fixture.canonical.toPath()))
        }
    }

    @Test
    fun mismatchedExpectedOwnerRejectsReadWriteAndHelperPublicationWithoutChown() {
        val fixture = fixture()
        val actualUid = uid(fixture.root)
        val mismatchedUid = if (actualUid == 0) 1 else 0
        val store = GitCredentialFileStore(fixture.root, expectedUid = mismatchedUid)

        assertThrows(IOException::class.java) { store.read() }
        assertThrows(IOException::class.java) { store.write(listOf(credential())) }
        assertThrows(IOException::class.java) { store.publishHelper(helper("owner-check")) }

        assertEquals(actualUid, uid(fixture.root))
        assertFalse(Files.exists(fixture.base.toPath(), NOFOLLOW_LINKS))
    }

    @Test
    fun codecRoundTripsUnicodeSpacesPlusSlashesAndLiteralPercentWithoutDoubleDecoding() {
        val value = credential().copy(username = "用户 name+/%25😀", token = "合成 value+/%2F%25:雪😀")
        val encoded = GitCredentialFileCodec.encode(listOf(value))
        val plain = String(Base64.getDecoder().decode(String(encoded, Charsets.US_ASCII).reversed()), Charsets.UTF_8)

        assertEquals(listOf(value), GitCredentialFileCodec.decode(encoded))
        assertEquals(listOf(value), GitCredentialFileCodec.decode(plain.toByteArray(Charsets.UTF_8)))
        assertTrue(plain.startsWith("https://"))
        assertTrue(plain.contains("%2B"))
        assertTrue(plain.contains("%2F"))
        assertTrue(plain.contains("%252F"))
        assertTrue(plain.contains("+"))
        assertEquals(
            listOf(credential().copy(username = "fixture user+", token = "fixture/value%2F")),
            GitCredentialFileCodec.decode("https://fixture+user%2B:fixture%2Fvalue%252F@git.example.invalid\n".toByteArray(Charsets.UTF_8))
        )
    }

    @Test
    fun codecAcceptsOnlyHttpsAndExactHostsWithoutPathsWildcardsOrSuffixCollisions() {
        assertEquals("git.example.invalid:8443", GitCredentialFileCodec.normalizeHost("Git.Example.Invalid:8443"))
        val values = listOf(credential(), credential("sub.git.example.invalid"), credential("git.example.invalid.evil.invalid"))
        assertEquals(values.toSet(), GitCredentialFileCodec.decode(GitCredentialFileCodec.encode(values)).toSet())
        assertEquals(3, GitCredentialFileCodec.decode(GitCredentialFileCodec.encode(values)).map { it.host }.distinct().size)
        val invalidHosts = listOf(
            "", "https://git.example.invalid", "http://git.example.invalid", "git.example.invalid/repo",
            "git.example.invalid?x=1", "git.example.invalid#fragment", "user@git.example.invalid",
            "git.example.invalid\\repo", "*.example.invalid", "git.example.invalid:65536", "git example.invalid"
        )
        invalidHosts.forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { GitCredentialFileCodec.normalizeHost(host) }
            assertThrows(IllegalArgumentException::class.java) { GitCredentialFileCodec.encode(listOf(credential(host))) }
        }
        val invalidRows = listOf(
            "http://fixture-user:fixture-value@git.example.invalid\n",
            "ssh://fixture-user:fixture-value@git.example.invalid\n",
            "https://fixture-user:fixture-value@git.example.invalid/repo\n",
            "https://fixture-user:fixture-value@git.example.invalid?x=1\n",
            "https://fixture-user:fixture-value@git.example.invalid#fragment\n",
            "https://fixture-user:fixture-value@*.example.invalid\n"
        )
        invalidRows.forEach { row ->
            assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(row.toByteArray(Charsets.UTF_8)) }
            assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(reverseBase64(row)) }
        }
        val duplicateRows = "https://fixture-user:fixture-value@git.example.invalid\n" +
            "https://other-user:other-fixture@GIT.EXAMPLE.INVALID\n"
        assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(duplicateRows.toByteArray(Charsets.UTF_8)) }
    }

    @Test
    fun codecRejectsCrLfNulMalformedEscapesAndInvalidUtf8InBothRepresentations() {
        for (control in listOf('\r', '\n', '\u0000')) {
            assertThrows(IllegalArgumentException::class.java) {
                GitCredentialFileCodec.encode(listOf(credential().copy(username = "fixture${control}user")))
            }
            assertThrows(IllegalArgumentException::class.java) {
                GitCredentialFileCodec.encode(listOf(credential().copy(token = "fixture${control}value")))
            }
            // Controls must be rejected before host normalization can trim them away.
            for (host in listOf("${control}git.example.invalid", "git.example.invalid${control}", "git${control}.example.invalid")) {
                assertThrows(IllegalArgumentException::class.java) { GitCredentialFileCodec.normalizeHost(host) }
            }
            val escaped = "%%%02X".format(control.code)
            for (row in listOf(
                "https://fixture${escaped}user:fixture-value@git.example.invalid\n",
                "https://fixture-user:fixture${escaped}value@git.example.invalid\n",
                "https://fixture${control}user:fixture-value@git.example.invalid\n"
            )) {
                assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(row.toByteArray(Charsets.UTF_8)) }
                assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(reverseBase64(row)) }
            }
        }
        for (value in listOf("%", "%2", "%GG", "%C3%28")) {
            val row = "https://fixture-user:fixture${value}@git.example.invalid\n"
            assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(row.toByteArray(Charsets.UTF_8)) }
            assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(reverseBase64(row)) }
        }
        assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(byteArrayOf(0xC3.toByte(), 0x28)) }
        val invalidUtf8 = Base64.getEncoder().encodeToString(byteArrayOf(0xC3.toByte(), 0x28)).reversed().toByteArray(Charsets.US_ASCII)
        assertThrows(IOException::class.java) { GitCredentialFileCodec.decode(invalidUtf8) }
    }

    @Test
    fun helperPublicationReplacesCompleteFilesWithPrivateModesAndStableDirectory() {
        val fixture = fixture()
        fixture.store.write(listOf(credential()))
        val credentialBytes = Files.readAllBytes(fixture.canonical.toPath())
        val directoryIdentity = identity(fixture.directory)
        val helperFile = File(fixture.directory, "git-credential-aicode")
        val configFile = File(fixture.directory, "gitconfig.credential")
        val first = helper("first")
        val second = helper("second")
        fixture.store.publishHelper(first)

        FileChannel.open(helperFile.toPath(), READ, NOFOLLOW_LINKS).use { oldHelper ->
            FileChannel.open(configFile.toPath(), READ, NOFOLLOW_LINKS).use { oldConfig ->
                val helperIdentity = identity(helperFile)
                val configIdentity = identity(configFile)
                fixture.store.publishHelper(second)
                assertArrayEquals(first, readChannel(oldHelper))
                assertArrayEquals(second, Files.readAllBytes(helperFile.toPath()))
                assertNotEquals(helperIdentity, identity(helperFile))
                assertNotEquals(configIdentity, identity(configFile))
                assertArrayEquals(readChannel(oldConfig), Files.readAllBytes(configFile.toPath()))
            }
        }
        assertPrivateFile(helperFile, "rwx------")
        assertPrivateFile(configFile, "rw-------")
        assertPrivateFile(fixture.canonical, "rw-------")
        assertEquals(directoryIdentity, identity(fixture.directory))
        assertArrayEquals(credentialBytes, Files.readAllBytes(fixture.canonical.toPath()))
        val config = configFile.readText(Charsets.US_ASCII)
        assertTrue(config.contains("helper =\n"))
        assertTrue(config.contains("AICODE_CRED_NO_PROMPT=1"))
        assertTrue(config.contains("/root/.aicode/git-auth/git-credentials"))
        assertTrue(config.contains("/root/.aicode/git-auth/git-credential-aicode"))
        assertLegacyAlias(fixture)
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun helperRejectsInvalidPayloadsAndUnsafeExistingDestinationsWithoutReplacingThem() {
        val fixture = fixture()
        fixture.store.publishHelper(helper("valid"))
        val helperFile = File(fixture.directory, "git-credential-aicode")
        val configFile = File(fixture.directory, "gitconfig.credential")
        val helperBytes = Files.readAllBytes(helperFile.toPath())
        val configBytes = Files.readAllBytes(configFile.toPath())
        val helperIdentity = identity(helperFile)
        val configIdentity = identity(configFile)
        for (invalid in listOf(byteArrayOf(), ByteArray(64 * 1024 + 1) { 'x'.code.toByte() }, byteArrayOf('x'.code.toByte(), 0))) {
            assertThrows(IOException::class.java) { fixture.store.publishHelper(invalid) }
            assertEquals(helperIdentity, identity(helperFile))
            assertEquals(configIdentity, identity(configFile))
            assertArrayEquals(helperBytes, Files.readAllBytes(helperFile.toPath()))
            assertArrayEquals(configBytes, Files.readAllBytes(configFile.toPath()))
        }
        assertNoTemporaryFiles(fixture)

        for (name in listOf("git-credential-aicode", "gitconfig.credential")) {
            for (kind in listOf("symlink", "hardlink", "permissions")) {
                val unsafe = fixture()
                unsafe.store.publishHelper(helper("initial"))
                val destination = File(unsafe.directory, name)
                val outside = privateFile(File(temporary.newFolder(), "outside"), helper("outside"))
                val mode = if (name == "git-credential-aicode") "rwx------" else "rw-------"
                Files.setPosixFilePermissions(outside.toPath(), permissions(mode))
                when (kind) {
                    "symlink" -> {
                        Files.delete(destination.toPath())
                        Files.createSymbolicLink(destination.toPath(), outside.toPath())
                    }
                    "hardlink" -> {
                        Files.delete(destination.toPath())
                        Files.createLink(destination.toPath(), outside.toPath())
                    }
                    else -> Files.setPosixFilePermissions(destination.toPath(), permissions("rwxr-xr-x"))
                }
                val destinationIdentity = identity(destination)
                val outsideBytes = Files.readAllBytes(outside.toPath())
                val destinationBytes = Files.readAllBytes(destination.toPath())
                val destinationMode = Files.getPosixFilePermissions(destination.toPath(), NOFOLLOW_LINKS)

                assertThrows(IOException::class.java) { unsafe.store.publishHelper(helper("replacement")) }

                assertEquals(destinationIdentity, identity(destination))
                assertEquals(destinationMode, Files.getPosixFilePermissions(destination.toPath(), NOFOLLOW_LINKS))
                assertArrayEquals(destinationBytes, Files.readAllBytes(destination.toPath()))
                assertArrayEquals(outsideBytes, Files.readAllBytes(outside.toPath()))
                assertNoTemporaryFiles(unsafe)
            }
        }
    }

    @Test
    fun helperMade0711ThroughExactLegacyAliasIsAtomicallyReplacedWithoutChangingCredentials() {
        val fixture = fixture()
        val values = listOf(credential())
        val previousBytes = helper("previous-release")
        val trustedBytes = helper("trusted-current-release")
        fixture.store.write(values)
        fixture.store.publishHelper(previousBytes)
        val helperFile = File(fixture.directory, "git-credential-aicode")
        val legacyHelper = File(fixture.base, "git-credential-aicode")
        val expectedAlias = Paths.get("git-auth/git-credential-aicode")
        Files.createSymbolicLink(legacyHelper.toPath(), expectedAlias)
        assertEquals(expectedAlias, Files.readSymbolicLink(legacyHelper.toPath()))
        assertEquals(helperFile.canonicalFile, legacyHelper.canonicalFile)
        assertTrue(legacyHelper.setExecutable(true, false))
        assertPrivateFile(helperFile, "rwx--x--x")
        val directoryIdentity = identity(fixture.directory)
        val credentialIdentity = identity(fixture.canonical)
        val credentialBytes = Files.readAllBytes(fixture.canonical.toPath())
        val helperIdentity = identity(helperFile)

        FileChannel.open(helperFile.toPath(), READ, NOFOLLOW_LINKS).use { previous ->
            fixture.store.publishHelper(trustedBytes)

            assertArrayEquals(previousBytes, readChannel(previous))
            assertNotEquals(helperIdentity, identity(helperFile))
            assertArrayEquals(trustedBytes, Files.readAllBytes(helperFile.toPath()))
        }
        assertPrivateFile(helperFile, "rwx------")
        assertPrivateFile(File(fixture.directory, "gitconfig.credential"), "rw-------")
        assertPrivateFile(fixture.canonical, "rw-------")
        assertEquals(directoryIdentity, identity(fixture.directory))
        assertEquals(credentialIdentity, identity(fixture.canonical))
        assertArrayEquals(credentialBytes, Files.readAllBytes(fixture.canonical.toPath()))
        assertTrue(Files.isSymbolicLink(legacyHelper.toPath()))
        assertEquals(expectedAlias, Files.readSymbolicLink(legacyHelper.toPath()))
        assertArrayEquals(trustedBytes, Files.readAllBytes(legacyHelper.toPath()))
        assertEquals(values, fixture.store.read())
        assertLegacyAlias(fixture)
        assertNoTemporaryFiles(fixture)
    }

    @Test
    fun mode0711RemainsRejectedForConfigurationAndCredentialsWithoutChangingTheirBytesOrIdentity() {
        for (name in listOf("gitconfig.credential", "git-credentials")) {
            val fixture = fixture()
            fixture.store.write(listOf(credential()))
            fixture.store.publishHelper(helper("initial"))
            val destination = File(fixture.directory, name)
            assertTrue(destination.setExecutable(true, false))
            assertPrivateFile(destination, "rwx--x--x")
            val destinationIdentity = identity(destination)
            val destinationBytes = Files.readAllBytes(destination.toPath())
            val credentialIdentity = identity(fixture.canonical)
            val credentialBytes = Files.readAllBytes(fixture.canonical.toPath())
            val directoryIdentity = identity(fixture.directory)

            if (name == "git-credentials") {
                assertThrows(IOException::class.java) { fixture.store.read() }
                assertThrows(IOException::class.java) { fixture.store.write(emptyList()) }
            }
            assertThrows(IOException::class.java) { fixture.store.publishHelper(helper("replacement")) }

            assertEquals(destinationIdentity, identity(destination))
            assertPrivateFile(destination, "rwx--x--x")
            assertArrayEquals(destinationBytes, Files.readAllBytes(destination.toPath()))
            assertEquals(credentialIdentity, identity(fixture.canonical))
            assertArrayEquals(credentialBytes, Files.readAllBytes(fixture.canonical.toPath()))
            assertEquals(directoryIdentity, identity(fixture.directory))
            assertLegacyAlias(fixture)
            assertNoTemporaryFiles(fixture)
        }
    }

    private fun fixture(): Fixture {
        val root = temporary.newFolder().canonicalFile
        return Fixture(root, GitCredentialFileStore(root, expectedUid = uid(root)))
    }

    private fun reopened(fixture: Fixture) = GitCredentialFileStore(fixture.root, expectedUid = uid(fixture.root))

    private fun credential(host: String = "git.example.invalid") =
        GitCredential(id = host, host = host, username = "fixture-user", token = "fixture-value")

    private fun helper(label: String) = "#!/bin/sh\n# synthetic $label\nexit 0\n".toByteArray(Charsets.US_ASCII)

    private fun reverseBase64(plain: String) =
        Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8)).reversed().toByteArray(Charsets.US_ASCII)

    private fun permissions(mode: String) = PosixFilePermissions.fromString(mode)

    private fun privateFile(file: File, bytes: ByteArray): File {
        Files.createDirectories(file.parentFile!!.toPath(), PosixFilePermissions.asFileAttribute(permissions("rwx------")))
        Files.createFile(file.toPath(), PosixFilePermissions.asFileAttribute(permissions("rw-------")))
        Files.write(file.toPath(), bytes)
        return file
    }

    private fun assertPrivateFile(file: File, mode: String) {
        assertTrue(Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        assertFalse(Files.isSymbolicLink(file.toPath()))
        assertEquals(permissions(mode), Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS))
        assertEquals(1, (Files.getAttribute(file.toPath(), "unix:nlink", NOFOLLOW_LINKS) as Number).toInt())
    }

    private fun assertLegacyAlias(fixture: Fixture) {
        assertTrue(Files.isSymbolicLink(fixture.legacy.toPath()))
        assertEquals(Paths.get("git-auth/git-credentials"), Files.readSymbolicLink(fixture.legacy.toPath()))
        assertEquals(fixture.canonical.canonicalFile, fixture.legacy.canonicalFile)
    }

    private fun assertNoTemporaryFiles(fixture: Fixture) {
        for (directory in listOf(fixture.base, fixture.directory)) {
            val names = directory.list() ?: continue
            assertTrue("Publication left temporary files", names.none { it.endsWith(".tmp") || it.endsWith(".link") })
        }
    }

    private fun uid(file: File) = (Files.getAttribute(file.toPath(), "unix:uid", NOFOLLOW_LINKS) as Number).toInt()

    private fun identity(file: File) =
        (Files.getAttribute(file.toPath(), "unix:dev", NOFOLLOW_LINKS) as Number).toLong() to
            (Files.getAttribute(file.toPath(), "unix:ino", NOFOLLOW_LINKS) as Number).toLong()

    private fun readChannel(channel: FileChannel): ByteArray {
        channel.position(0)
        val buffer = java.nio.ByteBuffer.allocate(channel.size().toInt())
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) break
        }
        assertFalse("Published file became shorter during read", buffer.hasRemaining())
        return buffer.array()
    }

    private data class Fixture(val root: File, val store: GitCredentialFileStore) {
        val base = File(root, "aicode")
        val directory = File(base, "git-auth")
        val canonical = File(directory, "git-credentials")
        val legacy = File(base, "git-credentials")
    }
}
