package com.aicode.feature.agent.domain.container.chroot

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ChrootPreflightTest {
    private val mount = "31 20 0:27 / /sys/fs/cgroup rw,nosuid shared:9 - cgroup2 cgroup2 rw"
    private fun detect(text: String) = ChrootPreflight.cgroupMount(text.reader())

    @Test fun cgroupOnlyUsesTheExactMountPointAndFilesystemType() {
        assertEquals(ChrootCheck.PRESENT, detect(mount))
        assertEquals(ChrootCheck.FAILED, detect(mount.replace(" - cgroup2 ", " - tmpfs ")))
        assertEquals(ChrootCheck.UNKNOWN, detect(mount.replace("cgroup rw", "cgroup/sub rw")))
        assertEquals(ChrootCheck.UNKNOWN, detect("31 20 0:27 /sys/fs/cgroup /elsewhere rw - cgroup2 none rw"))
        assertEquals(ChrootCheck.UNKNOWN, detect("$mount\n$mount"))
        assertEquals(ChrootCheck.UNKNOWN, detect(""))
        assertEquals(ChrootCheck.UNKNOWN, detect(mount.substringBefore(" - ")))
        assertEquals(ChrootCheck.UNKNOWN, detect(mount + "x".repeat(8192)))
        assertEquals(ChrootCheck.UNKNOWN, detect("$mount\n$mount" + "x".repeat(8192)))
        assertEquals(ChrootCheck.UNKNOWN, detect(mount + "\n" + "other\n".repeat(4096)))
    }

    @Test fun incompleteInspectionDoesNotClaimSuccessOrSwallowCancellation() {
        assertEquals(ChrootCheck.PRESENT, ChrootPreflight.checkComponent { })
        assertEquals(ChrootCheck.FAILED, ChrootPreflight.checkComponent { throw ChrootRuntimeUnavailable("bad digest") })
        assertEquals(ChrootCheck.UNKNOWN, ChrootPreflight.checkComponent { throw SecurityException() })
        assertEquals(ChrootCheck.UNKNOWN, ChrootPreflight.checkComponent { throw IOException() })
        assertThrows(CancellationException::class.java) { ChrootPreflight.checkComponent { throw CancellationException() } }
    }

    @Test fun preflightUsesAllFourShippedComponentManifests() {
        assertEquals(mapOf(
            "libajiu_chroot_broker.so" to "broker", "libajiu_chroot_installer.so" to "installer",
            "libajiu_chroot_runtime.so" to "helper", "libajiu_file_worker.so" to "file-worker"
        ), ChrootComponent.entries.associate { it.filename to it.manifest })
    }
}
