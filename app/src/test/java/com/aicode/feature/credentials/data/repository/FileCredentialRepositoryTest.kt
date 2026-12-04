package com.aicode.feature.credentials.data.repository

import android.content.Context
import android.content.res.AssetManager
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.credentials.domain.model.GitCredential
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Paths
import java.nio.file.attribute.PosixFilePermissions

/** No real App storage or credentials are used. */
class FileCredentialRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before fun quietLogger() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any()) } returns Unit
        every { FileLogger.i(any(), any()) } returns Unit
    }

    @After fun releaseLogger() = unmockkObject(FileLogger)

    @Test fun corruptLegacyDoesNotEscapeStartupMigrationOrGetOverwrittenByAMutation() = runBlocking {
        verifyCorruptStartup(canonical = false)
    }

    @Test fun corruptCanonicalDoesNotEscapeStartupMigrationOrFallBackToLegacy() = runBlocking {
        verifyCorruptStartup(canonical = true)
    }

    private suspend fun verifyCorruptStartup(canonical: Boolean) {
        val root = temporary.newFolder()
        val store = GitCredentialFileStore(root)
        if (canonical) store.read()
        val damaged = File(root, if (canonical) "aicode/git-auth/git-credentials" else "aicode/git-credentials")
        Files.createDirectories(damaged.parentFile!!.toPath(),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        val bytes = "invalid synthetic credential data".toByteArray()
        damaged.writeBytes(bytes)
        Files.setPosixFilePermissions(damaged.toPath(), PosixFilePermissions.fromString("rw-------"))
        val identity = Files.getAttribute(damaged.toPath(), "unix:ino")
        val context = mockk<Context>()
        every { context.filesDir } returns root
        val repository = FileCredentialRepository(context)
        assertTrue(repository.getAll().first().isEmpty())
        repository.migrateToEncoded()
        assertTrue(repository.getAll().first().isEmpty())
        try {
            repository.save(credential("replacement"))
            fail("A damaged credential store must reject mutations")
        } catch (_: IOException) { }
        assertTrue(repository.getAll().first().isEmpty())
        assertArrayEquals(bytes, damaged.readBytes())
        assertEquals(identity, Files.getAttribute(damaged.toPath(), "unix:ino"))
    }

    @Test fun findRereadsTheSharedFileAndDeletionPublishesAnEmptyCanonicalFile() = runBlocking {
        val root = temporary.newFolder()
        val context = mockk<Context>()
        every { context.filesDir } returns root
        val repository = FileCredentialRepository(context)
        repository.save(credential("initial"))
        assertEquals(credential("initial"), repository.findForHost("GIT.EXAMPLE.INVALID"))
        GitCredentialFileStore(root).write(listOf(credential("external-replacement")))
        assertEquals(credential("external-replacement"), repository.findForHost("git.example.invalid"))
        assertEquals(listOf(credential("external-replacement")), repository.getAll().first())
        repository.delete("git.example.invalid")
        assertNull(repository.findForHost("git.example.invalid"))
        assertTrue(repository.getAll().first().isEmpty())
        assertTrue(GitCredentialFileStore(root).read().isEmpty())
    }

    @Test fun installerRestoresCurrentAssetAfterLegacyExtractionThroughItsExactAliasAcrossTwoRoundTrips() = runBlocking {
        val root = temporary.newFolder().canonicalFile
        val context = mockk<Context>()
        val assets = mockk<AssetManager>()
        every { context.filesDir } returns root
        every { context.assets } returns assets
        val currentBytes = listOf(
            File("src/main/assets/aicode/git-credential-aicode"),
            File("app/src/main/assets/aicode/git-credential-aicode")
        ).first { it.isFile }.readBytes()
        val oldBytes = "#!/bin/sh\n# synthetic previous-release helper\nexit 0\n".toByteArray(Charsets.US_ASCII)
        var assetBytes = currentBytes
        every { assets.open("aicode/git-credential-aicode") } answers { assetBytes.inputStream() }
        val repository = FileCredentialRepository(context)
        val expected = credential("preserved-synthetic-token")
        repository.save(expected)
        val directory = File(root, "aicode/git-auth")
        val credentials = File(directory, "git-credentials")
        val helper = File(directory, "git-credential-aicode")
        val config = File(directory, "gitconfig.credential")
        val legacy = File(root, "aicode/git-credential-aicode")
        val alias = Paths.get("git-auth/git-credential-aicode")
        val directoryIdentity = Files.getAttribute(directory.toPath(), "unix:ino", NOFOLLOW_LINKS)
        val credentialIdentity = Files.getAttribute(credentials.toPath(), "unix:ino", NOFOLLOW_LINKS)
        val credentialBytes = credentials.readBytes()

        ContainerInstaller.prepareGitAuthentication(context)

        assertArrayEquals(currentBytes, helper.readBytes())
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(helper.toPath(), NOFOLLOW_LINKS))
        assertTrue(Files.isSymbolicLink(legacy.toPath()))
        assertEquals(alias, Files.readSymbolicLink(legacy.toPath()))
        assertEquals(helper.canonicalFile, legacy.canonicalFile)
        repeat(2) {
            assetBytes = oldBytes
            val previousHelperIdentity = Files.getAttribute(helper.toPath(), "unix:ino", NOFOLLOW_LINKS)
            val dest = File(File(context.filesDir, "aicode"), "git-credential-aicode")
            dest.parentFile?.mkdirs()
            context.assets.open("aicode/git-credential-aicode").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            assertTrue(dest.setExecutable(true, false))

            assertEquals(previousHelperIdentity, Files.getAttribute(helper.toPath(), "unix:ino", NOFOLLOW_LINKS))
            assertEquals(PosixFilePermissions.fromString("rwx--x--x"), Files.getPosixFilePermissions(helper.toPath(), NOFOLLOW_LINKS))
            assertArrayEquals(oldBytes, helper.readBytes())
            assertTrue(Files.isSymbolicLink(legacy.toPath()))
            assertEquals(alias, Files.readSymbolicLink(legacy.toPath()))
            assetBytes = currentBytes

            ContainerInstaller.prepareGitAuthentication(context)

            assertNotEquals(previousHelperIdentity, Files.getAttribute(helper.toPath(), "unix:ino", NOFOLLOW_LINKS))
            assertArrayEquals(currentBytes, helper.readBytes())
            assertArrayEquals(currentBytes, legacy.readBytes())
            assertTrue(Files.isRegularFile(helper.toPath(), NOFOLLOW_LINKS))
            assertFalse(Files.isSymbolicLink(helper.toPath()))
            assertEquals(1, (Files.getAttribute(helper.toPath(), "unix:nlink", NOFOLLOW_LINKS) as Number).toInt())
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(helper.toPath(), NOFOLLOW_LINKS))
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(config.toPath(), NOFOLLOW_LINKS))
            assertTrue(Files.isSymbolicLink(legacy.toPath()))
            assertEquals(alias, Files.readSymbolicLink(legacy.toPath()))
            assertEquals(helper.canonicalFile, legacy.canonicalFile)
            assertEquals(directoryIdentity, Files.getAttribute(directory.toPath(), "unix:ino", NOFOLLOW_LINKS))
            assertEquals(credentialIdentity, Files.getAttribute(credentials.toPath(), "unix:ino", NOFOLLOW_LINKS))
            assertArrayEquals(credentialBytes, credentials.readBytes())
            assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(credentials.toPath(), NOFOLLOW_LINKS))
            assertEquals(expected, repository.findForHost("git.example.invalid"))
        }
    }

    private fun credential(token: String) = GitCredential(
        "git.example.invalid", "git.example.invalid", "synthetic-user", token
    )
}
