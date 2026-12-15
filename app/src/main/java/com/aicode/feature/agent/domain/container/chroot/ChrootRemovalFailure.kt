package com.aicode.feature.agent.domain.container.chroot

import java.io.IOException

internal enum class ChrootRemovalPhase {
    REVIEW, ROOT_STATE, PROFILE_SNAPSHOT, JOURNAL_CHECK, ROOT_SESSION, STOP_TASKS, INSTALLER_LOCK,
    NATIVE_REMOVE, PUBLISH_INSTANCE, FINISH_CONFIGURATION
}

internal enum class ChrootRemovalFailureReason { CHECK_FAILED, NATIVE_RESULT, NATIVE_PROTOCOL, TIMEOUT, JOURNAL }

internal class ChrootRemovalDiagnostic private constructor(
    val phase: ChrootRemovalPhase,
    val reason: ChrootRemovalFailureReason,
    val nativeStage: String?,
    val errno: Int?,
    val exit: Int?,
    val cleanup: String?,
    val stdoutBytes: Int? = null,
    val stderrBytes: Int? = null
) {
    fun summary(): String = buildString {
        append("phase=").append(phase.name).append(";reason=").append(reason.name)
        nativeStage?.let { append(";nativeStage=").append(it) }
        errno?.let { append(";errno=").append(it) }
        exit?.let { append(";exit=").append(it) }
        cleanup?.let { append(";cleanup=").append(it) }
        stdoutBytes?.let { append(";stdoutBytes=").append(it) }
        stderrBytes?.let { append(";stderrBytes=").append(it) }
    }

    companion object {
        private val nativeStages = setOf(
            "arguments", "protected_parent", "exclusive_instance", "exclusive_root", "exclusive_views",
            "manifest_create", "entry_create", "stream_header", "record_header", "record_path", "file_data",
            "runtime_layout", "existing_instance", "existing_root", "existing_manifest", "existing_views",
            "existing_manifest_header", "existing_manifest_records", "existing_anchors", "removal_receipt",
            "recovery_boot_id", "remove_parent_sync", "recovery_finalize", "recovery_parent_sync",
            "recovery_receipt_restore", "recovery_proc_process_references", "recovery_proc_task_references",
            "recovery_proc_threads", "recovery_receipt", "recovery_lock", "recovery_processes",
            "recovery_targets", "recovery_views", "recovery_rootfs", "root_mode", "recovery_busy",
            "scan_entry_limit", "scan_name_limit", "scan_depth_limit", "recovery_view_limit",
            "scan_mount_boundary", "scan_node_type"
        )
        private val cleanupStates = setOf("installed", "not_created", "removed", "cleanup_unknown", "reboot_required")

        fun check(phase: ChrootRemovalPhase, reason: ChrootRemovalFailureReason = ChrootRemovalFailureReason.CHECK_FAILED) =
            ChrootRemovalDiagnostic(phase, reason, null, null, null, null)

        fun native(stage: String, errno: Int, exit: Int, cleanup: String) = ChrootRemovalDiagnostic(
            ChrootRemovalPhase.NATIVE_REMOVE,
            ChrootRemovalFailureReason.NATIVE_RESULT,
            stage.takeIf { it in nativeStages } ?: "UNKNOWN",
            errno.takeIf { it in 0..4095 },
            exit.takeIf { it in -64..255 },
            cleanup.takeIf { it in cleanupStates }?.uppercase() ?: "UNKNOWN"
        )

        fun protocol(exit: Int, stdoutBytes: Int, stderrBytes: Int) = ChrootRemovalDiagnostic(
            ChrootRemovalPhase.NATIVE_REMOVE,
            ChrootRemovalFailureReason.NATIVE_PROTOCOL,
            null, null, exit.takeIf { it in -64..255 }, "CLEANUP_UNKNOWN",
            stdoutBytes.takeIf { it in 0..16 * 1024 },
            stderrBytes.takeIf { it in 0..16 * 1024 }
        )

        fun fromFailure(phase: ChrootRemovalPhase, failure: Exception): ChrootRemovalDiagnostic = when (failure) {
            is ChrootRemovalException -> failure.diagnostic
            is ChrootRemovalBusyException -> failure.diagnostic
            is ChrootJournalException -> ChrootRemovalDiagnostic(
                phase, ChrootRemovalFailureReason.JOURNAL, null, failure.diagnostic.errno, null, null)
            else -> check(phase)
        }
    }
}

internal class ChrootRemovalException(
    val diagnostic: ChrootRemovalDiagnostic,
    cause: Throwable? = null
) : IOException("CHROOT removal failed (${diagnostic.summary()})", cause)
