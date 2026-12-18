package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.ChrootVitals
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ProtocolException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChrootSnapshotTest {
    @get:Rule val folder = TemporaryFolder()
    private val password = "snapshot-test".toCharArray()
    private val raw = ByteBuffer.allocate(300024).putInt(0x4d534231).put(ByteArray(300000) { it.toByte() })
        .putInt(0).putInt(2).putLong(299000).putInt(0x454e4431).array()

    private fun encrypted() = ByteArrayOutputStream().also { out ->
        ChrootSnapshot.encrypt(raw.inputStream(), out, password, {}, {})
    }.toByteArray()

    @Test fun multiChunkRoundTripUsesPrivateUnlinkedStagingAndRequiresTheActualExit() = runBlocking {
        val bytes = encrypted()
        val progress = mutableListOf<Long>()
        ChrootSnapshot.decrypt(bytes.inputStream(), folder.root, password, { progress.add(it) }, {}) {
            assertEquals(ChrootArchiveCounts(2, 299000), it.counts)
            assertArrayEquals(raw, it.input.readBytes())
            assertTrue(folder.root.list()!!.isEmpty())
        }
        assertEquals(raw.size.toLong(), progress.last())
        val partial = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            ChrootSnapshot.encrypt(raw.inputStream(), partial, password, {}) { throw IOException() }
        }
        assertEquals(bytes.size - 32, partial.size())
    }

    @Test fun wrongPasswordTamperingTruncationTrailingAndCancelledInputNeverReachInstaller() = runBlocking {
        val bytes = encrypted()
        var installs = 0
        suspend fun reject(data: ByteArray, key: CharArray = password, check: () -> Unit = {}) {
            val result = runCatching { ChrootSnapshot.decrypt(data.inputStream(), folder.root, key, {}, check) { installs++ } }
            assertTrue(result.isFailure)
            assertTrue(folder.root.list()!!.isEmpty())
        }
        reject(bytes, "wrong".toCharArray())
        reject(bytes.copyOf(bytes.size - 1))
        reject(bytes + 0.toByte())
        reject(bytes.clone().apply { this[120] = (this[120].toInt() xor 1).toByte() })
        reject(bytes.clone().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
        var calls = 0
        reject(bytes) { if (++calls == 2) throw IOException() }
        assertEquals(0, installs)
    }

    @Test fun envelopeAndInspectionBoundsFailClosed() {
        val over = raw.clone()
        ByteBuffer.wrap(over).putInt(raw.size - 16, ChrootSnapshot.MAX_ENTRIES + 1)
        assertThrows(IOException::class.java) { ChrootSnapshot.encrypt(over.inputStream(), ByteArrayOutputStream(), password, {}, {}) }
        fun inspect(flags: Int, views: Int = 0) = ChrootSnapshot.inspection(ByteBuffer.allocate(32).putInt(0x4d495331)
            .putInt(flags).putLong(100).putLong(20).putInt(views).putInt(0).array().inputStream())
        assertNull(inspect(0).busy)
        assertNull(inspect(1).rootfsBytes)
        assertEquals(true, inspect(1).busy)
        assertEquals(false, inspect(24).busy)
        assertEquals(100L, inspect(24).rootfsBytes)
        assertTrue(inspect(6, 1).removalReceipt)
        assertThrows(IOException::class.java) { inspect(32) }
        assertThrows(IOException::class.java) { inspect(2, 0) }
    }

    @Test fun homeHeaderBindsEachAjiuVariantToItsNativeSlot() {
        val home = ChrootFileIdentity(1, 2)
        listOf("com.ajiu", "com.ajiu.debug", "com.ajiu.beta").forEachIndexed { slot, name ->
            val header = ChrootSnapshot.homeHeader(10123, name, home)
            assertEquals(slot, ByteBuffer.wrap(header).getInt(8))
        }
        assertThrows(IllegalArgumentException::class.java) { ChrootSnapshot.homeHeader(0, "com.ajiu", home) }
        listOf("foreign", "com.moli", "com.moli.debug", "com.moli.beta", "com.ajiu.other").forEach { name ->
            assertThrows(IOException::class.java) { ChrootSnapshot.homeHeader(10123, name, home) }
        }
    }

    @Test fun resourceFramesRespectDirectionMissingValuesAgeAndSingleCoreUnits() {
        fun frame(cpu: Long, time: Long, flags: Int = 5) = ByteBuffer.allocate(32).putInt(flags).putInt(3)
            .putLong(cpu).putLong(2048).putLong(time).array()
        val stats = ChrootResources()
        stats.accept(frame(100, 10), 1)
        assertNull(stats.current(2).cpuPercent)
        stats.accept(frame(3000100, 3010), 3001)
        val one = stats.current(3010)
        assertEquals(100.0, one.cpuPercent!!, 0.01)
        assertTrue(one.ipcIsolated!! && one.processGuard!!)
        assertFalse(one.utsIsolated!!)
        assertEquals(200.0, ChrootResources.aggregate(listOf(one, one)).cpuPercent!!, 0.01)
        assertNull(ChrootResources.aggregate(listOf(one, ChrootVitals())).memoryBytes)
        assertNull(stats.current(12002).cpuPercent)
        assertThrows(ProtocolException::class.java) { stats.accept(frame(100, 20, 8), 1) }
        assertThrows(ProtocolException::class.java) { stats.accept(ByteArray(31), 1) }
        val output = ByteArrayOutputStream()
        ChrootWireProtocol.write(output, ChrootFrameType.STATS, frame(30, 70))
        assertEquals(136, ChrootWireProtocol.read(output.toByteArray().inputStream())!!.type.wire)
        assertEquals(13, ChrootControlChannel.encodeControl(ChrootFrameType.WATCH, byteArrayOf(1)).size)
        assertThrows(IllegalArgumentException::class.java) { ChrootControlChannel.encodeControl(ChrootFrameType.WATCH, byteArrayOf(2)) }
    }
}
