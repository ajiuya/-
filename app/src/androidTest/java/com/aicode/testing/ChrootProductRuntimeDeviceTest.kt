package com.aicode.testing

import android.system.Os
import android.system.OsConstants
import androidx.core.content.FileProvider
import com.aicode.testing.ChrootProductTrace.Kind
import com.aicode.testing.ChrootProductTrace.Phase
import com.aicode.feature.agent.domain.container.chroot.ChrootFileIdentity
import com.aicode.feature.agent.domain.container.chroot.ChrootHostViewInvocation
import com.aicode.feature.agent.domain.container.chroot.ChrootPendingWriteReview
import com.aicode.feature.agent.domain.container.chroot.ChrootReviewedFile
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteOp
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeTaskResult
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.tool.WorkspaceFileLock
import com.aicode.feature.agent.presentation.component.ChrootWriteReviewViewModel
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.CapturedLocalFolderRoot
import com.aicode.feature.workspace.domain.FileBackendRouting
import com.aicode.feature.workspace.domain.FileReadTooLargeException
import com.aicode.feature.workspace.domain.FileTransferService
import com.aicode.feature.workspace.domain.FileUploadInputs
import com.aicode.feature.workspace.domain.LocalFolderGrant
import com.aicode.feature.workspace.domain.LocalFolderSnapshot
import com.aicode.feature.workspace.domain.TransferResult
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.localRootPath
import com.aicode.feature.workspace.domain.readBytesBounded
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.AfterClass
import org.junit.BeforeClass
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.atomic.AtomicBoolean

@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ChrootProductRuntimeDeviceTest {
    @Test fun a_noSessionAndUserCreate() = runBlocking {
        fixture().runCase(ChrootProductCase.A_CREATE) {
            productRequire(factory.bootstrapCount == 1 && factory.currentSession.value != null &&
                recovery.snapshot().isEmpty() && factory.registeredProcessCount.value == 0, "prepared_without_product_tasks")
            createFromUser()
        }
    }

    @Test fun b_captureAndOwnerBinding() = runBlocking {
        fixture().runCase(ChrootProductCase.B_AUTHORIZATION) {
            val installed = checkNotNull(instance)
            val bootstrap = factory.bootstrapCount
            val launches = recovery.snapshot().size
            val authorized = captureCurrent()
            val repeated = captureCurrent()
            productRequire(authorized.owner == owner && repeated.digest == authorized.digest &&
                repeated.binding === authorized.binding && manager.instanceState(installed.id).authorizedOwners == 1 &&
                facade.state(installedProfile()).authorizedOwners == 1, "exact_owner_binding_reused")
            productRequire(facade.pendingAuthorizations.value.isEmpty(), "capture_without_owner_prompt")
            evidence.check("captureWithoutOwnerPrompt", true)
            evidence.check("exactOwnerBindingReused", true)

            val otherOwner = RuntimeOwner(RuntimeOwnerKind.PLUGIN, owner.scopeId)
            val other = captureCurrent(otherOwner)
            productRequire(other.owner == otherOwner && other.digest != authorized.digest &&
                other.binding !== authorized.binding && manager.instanceState(installed.id).authorizedOwners == 2,
                "other_owner_binding_separate")
            other.checkCurrent()
            commands.revokeOwner(otherOwner)
            productRequire(runCatching { other.checkCurrent() }.isFailure &&
                manager.instanceState(installed.id).authorizedOwners == 1, "other_owner_revoked_independently")
            authorized.checkCurrent()
            evidence.check("otherOwnerBindingIsolated", true)

            val otherCurrent = AtomicBoolean(true)
            val otherFingerprint = captureCurrent(owner, "$sourceFingerprint-other") {
                checkCurrent()
                if (!otherCurrent.get()) throw CancellationException("product_other_source_changed")
            }
            productRequire(otherFingerprint.digest != authorized.digest && otherFingerprint.binding !== authorized.binding &&
                manager.instanceState(installed.id).authorizedOwners == 1, "other_fingerprint_binding_separate")
            otherCurrent.set(false)
            productRequire(runCatching { otherFingerprint.checkCurrent() }.isFailure, "other_fingerprint_source_revoked")
            authorized.checkCurrent()
            evidence.check("otherFingerprintBindingIsolated", true)

            val cancelOwner = RuntimeOwner(RuntimeOwnerKind.AGENT, "cancel-$runId")
            val cancelled = AtomicBoolean(false)
            val captured = captureCurrent(cancelOwner) {
                checkCurrent()
                if (cancelled.get()) throw CancellationException("product_cancel_source_changed")
            }
            cancelled.set(true)
            productRequire(runCatching { captured.checkCurrent() }.isFailure && runCatching {
                captureCurrent(cancelOwner) { throw CancellationException("product_cancel_source_changed") }
            }.isFailure, "cancelled_source_capture_rejected")
            commands.revokeOwner(cancelOwner)
            authorized.checkCurrent()
            evidence.check("cancelledSourceCaptureRejected", true)
            productRequire(factory.bootstrapCount == bootstrap && recovery.snapshot().size == launches &&
                factory.registeredProcessCount.value == 0 && facade.pendingAuthorizations.value.isEmpty(), "capture_without_task_launch")
            evidence.check("captureWithoutTaskLaunch", true)
        }
    }

    @Test fun c_stdioExit37AndPublicEarliestEof() = runBlocking {
        fixture().runCase(ChrootProductCase.C_STDIO) {
            val expectedGroups = AndroidIdentity.groups().filter { it == 3003 }
            val resolver = File(context.filesDir, "chroot-dns/${checkNotNull(instance).id}/resolv.conf")
            val resolverSize = Os.lstat(resolver.path).st_size
            productRequire(resolverSize in 1..4096, "guest_resolver_source_bound")
            val expectedResolver = Files.readAllBytes(resolver.toPath()).toString(Charsets.US_ASCII)
            val script = """
                set -eu
                export LC_ALL=C
                printf 'identity_begin\n'
                /bin/busybox id -u
                /bin/busybox id -g
                /bin/busybox awk '/^Groups:/{print}' /proc/self/status
                /bin/busybox awk '/^Cap(Inh|Prm|Eff|Bnd|Amb):|^NoNewPrivs:/{print}' /proc/self/status
                probe="/etc/ajiu-product-${'$'}1"
                test ! -e "${'$'}probe"
                test ! -L "${'$'}probe"
                (set -C; printf 'product_rootfs_probe\n' > "${'$'}probe")
                test "${'$'}(/bin/busybox cat "${'$'}probe")" = product_rootfs_probe
                /bin/busybox rm "${'$'}probe"
                test ! -e "${'$'}probe"
                test ! -L "${'$'}probe"
                printf 'root_writable\n'
                printf '%s' "${'$'}2" > /tmp/expected_dns
                /bin/busybox cmp -s /etc/resolv.conf /tmp/expected_dns
                printf 'dns_offline\n'
                test "${'$'}HOME" = /root
                test "${'$'}PWD" = /root/workspace
                printf 'home_ok\nidentity_end\n'
                printf 'product_stderr\n' >&2
                exit 37
            """.trimIndent()
            val process = startStdio(listOf("/bin/sh", "-c", script, "product-identity", runId, expectedResolver))
            useProcess(process) {
                val output = collect(process)
                requireExit(output.task, 37, "stdio_task_exit_37")
                productRequire(output.stderr.contentEquals("product_stderr\n".toByteArray()), "stdio_exact_stderr")
                val lines = output.stdout.toString(Charsets.US_ASCII).lineSequence().filter(String::isNotEmpty).toList()
                productRequire(lines.size == 14 && lines.first() == "identity_begin" && lines.last() == "identity_end", "stdio_identity_markers")
                productRequire(lines[1] == "0" && lines[2] == "0", "guest_root_uid_gid")
                val groups = parseGroups(lines[3].substringAfter(':'))
                productRequire(groups == expectedGroups, "guest_frozen_inet_group_only")
                evidence.check("guestUidGroups", true)
                val status = lines.subList(4, 10).associate { it.substringBefore(':') to it.substringAfter(':').trim() }
                productRequire(listOf("CapInh", "CapAmb").all { status[it]?.toLongOrNull(16) == 0L } &&
                    listOf("CapPrm", "CapEff", "CapBnd").all { status[it]?.toLongOrNull(16) == 0x800000fbL },
                    "guest_exact_capability_allowlist")
                productRequire(status["NoNewPrivs"] == "1", "guest_no_new_privs")
                productRequire(lines[10] == "root_writable" && lines[11] == "dns_offline" && lines[12] == "home_ok", "guest_writable_dns_home")
                evidence.check("guestCapabilitiesScoped", true)
                evidence.check("guestNoNewPrivs", true)
                evidence.check("guestRootWritable", true)
                evidence.check("guestFixedDnsOffline", true)
                evidence.check("guestHome", true)
                evidence.check("stdioExit37", true)
            }
            val eof = startStdio(listOf("/bin/sh", "-c", "/bin/busybox cat; printf 'public_eof_ok\\n'; exit 0"))
            useProcess(eof) {
                eof.outputStream.close()
                val output = collect(eof)
                requireExit(output.task, 0, "public_earliest_eof_task")
                productRequire(output.stdout.contentEquals("public_eof_ok\n".toByteArray()) && output.stderr.isEmpty(), "public_earliest_eof_output")
                evidence.check("publicEarliestEof", true)
                evidence.check("publicEofAfterFacadeReady", true)
                evidence.check("preAttachEofCoveredByFixedFdSuite", true)
            }
            if (pythonEnabled) {
                productRequire(hostDirectoryEnabled, "python_host_directory_mode_required")
                evidence.check("pythonInstallUsesNetwork", true)
                evidence.persist()
                val install = startStdio(listOf("/sbin/apk", "add", "--no-cache", "python3"), timeoutMs = 120_000L)
                useProcess(install) {
                    val output = collect(install, timeoutMs = 120_000L)
                    requireExit(output.task, 0, "python_install_task_exit")
                    evidence.check("pythonInstalledInDedicatedRootfs", true)
                }
                val version = startStdio(listOf("/usr/bin/python3", "--version"))
                useProcess(version) {
                    val output = collect(version)
                    requireExit(output.task, 0, "python_version_task_exit")
                    productRequire(Regex("Python 3\\.[0-9]+\\.[0-9]+\\n").matches(output.stdout.toString(Charsets.US_ASCII)) &&
                        output.stderr.isEmpty(), "python_installed_version_output")
                    evidence.check("pythonVersionVerified", true)
                }
                val ordinaryScript = """
                    import errno, os
                    root = os.path.join("/", "run", "ajiu" + "-host")
                    try:
                        os.lstat(root)
                    except OSError as error:
                        assert error.errno in (errno.ENOENT, errno.EACCES, errno.EPERM)
                    else:
                        raise AssertionError("ordinary call exposed host view")
                    print("python_no_host_view")
                """.trimIndent()
                val ordinaryCommand = "/usr/bin/python3 -c '$ordinaryScript'"
                val ordinary = commands.exec(authorizedCapture(), ordinaryCommand, timeoutMs = 30_000L)
                productRequire(ordinary.exitCode == 0 && !ordinary.outputTruncated && ordinary.output == "python_no_host_view\n" &&
                    writeReviews.pending.value.isEmpty(), "python_ordinary_call_without_host_view")
                evidence.check("hostDirectoryAbsentWithoutInvocation", true)
                val hostScript = """
                    import errno, os, socket
                    root = os.path.join("/", "run", "ajiu" + "-host")
                    path = os.path.join(root, "sys" + "tem", "etc", "ho" + "sts")
                    with open(path, "rb") as source:
                        data = source.read(65537)
                    assert 0 < len(data) <= 65536
                    for parts in (("data", "user"), ("proc",), ("data", "adb")):
                        try:
                            os.lstat(os.path.join(root, *parts))
                        except OSError as error:
                            assert error.errno in (errno.ENOENT, errno.EACCES, errno.EPERM)
                        else:
                            raise AssertionError("excluded host tree exposed")
                    assert os.getuid() == 0 and os.getgid() == 0
                    assert sorted(os.getgroups()) == [${expectedGroups.joinToString(", ")}]
                    with open("/proc/self/status", encoding="ascii") as source:
                        status = dict(line.split(":", 1) for line in source if ":" in line)
                    assert all(int(status[key], 16) == 0 for key in ("CapInh", "CapAmb"))
                    assert all(int(status[key], 16) == 0x800000fb for key in ("CapPrm", "CapEff", "CapBnd"))
                    assert status["NoNewPrivs"].strip() == "1"
                    with socket.socket(socket.AF_INET, socket.SOCK_STREAM):
                        pass
                    print("python_host_view_ok:" + str(len(data)))
                """.trimIndent()
                val host = withContext(ChrootHostViewInvocation.forCall(authorizedCapture(), owner.scopeId, ::checkCurrent)) {
                    commands.exec(authorizedCapture(), "/usr/bin/python3 -c '$hostScript'", timeoutMs = 30_000L)
                }
                productRequire(host.exitCode == 0 && !host.outputTruncated &&
                    Regex("python_host_view_ok:[1-9][0-9]{0,4}\\n").matches(host.output) &&
                    host.output.substringAfter(':').trim().toIntOrNull()?.let { it in 1..65536 } == true &&
                    writeReviews.pending.value.isEmpty(),
                    "python_host_view_exact_read_and_scoped_identity")
                evidence.check("hostDirectoryPythonRead", true)
                evidence.check("hostDirectoryPrivateTreesExcluded", true)
                evidence.check("hostDirectoryGuestRootNetworkPreserved", true)
                val ordinaryAfter = commands.exec(authorizedCapture(), ordinaryCommand, timeoutMs = 30_000L)
                productRequire(ordinaryAfter.exitCode == 0 && !ordinaryAfter.outputTruncated &&
                    ordinaryAfter.output == "python_no_host_view\n" && writeReviews.pending.value.isEmpty(),
                    "python_host_view_not_retained_by_ordinary_call")
                evidence.check("hostDirectoryNotRetainedAfterInvocation", true)
                awaitAllKnownWrappers()
                verifyClosedJournal()
            }
            requireUsable()
            productRequire(context.cacheDir.path == "/data/user/0/com.moli.debug/cache" &&
                runId.matches(Regex("[0-9a-f]{24}")), "reviewed_real_cache_path")
            val cacheStat = Os.lstat(context.cacheDir.path)
            productRequire(OsConstants.S_ISDIR(cacheStat.st_mode) && cacheStat.st_uid == AndroidIdentity.uid(), "reviewed_real_cache_directory")
            val reviewRoot = File(context.cacheDir, "chroot-review-fixtures")
            if (!Files.exists(reviewRoot.toPath(), NOFOLLOW_LINKS)) {
                Files.createDirectory(reviewRoot.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }
            val rootStat = Os.lstat(reviewRoot.path)
            productRequire(OsConstants.S_ISDIR(rootStat.st_mode) && rootStat.st_uid == AndroidIdentity.uid() &&
                rootStat.st_mode and 511 == 448, "reviewed_private_root_directory")
            val directory = File(reviewRoot, runId)
            Files.createDirectory(directory.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            val directoryStat = Os.lstat(directory.path)
            productRequire(OsConstants.S_ISDIR(directoryStat.st_mode) && directoryStat.st_uid == AndroidIdentity.uid() &&
                directoryStat.st_mode and 511 == 448, "reviewed_fresh_private_directory")
            val original = File(directory, "original.txt")
            val control = File(directory, "control.txt")
            val originalBytes = "product_original_$runId\n".toByteArray(Charsets.US_ASCII)
            val approvedBytes = "product_approved_$runId\n".toByteArray(Charsets.US_ASCII)
            val controlBytes = "product_control_$runId\n".toByteArray(Charsets.US_ASCII)
            val ownedFiles = linkedMapOf<File, ChrootFileIdentity>()
            val reviewedProcesses = mutableListOf<LocalRuntimeProcess>()
            val expectedReviewedProcesses = if (pythonEnabled) 6 else 3
            var expectedFinalBytes = approvedBytes
            fun checkDirectory() {
                requireUsable()
                for ((file, expected) in listOf(context.cacheDir to cacheStat, reviewRoot to rootStat, directory to directoryStat)) {
                    val now = Os.lstat(file.path)
                    productRequire(OsConstants.S_ISDIR(now.st_mode) && now.st_uid == AndroidIdentity.uid() &&
                        now.st_mode == expected.st_mode && now.st_dev == expected.st_dev && now.st_ino == expected.st_ino,
                        "reviewed_directory_identity_stable")
                }
            }
            fun checkFile(file: File, expectedBytes: ByteArray) {
                checkDirectory()
                val identity = checkNotNull(ownedFiles[file])
                val before = Os.lstat(file.path)
                productRequire(OsConstants.S_ISREG(before.st_mode) && before.st_uid == AndroidIdentity.uid() &&
                    before.st_mode and 511 == 384 && before.st_nlink == 1L && before.st_size == expectedBytes.size.toLong() &&
                    before.st_dev == identity.device && before.st_ino == identity.inode, "reviewed_original_file_identity")
                val fd = Os.open(file.path, OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
                try {
                    val opened = Os.fstat(fd)
                    productRequire(opened.st_dev == before.st_dev && opened.st_ino == before.st_ino && opened.st_mode == before.st_mode &&
                        opened.st_uid == before.st_uid && opened.st_nlink == 1L && opened.st_size == before.st_size, "reviewed_open_nofollow_identity")
                    val bytes = ByteArray(expectedBytes.size)
                    var at = 0
                    while (at < bytes.size) {
                        val count = Os.read(fd, bytes, at, bytes.size - at)
                        productRequire(count > 0, "reviewed_original_read_progress")
                        at += count
                    }
                    productRequire(Os.read(fd, ByteArray(1), 0, 1) == 0 && bytes.contentEquals(expectedBytes), "reviewed_original_exact_bytes")
                    val after = Os.lstat(file.path)
                    productRequire(after.st_dev == before.st_dev && after.st_ino == before.st_ino && after.st_mode == before.st_mode &&
                        after.st_uid == before.st_uid && after.st_nlink == 1L && after.st_size == before.st_size &&
                        after.st_mtime == before.st_mtime && after.st_ctime == before.st_ctime, "reviewed_original_stable_read")
                } finally { Os.close(fd) }
            }
            fun checkFiles(expectedOriginal: ByteArray) {
                checkFile(original, expectedOriginal)
                checkFile(control, controlBytes)
                productRequire(directory.listFiles()?.map { it.name }?.toSet() == setOf(original.name, control.name), "reviewed_only_owned_files")
            }
            suspend fun awaitReview(process: LocalRuntimeProcess, op: ChrootWriteOp, size: Int): ChrootPendingWriteReview {
                val pending = withTimeout(10_000L) { writeReviews.pending.first { it.isNotEmpty() } }.single()
                checkCurrent()
                productRequire(pending.sessionId == owner.scopeId && pending.launchId == process.launchId &&
                    pending.review.id > 0 && pending.review.op == op && pending.review.offset == 0L &&
                    pending.review.size == size && pending.review.path == original.path, "reviewed_exact_pending_operation")
                return pending
            }
            withCleanup(cleanup = emptyList(), observe = { failure ->
                evidence.check("reviewedFixtureRetained", true)
                if (failure == null) {
                    productRequire(reviewedProcesses.size == expectedReviewedProcesses && reviewedProcesses.all {
                        it.cleanupState.value == LocalRuntimeCleanup.VERIFIED
                    } && writeReviews.pending.value.isEmpty(), "reviewed_cleanup_requires_verified_processes")
                    checkFiles(expectedFinalBytes)
                    for ((file, identity) in ownedFiles) {
                        checkDirectory()
                        val now = Os.lstat(file.path)
                        productRequire(OsConstants.S_ISREG(now.st_mode) && now.st_uid == AndroidIdentity.uid() &&
                            now.st_mode and 511 == 384 && now.st_nlink == 1L &&
                            now.st_dev == identity.device && now.st_ino == identity.inode, "reviewed_delete_owned_file_only")
                        Files.delete(file.toPath())
                    }
                    checkDirectory()
                    productRequire(directory.listFiles()?.isEmpty() == true, "reviewed_delete_empty_directory_only")
                    Files.delete(directory.toPath())
                    evidence.check("reviewedFixtureRetained", false)
                    evidence.check("reviewedFixtureRemovedAfterVerified", true)
                }
            }) {
                for ((file, bytes) in listOf(original to originalBytes, control to controlBytes)) {
                    checkDirectory()
                    val fd = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or
                        OsConstants.O_CLOEXEC or OsConstants.O_NOFOLLOW, 384)
                    try {
                        val opened = Os.fstat(fd)
                        val named = Os.lstat(file.path)
                        productRequire(OsConstants.S_ISREG(named.st_mode) && named.st_uid == AndroidIdentity.uid() &&
                            named.st_mode and 511 == 384 && named.st_nlink == 1L && named.st_size == 0L &&
                            named.st_dev == opened.st_dev && named.st_ino == opened.st_ino && named.st_mode == opened.st_mode,
                            "reviewed_created_file_nofollow_identity")
                        ownedFiles[file] = ChrootFileIdentity(named.st_dev, named.st_ino)
                        var at = 0
                        while (at < bytes.size) {
                            val count = Os.write(fd, bytes, at, bytes.size - at)
                            productRequire(count > 0, "reviewed_fixture_write_progress")
                            at += count
                        }
                        Os.fsync(fd)
                    } finally { Os.close(fd) }
                }
                checkFiles(originalBytes)
                val reviewed = ChrootReviewedFile(original.path, ChrootFileIdentity(directoryStat.st_dev, directoryStat.st_ino),
                    checkNotNull(ownedFiles[original]), readOnly = false)
                productRequire(reviewed.path == "/data/user/0/com.moli.debug/cache/chroot-review-fixtures/$runId/original.txt" &&
                    reviewed.guestPath == "/run/ajiu-reviewed/original.txt" && authorizedCapture().owner == owner &&
                    owner.kind == RuntimeOwnerKind.AGENT && owner.scopeId == "product-$runId" && writeReviews.pending.value.isEmpty(),
                    "reviewed_exact_host_path_and_owner")
                val readScript = """
                    set -eu
                    path="/run/ajiu-reviewed/${'$'}1${'$'}2"
                    /bin/busybox cat "${'$'}path"
                """.trimIndent()
                val reader = startReviewed(reviewed, listOf("/bin/sh", "-c", readScript, "product-reviewed-read", "original", ".txt"))
                    .also { reviewedProcesses += it }
                useProcess(reader) {
                    val output = collect(reader)
                    requireExit(output.task, 0, "reviewed_read_task_exit")
                    productRequire(output.stdout.contentEquals(originalBytes) && output.stderr.isEmpty() &&
                        writeReviews.pending.value.isEmpty(), "reviewed_read_without_approval")
                    checkFiles(originalBytes)
                    evidence.check("reviewedReadWithoutApproval", true)
                }
                val writeScript = """
                    set -eu
                    path="/run/ajiu-reviewed/${'$'}1${'$'}2"
                    printf '%s\n' "${'$'}3" > "${'$'}path"
                    printf 'reviewed_write_ok\n'
                """.trimIndent()
                val argv = listOf("/bin/sh", "-c", writeScript, "product-reviewed-write", "original", ".txt", "product_approved_$runId")
                val denied = startReviewed(reviewed, argv).also { reviewedProcesses += it }
                lateinit var deniedRequest: ChrootPendingWriteReview
                useProcess(denied) {
                    val output = scope.async(Dispatchers.IO) { collect(denied) }
                    withCleanup(cleanup = listOf({ settle(denied) }, { output.cancelAndJoin() })) {
                        val pending = awaitReview(denied, ChrootWriteOp.TRUNCATE, 0)
                        deniedRequest = pending
                        checkFiles(originalBytes)
                        productRequire(!writeReviews.resolve("other-$runId", pending, allowOnce = true) &&
                            writeReviews.pending.value.singleOrNull() === pending, "reviewed_wrong_session_rejected")
                        checkFiles(originalBytes)
                        evidence.check("reviewedTruncateHeldOriginal", true)
                        evidence.check("reviewedWrongSessionRejected", true)
                        productRequire(writeReviews.resolve(owner.scopeId, pending, allowOnce = false), "reviewed_truncate_denied_once")
                        productRequire(!writeReviews.resolve(owner.scopeId, pending, allowOnce = true), "reviewed_denial_not_reusable")
                        val result = output.await()
                        val task = result.task
                        productRequire(task is LocalRuntimeTaskResult.Exited && task.code?.let { it in 1..255 } == true &&
                            task.signal == null && result.stdout.isEmpty() && result.stderr.isNotEmpty() && writeReviews.pending.value.isEmpty(),
                            "reviewed_denied_script_failed")
                        checkFiles(originalBytes)
                        evidence.check("reviewedDeniedOriginalUnchanged", true)
                    }
                }
                val approved = startReviewed(reviewed, argv).also { reviewedProcesses += it }
                useProcess(approved) {
                    val output = scope.async(Dispatchers.IO) { collect(approved) }
                    withCleanup(cleanup = listOf({ settle(approved) }, { output.cancelAndJoin() })) {
                        productRequire(approved.launchId != denied.launchId, "reviewed_approval_new_launch")
                        val truncate = awaitReview(approved, ChrootWriteOp.TRUNCATE, 0)
                        checkFiles(originalBytes)
                        productRequire(!writeReviews.resolve(owner.scopeId, deniedRequest, allowOnce = true) &&
                            writeReviews.pending.value.singleOrNull() === truncate, "reviewed_old_launch_decision_rejected")
                        productRequire(writeReviews.resolve(owner.scopeId, truncate, allowOnce = true), "reviewed_truncate_approved_once")
                        val write = awaitReview(approved, ChrootWriteOp.PWRITE, approvedBytes.size)
                        productRequire(write !== truncate && write.review.id > truncate.review.id, "reviewed_separate_write_request")
                        checkFiles(byteArrayOf())
                        productRequire(!writeReviews.resolve(owner.scopeId, truncate, allowOnce = true) &&
                            writeReviews.pending.value.singleOrNull() === write, "reviewed_truncate_not_write_approval")
                        checkFiles(byteArrayOf())
                        evidence.check("reviewedWriteHeldAfterTruncate", true)
                        productRequire(writeReviews.resolve(owner.scopeId, write, allowOnce = true), "reviewed_pwrite_approved_once")
                        productRequire(!writeReviews.resolve(owner.scopeId, write, allowOnce = true), "reviewed_pwrite_not_reusable")
                        val result = output.await()
                        requireExit(result.task, 0, "reviewed_approved_script_exit")
                        productRequire(result.stdout.contentEquals("reviewed_write_ok\n".toByteArray(Charsets.US_ASCII)) &&
                            result.stderr.isEmpty() && writeReviews.pending.value.isEmpty(), "reviewed_approved_script_exact_output")
                        checkFiles(approvedBytes)
                        evidence.check("reviewedApprovedOriginalExact", true)
                        evidence.check("reviewedControlFileUnchanged", true)
                    }
                }
                if (pythonEnabled) {
                    val viewModel = ChrootWriteReviewViewModel(writeReviews)
                    val pythonRead = """
                        import os, sys
                        path = os.path.join("/", "run", "ajiu" + "-reviewed", "".join(sys.argv[1:3]))
                        with open(path, "rb", buffering=0) as source:
                            sys.stdout.buffer.write(source.read())
                    """.trimIndent()
                    val pythonReader = startReviewed(reviewed, listOf("/usr/bin/python3", "-c", pythonRead, "original", ".txt"))
                        .also { reviewedProcesses += it }
                    useProcess(pythonReader) {
                        val output = collect(pythonReader)
                        requireExit(output.task, 0, "python_reviewed_read_task_exit")
                        productRequire(output.stdout.contentEquals(approvedBytes) && output.stderr.isEmpty() &&
                            viewModel.pending.value.isEmpty(), "python_reviewed_read_without_approval")
                        checkFiles(approvedBytes)
                        evidence.check("pythonReviewedReadWithoutApproval", true)
                    }
                    val pythonPayload = "python_prefix_v1\n".toByteArray(Charsets.US_ASCII)
                    productRequire(pythonPayload.size <= approvedBytes.size, "python_reviewed_payload_within_original_size")
                    val pythonExpected = approvedBytes.copyOf().also { pythonPayload.copyInto(it) }
                    val pythonWrite = """
                        import os, sys
                        path = os.path.join("/", "run", "ajiu" + "-reviewed", "".join(sys.argv[1:3]))
                        payload = sys.argv[3].encode("ascii")
                        with open(path, "r+b", buffering=0) as target:
                            assert target.seek(0) == 0
                            assert target.write(payload) == len(payload)
                        print("python_reviewed_write_ok")
                    """.trimIndent()
                    val pythonArgv = listOf("/usr/bin/python3", "-c", pythonWrite, "original", ".txt", pythonPayload.toString(Charsets.US_ASCII))
                    val pythonDenied = startReviewed(reviewed, pythonArgv).also { reviewedProcesses += it }
                    useProcess(pythonDenied) {
                        val output = scope.async(Dispatchers.IO) { collect(pythonDenied) }
                        withCleanup(cleanup = listOf({ settle(pythonDenied) }, { output.cancelAndJoin() })) {
                            val pending = awaitReview(pythonDenied, ChrootWriteOp.PWRITE, pythonPayload.size)
                            productRequire(viewModel.pending.value.singleOrNull() === pending && pythonDenied.isAlive,
                                "python_reviewed_denial_current_request")
                            checkFiles(approvedBytes)
                            evidence.check("pythonReviewedPwriteHeldOriginal", true)
                            productRequire(viewModel.resolve(owner.scopeId, pending, allowOnce = false), "python_reviewed_pwrite_denied_once")
                            val result = output.await()
                            val task = result.task
                            productRequire(task is LocalRuntimeTaskResult.Exited && task.code?.let { it in 1..255 } == true &&
                                task.signal == null && result.stdout.isEmpty() && result.stderr.isNotEmpty() &&
                                viewModel.pending.value.isEmpty(), "python_reviewed_denied_operation_failed")
                            checkFiles(approvedBytes)
                            evidence.check("pythonReviewedDeniedOriginalUnchanged", true)
                        }
                    }
                    val pythonApproved = startReviewed(reviewed, pythonArgv).also { reviewedProcesses += it }
                    useProcess(pythonApproved) {
                        val output = scope.async(Dispatchers.IO) { collect(pythonApproved) }
                        withCleanup(cleanup = listOf({ settle(pythonApproved) }, { output.cancelAndJoin() })) {
                            productRequire(pythonApproved.launchId != pythonDenied.launchId, "python_reviewed_approval_new_launch")
                            val pending = awaitReview(pythonApproved, ChrootWriteOp.PWRITE, pythonPayload.size)
                            productRequire(viewModel.pending.value.singleOrNull() === pending && pythonApproved.isAlive,
                                "python_reviewed_approval_current_request")
                            checkFiles(approvedBytes)
                            evidence.check("pythonReviewedApproveHeldOriginal", true)
                            productRequire(viewModel.resolve(owner.scopeId, pending, allowOnce = true), "python_reviewed_pwrite_approved_once")
                            val result = output.await()
                            requireExit(result.task, 0, "python_reviewed_approved_operation_exit")
                            productRequire(result.stdout.contentEquals("python_reviewed_write_ok\n".toByteArray(Charsets.US_ASCII)) &&
                                result.stderr.isEmpty() && viewModel.pending.value.isEmpty(), "python_reviewed_approved_exact_output")
                            expectedFinalBytes = pythonExpected
                            checkFiles(expectedFinalBytes)
                            evidence.check("pythonReviewedApprovedExactPrefix", true)
                            evidence.check("pythonReviewedControlFileUnchanged", true)
                        }
                    }
                }
                awaitAllKnownWrappers()
                verifyClosedJournal()
            }
        }
    }

    @Test fun d_ptyResizeAndCtrlCD() = runBlocking {
        fixture().runCase(ChrootProductCase.D_PTY) {
            val interrupt = """
                set -m
                test "${'$'}(/bin/busybox stty size)" = '24 80' || exit 90
                /bin/busybox stty -echo || exit 91
                printf 'pty_resize_ready\n'
                IFS= read -r resized
                test "${'$'}resized" = resize || exit 92
                test "${'$'}(/bin/busybox stty size)" = '40 100' || exit 93
                printf 'pty_resize_ok\n'
                /bin/busybox sh -c 'trap "echo pty_interrupt_ok; exit 43" INT; printf "pty_interrupt_ready\n"; IFS= read -r line; exit 94'
                test "${'$'}?" = 43 || exit 95
                printf 'pty_ctrl_c_ok\n'
                exit 39
            """.trimIndent()
            val first = startPty(listOf("/bin/sh", "-c", interrupt))
            useProcess(first) {
                val markers = MarkerReader(first.inputStream, listOf("pty_resize_ready", "pty_interrupt_ready"))
                val output = scope.async(Dispatchers.IO) { runInterruptible { markers.read() } }
                val errors = scope.async(Dispatchers.IO) { ChrootProductFixture.readBounded(first.errorStream) }
                withCleanup(cleanup = listOf({ settle(first) }, { output.cancelAndJoin() }, { errors.cancelAndJoin() })) {
                    markers.await("pty_resize_ready")
                    productRequire(first.resize(100, 40), "pty_real_resize")
                    write(first, "resize\n".toByteArray())
                    markers.await("pty_interrupt_ready")
                    write(first, byteArrayOf(3))
                    requireExit(withTimeout(15_000L) { first.awaitTaskExit() }, 39, "pty_ctrl_c_task_exit_39")
                    settle(first)
                    productRequire(output.await().replace("\r\n", "\n") ==
                        "pty_resize_ready\npty_resize_ok\npty_interrupt_ready\npty_interrupt_ok\npty_ctrl_c_ok\n" &&
                        errors.await().isEmpty(), "pty_ctrl_c_exact_output")
                    evidence.check("ptyResize", true)
                    evidence.check("ptyCtrlC", true)
                }
            }
            val second = startPty(listOf("/bin/sh", "-c", "set -eu; /bin/busybox stty -echo; " +
                "printf 'pty_eof_ready\\n'; if IFS= read -r line; then exit 96; fi; printf 'pty_eof_ok\\n'; exit 40"))
            useProcess(second) {
                val markers = MarkerReader(second.inputStream, listOf("pty_eof_ready"))
                val output = scope.async(Dispatchers.IO) { runInterruptible { markers.read() } }
                val errors = scope.async(Dispatchers.IO) { ChrootProductFixture.readBounded(second.errorStream) }
                withCleanup(cleanup = listOf({ settle(second) }, { output.cancelAndJoin() }, { errors.cancelAndJoin() })) {
                    markers.await("pty_eof_ready")
                    write(second, byteArrayOf(4))
                    requireExit(withTimeout(15_000L) { second.awaitTaskExit() }, 40, "pty_ctrl_d_task_exit_40")
                    settle(second)
                    productRequire(output.await().replace("\r\n", "\n") == "pty_eof_ready\npty_eof_ok\n" &&
                        errors.await().isEmpty(), "pty_ctrl_d_exact_output")
                    evidence.check("ptyCtrlD", true)
                }
            }
        }
    }

    @Test fun e_realFileWorkerStreamsAndTransfers() = runBlocking {
        fixture().runCase(ChrootProductCase.E_FILES) {
            val capture = authorizedCapture()
            val before = recovery.snapshot().size
            val access = commands.fileAccess(capture)
            productRequire(access.cacheIdentity() == capture.digest && recovery.snapshot().size == before, "file_access_creation_no_worker")
            val host = File(isolatedContext.filesDir, "transfer-host")
            ChrootProductFixture.createFreshDirectory(host, isolatedContext.filesDir)
            val hostStat = Os.lstat(host.path)
            val grant = LocalFolderGrant("product", "epoch-$runId", "App-private fixture", localRootPath("product", "epoch-$runId"), true)
            fun checkHost() {
                checkCurrent()
                val now = Os.lstat(host.path)
                productRequire(now.st_dev == hostStat.st_dev && now.st_ino == hostStat.st_ino &&
                    now.st_uid == AndroidIdentity.uid() && now.st_mode == hostStat.st_mode, "synthetic_host_fixture_identity")
            }
            val roots = LocalFolderSnapshot(1, listOf(grant), listOf(CapturedLocalFolderRoot(grant, host)),
                { checkHost() }, { checkHost() }, ::checkHost)
            val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, access.cacheIdentity(), access, null, null,
                roots, owner, capture, settings.captureProfileSnapshot(), cancellationJob = currentCoroutineContext()[Job], checkSource = ::checkCurrent)
            val service = FileTransferService(FileBackendRouting(), FileUploadInputs(context), WorkspaceFileLock())
            withContext(Dispatchers.IO + execution) {
                val data = ByteArray(131_079) { (it % 113).toByte() }
                trace.phase(Phase.E_STREAM_WRITE)
                trace.event(Kind.BEGIN)
                access.mkdirs("/root/workspace/streams")
                productRequire(access.writeStream("/root/workspace/streams/source.bin", ByteArrayInputStream(data), false) == data.size.toLong(),
                    "file_worker_stream_write")
                trace.event(Kind.END)
                trace.phase(Phase.E_STREAM_READ)
                trace.event(Kind.BEGIN)
                access.openRead("/root/workspace/streams/source.bin").use {
                    productRequire(it.readBytesBounded(data.size.toLong()).contentEquals(data), "file_worker_stream_read")
                }
                productRequire(runCatching { access.readBytes("/root/workspace/streams/source.bin", 8) }.exceptionOrNull() is FileReadTooLargeException,
                    "file_worker_stream_read_limit")
                access.rename("/root/workspace/streams/source.bin", "/root/workspace/streams/renamed.bin")
                productRequire(access.fileSize("/root/workspace/streams/renamed.bin") == data.size.toLong(), "file_worker_stream_rename")
                evidence.check("fileWorkerStreams", true)
                trace.event(Kind.END)
                trace.phase(Phase.FILE_UPLOAD)
                trace.event(Kind.BEGIN)
                access.mkdirs("/root/workspace/transfers")
                val hostData = ByteArray(4099) { (it % 83).toByte() }
                writeNew(File(host, "source.bin"), hostData)
                val fileTransfer = service.transfer(execution, "${grant.rootPath}/source.bin", "/root/workspace/transfers/file.bin", false, checkScope = ::checkHost)
                productRequire(fileTransfer is TransferResult.Completed &&
                    access.readBytes("/root/workspace/transfers/file.bin", hostData.size.toLong()).contentEquals(hostData), "ordinary_cross_backend_file_transfer")
                trace.event(Kind.END)
                trace.phase(Phase.FILE_DOWNLOAD)
                trace.event(Kind.BEGIN)
                val downloaded = service.transfer(execution, "/root/workspace/transfers/file.bin", "${grant.rootPath}/download.bin", false,
                    checkScope = ::checkHost)
                productRequire(downloaded is TransferResult.Completed && Files.readAllBytes(File(host, "download.bin").toPath()).contentEquals(hostData),
                    "ordinary_file_transfer_download")
                evidence.check("ordinaryFileTransfer", true)
                trace.event(Kind.END)
                trace.phase(Phase.DIRECTORY_TRANSFER)
                trace.event(Kind.BEGIN)
                val tree = File(host, "tree")
                ChrootProductFixture.createFreshDirectory(tree, host)
                val nested = File(tree, "nested")
                ChrootProductFixture.createFreshDirectory(nested, host)
                writeNew(File(tree, "empty"), byteArrayOf())
                writeNew(File(nested, "value.bin"), hostData)
                productRequire(Files.isDirectory(tree.toPath(), NOFOLLOW_LINKS) && Files.isDirectory(nested.toPath(), NOFOLLOW_LINKS) &&
                    Files.isRegularFile(File(nested, "value.bin").toPath(), NOFOLLOW_LINKS), "ordinary_non_link_directory_source")
                val directoryTransfer = service.transfer(execution, "${grant.rootPath}/tree", "/root/workspace/transfers/tree", false,
                    checkScope = ::checkHost)
                productRequire(directoryTransfer is TransferResult.Completed &&
                    access.readBytes("/root/workspace/transfers/tree/nested/value.bin", hostData.size.toLong()).contentEquals(hostData) &&
                    access.fileSize("/root/workspace/transfers/tree/empty") == 0L, "non_link_cross_backend_directory_transfer")
                evidence.check("nonLinkDirectoryTransfer", true)
                trace.event(Kind.END)
                trace.phase(Phase.CONTENT_URI)
                trace.event(Kind.BEGIN)
                access.mkdirs("/root/workspace/uploads")
                val upload = File(isolatedContext.filesDir, "product-upload.bin")
                writeNew(upload, data)
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", upload)
                productRequire(uri.scheme == "content", "app_private_content_uri")
                trace.event(Kind.END)
                trace.phase(Phase.CONTENT_UPLOAD)
                trace.event(Kind.BEGIN)
                val results = service.uploadFiles(execution, "/root/workspace/uploads", listOf(uri), ::checkHost)
                trace.event(Kind.END)
                trace.phase(Phase.CONTENT_VERIFY)
                trace.event(Kind.BEGIN)
                productRequire(results.size == 1 && results.single() is TransferResult.Completed &&
                    access.readBytes("/root/workspace/uploads/product-upload.bin", data.size.toLong()).contentEquals(data), "app_private_content_stream_upload")
                evidence.check("appPrivateContentUpload", true)
                evidence.check("hostRoutingSyntheticFixture", true)
                evidence.check("safUserGrantExercised", false)
                productRequire(project.listFiles()?.none { it.name.startsWith(".aicode-transfer-") } == true &&
                    File(project, "transfers").listFiles()?.none { it.name.startsWith(".aicode-transfer-") } == true &&
                    File(project, "uploads").listFiles()?.none { it.name.startsWith(".aicode-transfer-") } == true,
                    "all_owned_transfer_stages_removed")
                trace.event(Kind.END)
                trace.phase(Phase.E_FILES)
            }
        }
    }

    @Test fun f_idleDisconnectNoBackgroundRebootstrapAndVerifiedRemove() = runBlocking {
        fixture().runCase(ChrootProductCase.F_DISCONNECT_REMOVE) {
            disconnectAndReconnectFromUser()
            val process = startStdio(listOf("/bin/sh", "-c", "printf 'reconnected_ok\\n'; exit 41"))
            useProcess(process) {
                val output = collect(process)
                requireExit(output.task, 41, "reconnected_task_exit_41")
                productRequire(output.stdout.contentEquals("reconnected_ok\n".toByteArray()) && output.stderr.isEmpty(), "reconnected_real_output")
            }
            revokeStopAndRemoveFromUser()
        }
    }

    private class MarkerReader(private val input: InputStream, markers: List<String>) {
        private val signals = markers.associateWith { CompletableDeferred<Unit>() }
        suspend fun await(marker: String) = withTimeout(10_000L) { checkNotNull(signals[marker]).await() }
        fun read(): String {
            val bytes = ByteArrayOutputStream()
            val line = StringBuilder()
            try {
                while (true) {
                    val next = input.read()
                    if (next < 0) break
                    productRequire(bytes.size() < ChrootProductFixture.MAX_OUTPUT, "pty_output_bound")
                    bytes.write(next)
                    if (next == 10) {
                        signals[line.toString().trimEnd('\r')]?.complete(Unit)
                        line.clear()
                    } else {
                        productRequire(line.length < 1024, "pty_marker_bound")
                        line.append(next.toChar())
                    }
                }
                return bytes.toString(Charsets.UTF_8.name())
            } finally {
                signals.values.forEach { if (!it.isCompleted) it.completeExceptionally(ChrootProductAssertion("pty_marker_missing")) }
            }
        }
    }

    private object AndroidIdentity {
        fun uid(): Int = android.os.Process.myUid()
        fun groups(): List<Int> {
            val text = File("/proc/self/status").inputStream().use { it.readBytesBounded(16 * 1024L).toString(Charsets.US_ASCII) }
            val lines = text.lineSequence().filter { it.startsWith("Groups:") }.toList()
            productRequire(lines.size == 1, "app_groups_line")
            return parseGroups(lines.single().substringAfter(':'))
        }
    }

    companion object {
        @Volatile private var active: ChrootProductFixture? = null

        @JvmStatic @BeforeClass fun requireDriverFixture() {
            productRequire(active == null, "product_fixture_not_reused")
            active = ChrootProductVerificationInstrumentation.requireFixture()
        }

        @JvmStatic @AfterClass fun preserveOrSettleCurrentFixture() {
            runBlocking {
                val current = active
                try { current?.afterTests() }
                catch (failure: Throwable) { throw ChrootProductFixture.safeFailure("product_after_class", failure) }
                finally { active = null }
            }
        }

        private fun fixture(): ChrootProductFixture = checkNotNull(active) { "product_driver_fixture_required" }

        private fun parseGroups(value: String): List<Int> {
            val parts = value.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
            productRequire(parts.size <= 32 && parts.all { it.matches(Regex("[0-9]{1,9}")) }, "bounded_real_groups")
            return parts.map(String::toInt).sorted()
        }

        private fun writeNew(file: File, bytes: ByteArray) {
            Files.newOutputStream(file.toPath(), CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { it.write(bytes) }
        }
    }
}
