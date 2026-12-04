package com.aicode.feature.agent.domain.container.chroot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.io.DataOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ChrootRuntimeDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val instance = "0123456789abcdef01234567"
    private val launch = "89abcdef0123456789abcdef"
    private val first = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.TRANSPORT, ChrootRuntimeFailureStage.HELPER_STDERR)
    private val native = ChrootRuntimeFailure.nativeError("code=runtime_failed;stage=supervision;errno=22".toByteArray())

    @Test fun preservesFirstFailureAndLateNativeEvidenceAcrossReloadWithoutClearingUnknown() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
        store.record(instance, launch, native, native, ChrootCleanupResult.VERIFIED)
        store.record(instance, launch,
            ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.TIMEOUT, ChrootRuntimeFailureStage.STOP_DEADLINE))
        val reloaded = ChrootRuntimeDiagnostics(file)
        assertTrue(reloaded.isHealthy)
        val evidence = reloaded.latestUnknown(instance)!!
        assertEquals(first, evidence.failure)
        assertEquals(native, evidence.nativeFailure)
        assertEquals(ChrootCleanupResult.UNKNOWN, evidence.cleanup)
        assertEquals("launch=$launch;failure=TRANSPORT/HELPER_STDERR;native=runtime_failed/supervision;errno=22;cleanup=UNKNOWN;stopReason=UNRECORDED",
            evidence.summary())
        assertNull(reloaded.latestUnknown("abcdef0123456789abcdef01"))
    }

    @Test fun legacyVersionOneFailureSurvivesUpgradeAndNewEvidenceWrite() {
        val file = File(temporary.newFolder(), "failures.bin")
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x414a4446); it.writeInt(1); it.writeInt(1)
            it.writeUTF(instance); it.writeUTF(launch)
            it.writeBoolean(true); it.writeUTF("TIMEOUT"); it.writeUTF("STOP_DEADLINE")
            it.writeBoolean(false); it.writeUTF("UNKNOWN")
        }
        val legacyBytes = file.readBytes()
        assertEquals(99, legacyBytes.size)
        val store = ChrootRuntimeDiagnostics(file)
        assertTrue(store.isHealthy)
        assertTrue(legacyBytes.contentEquals(file.readBytes()))
        val original = store.latestUnknown(instance)!!
        assertEquals(ChrootRuntimeFailureStage.STOP_DEADLINE, original.failure!!.stage)
        assertNull(original.failure.journalFailure)
        assertNull(original.completionEvidence)
        assertEquals("launch=$launch;failure=TIMEOUT/STOP_DEADLINE;cleanup=UNKNOWN;stopReason=UNRECORDED", original.summary())
        store.record(instance, launch, nativeFailure = native)
        val upgraded = ChrootRuntimeDiagnostics(file)
        assertTrue(upgraded.isHealthy)
        assertEquals(original.failure, upgraded.latestUnknown(instance)!!.failure)
        assertEquals(native, upgraded.latestUnknown(instance)!!.nativeFailure)
        assertNull(upgraded.latestUnknown(instance)!!.completionEvidence)
    }

    @Test fun legacyVersionTwoNativeAndCompletionEvidenceSurviveJournalEvidenceUpgrade() {
        val file = File(temporary.newFolder(), "failures.bin")
        val evidence = ChrootCompletionEvidence(ChrootStopTrigger.TASK_EXIT, ChrootCompletionEvidence.ALL_FLAGS)
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x414a4446); it.writeInt(2); it.writeInt(1)
            it.writeUTF(instance); it.writeUTF(launch)
            it.writeBoolean(true); it.writeUTF(first.kind.name); it.writeUTF(first.stage.name)
            it.writeBoolean(true); it.writeUTF("NATIVE_ERROR"); it.writeUTF("NATIVE_ERROR")
            it.writeUTF("code=runtime_failed;stage=supervision;errno=22")
            it.writeUTF("UNKNOWN")
            it.writeBoolean(true); it.writeUTF(evidence.trigger.name); it.writeInt(evidence.flags)
        }
        val legacyBytes = file.readBytes()
        val store = ChrootRuntimeDiagnostics(file)
        assertTrue(store.isHealthy)
        assertTrue(legacyBytes.contentEquals(file.readBytes()))
        val original = store.latestUnknown(instance)!!
        assertEquals(first, original.failure)
        assertEquals(native, original.nativeFailure)
        assertEquals(evidence, original.completionEvidence)
        val journal = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.CLEANUP,
            ChrootRuntimeFailureStage.CLEANUP_JOURNAL, ChrootJournalException(ChrootJournalFailureReason.SYNC, 5))
        store.record(instance, launch, journal)
        val upgraded = ChrootRuntimeDiagnostics(file)
        assertTrue(upgraded.isHealthy)
        assertEquals(4, file.readBytes()[7].toInt())
        assertEquals(original.copy(failure = first.copy(journalFailure = journal.journalFailure)), upgraded.latestUnknown(instance))
        assertTrue(upgraded.latestUnknown(instance)!!.summary().contains("failure=TRANSPORT/HELPER_STDERR;journal=SYNC;journalErrno=5"))
    }

    @Test fun legacyVersionThreeRetainsJournalUnknownWithoutInventingStopAudit() {
        val file = File(temporary.newFolder(), "failures.bin")
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x414a4446); it.writeInt(3); it.writeInt(1)
            it.writeUTF(instance); it.writeUTF(launch)
            it.writeBoolean(true); it.writeUTF("CLEANUP"); it.writeUTF("CLEANUP_JOURNAL")
            it.writeBoolean(true); it.writeUTF("SYNC"); it.writeBoolean(true); it.writeInt(5)
            it.writeBoolean(false); it.writeUTF("UNKNOWN"); it.writeBoolean(false)
        }
        val before = file.readBytes()
        val store = ChrootRuntimeDiagnostics(file)
        assertTrue(store.isHealthy)
        assertTrue(before.contentEquals(file.readBytes()))
        val original = store.latestUnknown(instance)!!
        assertNull(original.stopAudit)
        assertEquals(ChrootJournalFailure(ChrootJournalFailureReason.SYNC, 5), original.failure!!.journalFailure)
        assertTrue(original.summary().contains(";stopReason=UNRECORDED"))
        store.record(instance, launch, nativeFailure = native, cleanup = ChrootCleanupResult.VERIFIED)
        val restored = ChrootRuntimeDiagnostics(file)
        assertTrue(restored.isHealthy)
        assertEquals(4, file.readBytes()[7].toInt())
        assertEquals(original.copy(nativeFailure = native), restored.latestUnknown(instance))
        assertNull(restored.latestUnknown(instance)!!.stopAudit)
    }

    @Test fun firstReasonSignalAndNativeEvidenceSurviveReloadAndOutOfOrderLaterSnapshotsWithoutClearingUnknown() {
        val file = File(temporary.newFolder(), "failures.bin")
        var time = 11L
        val recorder = ChrootStopAuditRecorder { time }
        recorder.recordControl(ChrootControlKind.HEARTBEAT, ChrootControlSendResult.SENT)
        time = 12L
        recorder.recordReason(ChrootStopReason.CALLER_CANCELLED)
        recorder.recordControl(ChrootControlKind.SIGNAL, ChrootControlSendResult.REJECTED, 2)
        val firstAudit = recorder.snapshot()
        time = 13L
        recorder.recordReason(ChrootStopReason.ROOT_AUTHORITY_REVOKED)
        recorder.recordControl(ChrootControlKind.STOP, ChrootControlSendResult.SENT)
        val nativeStop = ChrootNativeStopEvidence(ChrootNativeStopReason.CONTROL_STOP, null, null, null)
        assertTrue(recorder.recordNativeStop(nativeStop))
        assertFalse(recorder.recordNativeStop(ChrootNativeStopEvidence(ChrootNativeStopReason.APP_EXITED, null, null, null)))
        val finalAudit = recorder.snapshot()
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN, stopAudit = firstAudit)
        store.record(instance, launch, cleanup = ChrootCleanupResult.VERIFIED, stopAudit = finalAudit)
        store.record(instance, launch, stopAudit = firstAudit)
        val restored = ChrootRuntimeDiagnostics(file)
        assertTrue(restored.isHealthy)
        val diagnostic = restored.latestUnknown(instance)!!
        assertEquals(ChrootCleanupResult.UNKNOWN, diagnostic.cleanup)
        assertEquals(finalAudit, diagnostic.stopAudit)
        assertEquals(ChrootStopReason.CALLER_CANCELLED, diagnostic.stopAudit!!.firstReason)
        assertEquals(12L, diagnostic.stopAudit.firstAtMonotonicMs)
        assertEquals(11L, diagnostic.stopAudit.lastHeartbeatMonotonicMs)
        assertEquals(ChrootSignalRequest(2, 12, ChrootControlSendResult.REJECTED), diagnostic.stopAudit.firstSignal)
        assertEquals(ChrootControlKind.STOP, diagnostic.stopAudit.lastControl!!.kind)
        assertEquals(ChrootControlSendResult.SENT, diagnostic.stopAudit.lastControl.result)
        assertEquals(nativeStop, diagnostic.stopAudit.nativeStop)
        assertTrue(diagnostic.summary().contains(";stopReason=CALLER_CANCELLED;stopAtMonotonicMs=12"))
        assertTrue(diagnostic.summary().contains(";requestedSignal=2;signalAtMonotonicMs=12;signalSend=REJECTED"))
    }

    @Test fun allFixedStopReasonsAndSendOutcomesRoundTripWithinTheBoundedFile() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        ChrootStopReason.entries.forEachIndexed { index, reason ->
            val result = ChrootControlSendResult.entries[index % ChrootControlSendResult.entries.size]
            val audit = ChrootStopAudit(reason, index.toLong(), Long.MAX_VALUE,
                ChrootSignalRequest(15, 0, result), ChrootControlSend(Long.MAX_VALUE, ChrootControlKind.STOP, Long.MAX_VALUE, result),
                ChrootNativeStopEvidence(ChrootNativeStopReason.SUPERVISION_ERROR, 15, 4095, Int.MAX_VALUE))
            store.record(instance, "%024x".format(index), first, native, ChrootCleanupResult.UNKNOWN, stopAudit = audit)
        }
        val restored = ChrootRuntimeDiagnostics(file)
        assertTrue(restored.isHealthy)
        assertEquals(store.snapshot(), restored.snapshot())
        assertTrue(file.length() <= 65_536L)
    }

    @Test fun malformedAuditFieldsAndOversizedLengthsRejectTheWholeFileWithoutSavingPrivateData() {
        val payloads = listOf(
            byteArrayOf(32), byteArrayOf(1, 127), byteArrayOf(1, 0),
            byteArrayOf(1, 1) + java.nio.ByteBuffer.allocate(8).putLong(-1).array(),
            byteArrayOf(2) + java.nio.ByteBuffer.allocate(8).putLong(-1).array(),
            byteArrayOf(4, 9) + ByteArray(8) + byteArrayOf(1),
            byteArrayOf(4, 2) + ByteArray(8) + byteArrayOf(127),
            byteArrayOf(8) + java.nio.ByteBuffer.allocate(8).putLong(0).array() + byteArrayOf(5) + ByteArray(8) + byteArrayOf(1),
            byteArrayOf(16) + java.nio.ByteBuffer.allocate(16).putInt(13).putInt(0).putInt(0).putInt(0).array(),
            byteArrayOf(0, 0)
        )
        for (payload in payloads + listOf(ByteArray(0), ByteArray(65), ByteArray(65_535))) {
            val file = File(temporary.newFolder(), "failures.bin")
            DataOutputStream(file.outputStream()).use {
                it.writeInt(0x414a4446); it.writeInt(4); it.writeInt(1)
                it.writeUTF(instance); it.writeUTF(launch)
                it.writeBoolean(false); it.writeBoolean(false); it.writeUTF("UNKNOWN"); it.writeBoolean(false)
                it.writeBoolean(true); it.writeShort(payload.size); it.write(payload)
            }
            val original = file.readBytes()
            val restored = ChrootRuntimeDiagnostics(file)
            assertFalse("payload size=${payload.size}", restored.isHealthy)
            assertTrue(restored.snapshot().isEmpty())
            restored.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
            assertTrue(original.contentEquals(file.readBytes()))
            assertNull(restored.latestUnknown(instance)!!.stopAudit)
        }
    }

    @Test fun oversizedLegacyUtfFieldsAreRejectedBeforeAcceptingAnyEntry() {
        val file = File(temporary.newFolder(), "failures.bin")
        DataOutputStream(file.outputStream()).use {
            it.writeInt(0x414a4446); it.writeInt(3); it.writeInt(1)
            it.writeUTF(instance); it.writeUTF(launch)
            it.writeBoolean(true); it.writeUTF("private_credential_marker".repeat(100))
        }
        val original = file.readBytes()
        val restored = ChrootRuntimeDiagnostics(file)
        assertFalse(restored.isHealthy)
        assertTrue(restored.snapshot().isEmpty())
        assertTrue(original.contentEquals(file.readBytes()))
    }

    @Test fun journalReasonsAndOptionalErrnoRoundTripWithoutSavingPrivateExceptionData() {
        val file = File(temporary.newFolder(), "failures.bin")
        val privateData = "/private/path/private_credential_marker command --token=private_credential_marker"
        val store = ChrootRuntimeDiagnostics(file)
        for ((index, reason) in ChrootJournalFailureReason.entries.withIndex()) {
            for ((offset, errno) in listOf(null, 28).withIndex()) {
                val failure = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.STARTUP,
                    ChrootRuntimeFailureStage.INTENT_JOURNAL, ChrootJournalException(reason, errno, IOException(privateData)))
                store.record(instance, "%024x".format(index * 2 + offset), failure, cleanup = ChrootCleanupResult.VERIFIED)
            }
        }
        val restored = ChrootRuntimeDiagnostics(file)
        assertTrue(restored.isHealthy)
        assertEquals(store.snapshot(), restored.snapshot())
        assertEquals(ChrootJournalFailureReason.entries.size * 2, restored.snapshot().size)
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains("private_credential_marker"))
        restored.snapshot().forEach {
            assertTrue(it.summary().contains("failure=STARTUP/INTENT_JOURNAL;journal=${it.failure!!.journalFailure!!.reason.name}"))
            assertFalse(it.summary().contains("private_credential_marker"))
        }
    }

    @Test fun cleanupJournalEvidencePreservesFirstNativeFailureAndFirstJournalReason() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        val firstJournal = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.CLEANUP,
            ChrootRuntimeFailureStage.CLEANUP_JOURNAL, ChrootJournalException(ChrootJournalFailureReason.NO_SPACE, 28))
        val laterJournal = ChrootRuntimeFailure.local(ChrootRuntimeFailureKind.STARTUP,
            ChrootRuntimeFailureStage.INTENT_JOURNAL, ChrootJournalException(ChrootJournalFailureReason.OPEN, 5))
        store.record(instance, launch, native, native)
        store.record(instance, launch, firstJournal, cleanup = ChrootCleanupResult.UNKNOWN)
        store.record(instance, launch, laterJournal, cleanup = ChrootCleanupResult.VERIFIED)
        val restored = ChrootRuntimeDiagnostics(file)
        assertTrue(restored.isHealthy)
        val diagnostic = restored.latestUnknown(instance)!!
        assertEquals(native.copy(journalFailure = firstJournal.journalFailure), diagnostic.failure)
        assertEquals(native, diagnostic.nativeFailure)
        assertEquals(ChrootCleanupResult.UNKNOWN, diagnostic.cleanup)
        assertTrue(diagnostic.summary().contains("failure=NATIVE_ERROR/NATIVE_ERROR;journal=NO_SPACE;journalErrno=28"))
    }

    @Test fun invalidJournalReasonsAndErrnoRejectTheWholeFileWithoutSavingUntrustedFields() {
        for ((reason, errno) in listOf("private_credential_marker" to 5, "WRITE" to 0, "WRITE" to 4096)) {
            val file = File(temporary.newFolder(), "failures.bin")
            DataOutputStream(file.outputStream()).use {
                it.writeInt(0x414a4446); it.writeInt(3); it.writeInt(1)
                it.writeUTF(instance); it.writeUTF(launch)
                it.writeBoolean(true); it.writeUTF("STARTUP"); it.writeUTF("INTENT_JOURNAL")
                it.writeBoolean(true); it.writeUTF(reason); it.writeBoolean(true); it.writeInt(errno)
                it.writeBoolean(false); it.writeUTF("UNKNOWN"); it.writeBoolean(false)
            }
            val original = file.readBytes()
            val restored = ChrootRuntimeDiagnostics(file)
            assertFalse(restored.isHealthy)
            assertTrue(restored.snapshot().isEmpty())
            restored.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
            assertTrue(original.contentEquals(file.readBytes()))
            assertFalse(restored.latestUnknown(instance)!!.summary().contains("private_credential_marker"))
        }
    }

    @Test fun deadlineEvidenceFreezesMissingProofWithoutLateUpdatesInventingCompletion() {
        val file = File(temporary.newFolder(), "failures.bin")
        val firstEvidence = ChrootCompletionEvidence(ChrootStopTrigger.TASK_EXIT,
            ChrootCompletionEvidence.READY or ChrootCompletionEvidence.GO or ChrootCompletionEvidence.TASK_EXIT or
                ChrootCompletionEvidence.CLEANUP_SEEN or ChrootCompletionEvidence.CLEANUP_VERIFIED or
                ChrootCompletionEvidence.STDOUT_ENDED or ChrootCompletionEvidence.STDERR_ENDED)
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN, completionEvidence = firstEvidence)
        store.record(instance, launch, cleanup = ChrootCleanupResult.VERIFIED,
            completionEvidence = ChrootCompletionEvidence(ChrootStopTrigger.HELPER_EXIT, ChrootCompletionEvidence.ALL_FLAGS))
        val reloaded = ChrootRuntimeDiagnostics(file)
        assertTrue(reloaded.isHealthy)
        val evidence = reloaded.latestUnknown(instance)!!
        assertEquals(firstEvidence, evidence.completionEvidence)
        assertEquals(ChrootCleanupResult.UNKNOWN, evidence.cleanup)
        assertTrue(evidence.summary().endsWith(";trigger=TASK_EXIT;proof=127;pending=HELPER_EXIT"))
        val pendingCases = mapOf(
            0 to "CLEANUP,STDOUT_EOF,STDERR_EOF,HELPER_EXIT",
            ChrootCompletionEvidence.CLEANUP_SEEN to "CLEANUP_VERIFIED,STDOUT_EOF,STDERR_EOF,HELPER_EXIT",
            ChrootCompletionEvidence.HELPER_EXITED to "CLEANUP,STDOUT_EOF,STDERR_EOF,HELPER_STATUS",
            ChrootCompletionEvidence.ALL_FLAGS to "NONE"
        )
        pendingCases.forEach { (flags, pending) ->
            assertEquals(pending, ChrootCompletionEvidence(ChrootStopTrigger.CLEANUP, flags).pending())
        }
    }

    @Test fun unknownEvidenceFlagsAreRejectedWithoutOverwritingCommittedBytes() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN,
            completionEvidence = ChrootCompletionEvidence(ChrootStopTrigger.STOP, 0))
        val malformed = file.readBytes().also { it[it.lastIndex - 2] = 2 }
        file.writeBytes(malformed)
        val reloaded = ChrootRuntimeDiagnostics(file)
        assertFalse(reloaded.isHealthy)
        assertTrue(reloaded.snapshot().isEmpty())
        assertTrue(malformed.contentEquals(file.readBytes()))
        assertTrue(runCatching { ChrootCompletionEvidence(ChrootStopTrigger.STOP, -1) }.isFailure)
        assertTrue(runCatching { ChrootCompletionEvidence(ChrootStopTrigger.STOP, 512) }.isFailure)
        assertTrue(runCatching { ChrootCompletionEvidence(ChrootStopTrigger.STOP, ChrootCompletionEvidence.CLEANUP_VERIFIED) }.isFailure)
        assertTrue(runCatching { ChrootCompletionEvidence(ChrootStopTrigger.STOP, ChrootCompletionEvidence.HELPER_STATUS_VERIFIED) }.isFailure)
    }

    @Test fun normalVerifiedTasksDoNotCreateDiagnosticFilesOrEvictFailures() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, cleanup = ChrootCleanupResult.VERIFIED)
        assertFalse(file.exists())
        assertTrue(store.snapshot().isEmpty())
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
        val original = file.readBytes()
        repeat(100) { store.record(instance, "%024x".format(it), cleanup = ChrootCleanupResult.VERIFIED) }
        assertTrue(original.contentEquals(file.readBytes()))
        assertEquals(1, store.snapshot().size)
    }

    @Test fun keepsAtMost64FailedTasksAndLessThan64KiBOnDisk() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        val evidence = ChrootCompletionEvidence(ChrootStopTrigger.TASK_EXIT, ChrootCompletionEvidence.ALL_FLAGS)
        val audit = ChrootStopAudit(ChrootStopReason.CALLER_CANCELLED, Long.MAX_VALUE, Long.MAX_VALUE,
            ChrootSignalRequest(15, Long.MAX_VALUE, ChrootControlSendResult.ERROR),
            ChrootControlSend(Long.MAX_VALUE, ChrootControlKind.STOP, Long.MAX_VALUE, ChrootControlSendResult.REJECTED),
            ChrootNativeStopEvidence(ChrootNativeStopReason.SUPERVISION_ERROR, 15, 4095, Int.MAX_VALUE))
        repeat(80) { store.record(instance, "%024x".format(it), first, native, ChrootCleanupResult.UNKNOWN, evidence, audit) }
        assertEquals(64, store.snapshot().size)
        val reloaded = ChrootRuntimeDiagnostics(file)
        assertTrue(reloaded.isHealthy)
        assertEquals((16 until 80).map { "%024x".format(it) }, reloaded.snapshot().map { it.launchId })
        assertTrue(file.length() in 12..65_536L)
        assertTrue(reloaded.snapshot().all { it.completionEvidence == evidence })
        assertTrue(reloaded.snapshot().all { it.stopAudit == audit })
    }

    @Test fun corruptOrOversizedFilesAreUnavailableWithoutTrustingPartialEvidence() {
        for (corruption in listOf("trailing", "version", "oversized", "native")) {
            val file = File(temporary.newFolder(), "failures.bin")
            ChrootRuntimeDiagnostics(file).record(instance, launch, first, native, ChrootCleanupResult.UNKNOWN)
            when (corruption) {
                "trailing" -> file.appendBytes(byteArrayOf(0))
                "version" -> file.writeBytes(file.readBytes().also { it[7] = 5 })
                "oversized" -> file.writeBytes(ByteArray(65_537))
                "native" -> file.writeBytes(String(file.readBytes(), Charsets.ISO_8859_1)
                    .replace("supervision", "SECRETVALUE!").toByteArray(Charsets.ISO_8859_1))
            }
            val original = file.readBytes()
            val reloaded = ChrootRuntimeDiagnostics(file)
            assertFalse(corruption, reloaded.isHealthy)
            assertTrue(reloaded.snapshot().isEmpty())
            reloaded.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
            assertEquals(first, reloaded.latestUnknown(instance)!!.failure)
            assertTrue(original.contentEquals(file.readBytes()))
            assertFalse(reloaded.latestUnknown(instance)!!.summary().contains("SECRETVALUE"))
        }
    }

    @Test fun committedFirstFailureRemainsReadableBesideCrashPendingWithoutInventingCleanup() {
        val directory = temporary.newFolder()
        val file = File(directory, "failures.bin")
        ChrootRuntimeDiagnostics(file).record(instance, launch, first)
        val committed = file.readBytes()
        val pending = File(file.path + ".pending").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val journal = File(directory, "runtime.bin")
        ChrootRecoveryRepository(journal).recordIntent(instance, launch, ChrootFileIdentity(5, 19), "chat:fixture", 3)
        val recoveredJournal = ChrootRecoveryRepository(journal)
        assertTrue(recoveredJournal.canStart(instance))

        val restored = ChrootRuntimeDiagnostics(file)
        assertFalse(restored.isHealthy)
        val evidence = restored.latestForLaunches(instance, recoveredJournal.unknownLaunchIds(instance))!!
        assertEquals(first, evidence.failure)
        assertNull(evidence.cleanup)
        assertTrue(evidence.summary().contains("cleanup=UNRECORDED"))
        restored.record(instance, launch, nativeFailure = native)
        assertTrue(committed.contentEquals(file.readBytes()))
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(pending.readBytes()))
        assertEquals(native, restored.latestForLaunches(instance, setOf(launch))!!.nativeFailure)
    }

    @Test fun pendingWriteAndSymlinksNeverOverwriteAnotherFile() {
        for (linkTarget in listOf("file", "pending")) {
            val directory = temporary.newFolder()
            val file = File(directory, "failures.bin")
            val sentinel = File(directory, "sentinel").apply { writeText("must survive") }
            Files.createSymbolicLink((if (linkTarget == "file") file else File(file.path + ".pending")).toPath(), sentinel.toPath())
            val store = ChrootRuntimeDiagnostics(file)
            assertFalse(store.isHealthy)
            store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
            assertEquals("must survive", sentinel.readText())
            assertTrue(Files.isSymbolicLink((if (linkTarget == "file") file else File(file.path + ".pending")).toPath()))
        }
    }

    @Test fun writeFailureRetainsMemoryEvidenceAndDoesNotChangeRuntimeRecoveryJournal() {
        val directory = temporary.newFolder()
        val file = File(directory, "failures.bin")
        val journal = File(directory, "runtime.bin")
        val recovery = ChrootRecoveryRepository(journal)
        recovery.recordIntent(instance, launch, ChrootFileIdentity(5, 19), "chat:fixture", 3)
        recovery.recordCleanup(launch, ChrootCleanupResult.UNKNOWN)
        val journalBefore = journal.readBytes()
        val store = ChrootRuntimeDiagnostics(file) { throw IOException("private path must not be recorded") }
        store.record(instance, launch, first, cleanup = ChrootCleanupResult.UNKNOWN)
        assertFalse(store.isHealthy)
        assertEquals(first, store.latestUnknown(instance)!!.failure)
        assertTrue(journalBefore.contentEquals(journal.readBytes()))
        assertTrue(ChrootRecoveryRepository(journal).canStart(instance))
        assertFalse(store.latestUnknown(instance)!!.summary().contains("private"))
    }

    @Test fun concurrentNativeAndCleanupUpdatesPreserveBothAcrossReload() {
        val file = File(temporary.newFolder(), "failures.bin")
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, first)
        val executor = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val nativeUpdate = executor.submit { check(start.await(5, TimeUnit.SECONDS)); store.record(instance, launch, nativeFailure = native) }
            val cleanupUpdate = executor.submit { check(start.await(5, TimeUnit.SECONDS)); store.record(instance, launch, cleanup = ChrootCleanupResult.UNKNOWN) }
            start.countDown()
            nativeUpdate.get(5, TimeUnit.SECONDS)
            cleanupUpdate.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
        val restored = ChrootRuntimeDiagnostics(file).latestUnknown(instance)!!
        assertEquals(first, restored.failure)
        assertEquals(native, restored.nativeFailure)
        assertEquals(ChrootCleanupResult.UNKNOWN, restored.cleanup)
    }

    @Test fun invalidNativePayloadIsReducedToFixedClassificationWithoutSavingRawData() {
        val file = File(temporary.newFolder(), "failures.bin")
        val secret = "secret argv token and private stderr"
        val invalid = ChrootRuntimeFailure.nativeError(secret.toByteArray())
        val store = ChrootRuntimeDiagnostics(file)
        store.record(instance, launch, invalid, cleanup = ChrootCleanupResult.UNKNOWN)
        val restored = ChrootRuntimeDiagnostics(file).latestUnknown(instance)!!
        assertEquals(ChrootRuntimeFailureKind.INVALID_NATIVE_ERROR, restored.failure!!.kind)
        assertNull(restored.nativeFailure)
        assertFalse(String(file.readBytes(), Charsets.ISO_8859_1).contains(secret))
        assertFalse(restored.summary().contains(secret))
    }
}
