package com.aicode.feature.agent.domain.container.chroot

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.ErrnoException
import android.system.OsConstants
import com.aicode.core.util.BoundedLineReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.Reader

internal enum class ChrootComponent(val filename: String, val manifest: String) {
    BROKER(ChrootRuntimeProcessFactory.BROKER_NAME, "broker"),
    INSTALLER(ChrootRuntimeProcessFactory.INSTALLER_NAME, "installer"),
    RUNTIME(ChrootRuntimeProcessFactory.HELPER_NAME, "helper"),
    FILE_WORKER(ChrootRuntimeProcessFactory.FILE_WORKER_NAME, "file-worker")
}

internal enum class ChrootCheck { PRESENT, FAILED, UNKNOWN }

internal data class ChrootPreflight(
    val arm64: Boolean,
    val suVisible: Boolean,
    val cgroupV2: ChrootCheck,
    val components: Map<ChrootComponent, ChrootCheck>
) {
    companion object {
        suspend fun inspect(context: Context): ChrootPreflight {
            val cgroup = try {
                cgroupMount(File("/proc/self/mountinfo").reader())
            } catch (_: java.io.IOException) {
                ChrootCheck.UNKNOWN
            } catch (_: SecurityException) {
                ChrootCheck.UNKNOWN
            }
            val components = ChrootComponent.entries.associateWith { component ->
                currentCoroutineContext().ensureActive()
                checkComponent { ChrootNativeFiles.capture(context, component.filename, component.manifest) }
            }
            val suVisible = try {
                ChrootNativeFiles.suExecutable() != null
            } catch (_: SecurityException) {
                false
            }
            return ChrootPreflight(Process.is64Bit() && Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a",
                suVisible, cgroup, components)
        }

        internal fun checkComponent(verify: () -> Unit): ChrootCheck = try {
            verify()
            ChrootCheck.PRESENT
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: ChrootRuntimeUnavailable) {
            ChrootCheck.FAILED
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT) ChrootCheck.FAILED else ChrootCheck.UNKNOWN
        } catch (_: Exception) {
            ChrootCheck.UNKNOWN
        }

        // The App and su can have different mount namespaces; this is a hint, not a launch gate.
        internal fun cgroupMount(source: Reader): ChrootCheck {
            BoundedLineReader(source, 8192).use { lines ->
                var found: ChrootCheck? = null
                repeat(4096) {
                    val line = lines.readLine() ?: return found ?: ChrootCheck.UNKNOWN
                    if (!line.text.contains(" /sys/fs/cgroup ")) return@repeat
                    if (line.text.split(' ', limit = 6).getOrNull(4) != "/sys/fs/cgroup") return@repeat
                    if (line.truncated || found != null) return ChrootCheck.UNKNOWN
                    val type = line.text.substringAfter(" - ", "").substringBefore(' ')
                    if (type.isEmpty()) return ChrootCheck.UNKNOWN
                    found = if (type == "cgroup2") ChrootCheck.PRESENT else ChrootCheck.FAILED
                }
                return ChrootCheck.UNKNOWN
            }
        }
    }
}
