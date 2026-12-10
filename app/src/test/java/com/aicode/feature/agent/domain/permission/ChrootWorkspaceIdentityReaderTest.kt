package com.aicode.feature.agent.domain.permission

import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChrootWorkspaceIdentityReaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private val reader = ChrootWorkspaceIdentityReader()

    @Test fun replacingDirectoryAtSamePathChangesIdentity() = runTest {
        val path = temporary.newFolder("workspace").canonicalFile.toPath()
        val first = requireNotNull(reader.read(path.toString()))
        assertEquals(first, reader.read(path.toString()))
        Files.move(path, path.resolveSibling("previous"))
        Files.createDirectory(path)
        val second = requireNotNull(reader.read(path.toString()))
        assertNotEquals(first, second)
    }

    @Test fun onlyUnsupportedUnixViewUsesPlatformIdentityForAnOrdinaryDirectory() = runTest {
        val directory = temporary.newFolder("workspace").canonicalFile.toPath()
        val link = Files.createSymbolicLink(directory.resolveSibling("linked"), directory)
        val expected = ChrootFileIdentity(17, 29)
        val fallbackPaths = mutableListOf<Path>()
        val compat = ChrootWorkspaceIdentityReader({ throw UnsupportedOperationException("unix") }, { path ->
            fallbackPaths.add(path)
            expected
        })
        assertEquals(expected, compat.read(directory.toString()))
        assertNull(compat.read(link.toString()))
        assertEquals(listOf(directory), fallbackPaths)

        val failures: List<(Path) -> ChrootFileIdentity?> = listOf({ null }, { throw IOException("stat failed") },
            { throw SecurityException("inaccessible") })
        for (failure in failures) {
            val reader = ChrootWorkspaceIdentityReader(failure) { error("Must not fall back on a failed read") }
            assertNull(reader.read(directory.toString()))
        }
    }

    @Test fun missingNonDirectoryNonCanonicalAndLinkedComponentsHaveNoIdentity() = runTest {
        val root = temporary.root.canonicalFile.toPath()
        val workspace = Files.createDirectory(root.resolve("workspace"))
        Files.createDirectory(workspace.resolve("child"))
        val link = Files.createSymbolicLink(root.resolve("linked"), workspace)
        val file = Files.createFile(root.resolve("not-a-directory"))
        for (path in listOf("relative", root.resolve("missing").toString(), file.toString(), "$root/./workspace",
            "$workspace/../workspace", "$workspace/", link.toString(), link.resolve("child").toString())) {
            assertNull(path, reader.read(path))
        }
    }
}
