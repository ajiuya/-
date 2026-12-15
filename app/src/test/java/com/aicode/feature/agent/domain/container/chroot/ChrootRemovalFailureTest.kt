package com.aicode.feature.agent.domain.container.chroot

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.IOException

class ChrootRemovalFailureTest {
    @Test
    fun nativeFailureRetainsOnlyVerifiedDiagnosticFields() {
        val diagnostic = ChrootRemovalDiagnostic.native("recovery_proc_task_references", 13, 5, "cleanup_unknown")
        assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=recovery_proc_task_references;errno=13;exit=5;cleanup=CLEANUP_UNKNOWN",
            diagnostic.summary())
    }

    @Test
    fun scanBudgetFailureStagesRetainOnlyVerifiedDiagnosticFields() {
        for (stage in listOf("scan_entry_limit", "scan_name_limit", "scan_depth_limit", "recovery_view_limit")) {
            val diagnostic = ChrootRemovalDiagnostic.native(stage, 75, 5, "cleanup_unknown")
            assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=$stage;errno=75;exit=5;cleanup=CLEANUP_UNKNOWN",
                diagnostic.summary())
        }
    }

    @Test
    fun scanBudgetFailureStagesWithPrivateSuffixesAreNotExposed() {
        for (stage in listOf("scan_entry_limit", "scan_name_limit", "scan_depth_limit", "recovery_view_limit")) {
            for (suffix in listOf("\ncredential=private", ";path=/private/path")) {
                val diagnostic = ChrootRemovalDiagnostic.native(stage + suffix, 75, 5, "cleanup_unknown")
                assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=UNKNOWN;errno=75;exit=5;cleanup=CLEANUP_UNKNOWN",
                    diagnostic.summary())
                assertFalse(diagnostic.summary().contains("private"))
            }
        }
    }

    @Test
    fun scanBoundaryAndNodeTypeFailuresRetainOnlyVerifiedDiagnosticFields() {
        for (stage in listOf("scan_mount_boundary", "scan_node_type")) {
            val diagnostic = ChrootRemovalDiagnostic.native(stage, 18, 5, "cleanup_unknown")
            assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=$stage;errno=18;exit=5;cleanup=CLEANUP_UNKNOWN",
                diagnostic.summary())
        }
    }

    @Test
    fun scanBoundaryAndNodeTypeFailuresWithPrivateSuffixesAreNotExposed() {
        for (stage in listOf("scan_mount_boundary", "scan_node_type")) {
            for (suffix in listOf("\ncredential=private", ";path=/private/path")) {
                val diagnostic = ChrootRemovalDiagnostic.native(stage + suffix, 18, 5, "cleanup_unknown")
                assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=UNKNOWN;errno=18;exit=5;cleanup=CLEANUP_UNKNOWN",
                    diagnostic.summary())
                assertFalse(diagnostic.summary().contains("private"))
            }
        }
    }

    @Test
    fun unknownNativeLabelsAndOutOfRangeNumbersAreNotExposed() {
        for (stage in listOf("private_credential_marker", "recovery_receipt\ncredential=private")) {
            val diagnostic = ChrootRemovalDiagnostic.native(stage, 4096, 256, "private_credential_marker")
            assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=UNKNOWN;cleanup=UNKNOWN", diagnostic.summary())
            assertFalse(diagnostic.summary().contains("private"))
        }
        assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_RESULT;nativeStage=UNKNOWN;cleanup=UNKNOWN",
            ChrootRemovalDiagnostic.native("unknown", -1, -65, "unknown").summary())
    }

    @Test
    fun protocolFailureRetainsSignalExitAndBoundedLengths() {
        assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_PROTOCOL;exit=-35;cleanup=CLEANUP_UNKNOWN;stdoutBytes=0;stderrBytes=16384",
            ChrootRemovalDiagnostic.protocol(-35, 0, 16384).summary())
        for (exit in listOf(-64, -1, 0, 255)) {
            assertEquals(exit, ChrootRemovalDiagnostic.protocol(exit, 1, 2).exit)
            assertEquals(exit, ChrootRemovalDiagnostic.native("recovery_rootfs", 0, exit, "cleanup_unknown").exit)
        }
    }

    @Test
    fun protocolFailureDropsOutOfBoundsStatusAndLengthValues() {
        for (exit in listOf(-65, 256)) {
            assertEquals("phase=NATIVE_REMOVE;reason=NATIVE_PROTOCOL;cleanup=CLEANUP_UNKNOWN",
                ChrootRemovalDiagnostic.protocol(exit, -1, 16385).summary())
        }
    }

    @Test
    fun ordinaryExceptionTextAndCausesNeverEnterTheSummary() {
        val failure = IOException("credential=private", IOException("/private/path"))
        assertEquals("phase=ROOT_SESSION;reason=CHECK_FAILED",
            ChrootRemovalDiagnostic.fromFailure(ChrootRemovalPhase.ROOT_SESSION, failure).summary())
    }

    @Test
    fun typedFailuresKeepTheirOriginalPhaseAcrossWrappingBoundaries() {
        val diagnostic = ChrootRemovalDiagnostic.native("existing_manifest_records", 71, 5, "cleanup_unknown")
        val failure = ChrootRemovalException(diagnostic, IOException("credential=private"))
        assertSame(diagnostic, ChrootRemovalDiagnostic.fromFailure(ChrootRemovalPhase.REVIEW, failure))
        assertFalse(failure.message.orEmpty().contains("private"))
        val busy = ChrootRemovalBusyException()
        assertSame(busy.diagnostic, ChrootRemovalDiagnostic.fromFailure(ChrootRemovalPhase.REVIEW, busy))
    }

    @Test
    fun journalFailuresRetainBoundedErrnoWithoutPrivateExceptionText() {
        val failure = ChrootJournalException(ChrootJournalFailureReason.CORRUPT, 28, IOException("credential=private"))
        assertEquals("phase=JOURNAL_CHECK;reason=JOURNAL;errno=28",
            ChrootRemovalDiagnostic.fromFailure(ChrootRemovalPhase.JOURNAL_CHECK, failure).summary())
    }
}
