package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.ChrootVitals
import java.net.ProtocolException
import java.nio.ByteBuffer

internal class ChrootResources {
    private var cpu = -1L
    private var time = -1L
    private var received = -1L
    private var last = ChrootVitals()

    fun accept(body: ByteArray, now: Long) {
        if (body.size != 32) throw ProtocolException("Invalid CHROOT resource sample")
        val data = ByteBuffer.wrap(body)
        val flags = data.int
        val processes = data.int
        val usage = data.long
        val memory = data.long
        val stamp = data.long
        if (flags !in 0..7 || processes !in -1..65536 || usage < -1 || memory < -1 || stamp < 0) {
            throw ProtocolException("Invalid CHROOT resource fields")
        }
        val percent = if (time >= 0 && stamp > time && cpu >= 0 && usage >= cpu && now - received in 0..9000) {
            (usage - cpu).toDouble() / (stamp - time) / 10.0
        } else null
        cpu = usage
        time = stamp
        received = now
        last = ChrootVitals(cpuPercent = percent, memoryBytes = memory.takeIf { it >= 0 },
            processes = processes.takeIf { it >= 0 }, ipcIsolated = flags and 1 != 0,
            utsIsolated = flags and 2 != 0, processGuard = flags and 4 != 0)
    }

    fun current(now: Long): ChrootVitals {
        val age = now - received
        return if (received < 0 || age !in 0..9000) ChrootVitals() else last.copy(ageMillis = age)
    }

    companion object {
        fun aggregate(samples: List<ChrootVitals>): ChrootVitals {
            if (samples.isEmpty()) return ChrootVitals()
            return ChrootVitals(
                cpuPercent = samples.sumOf { it.cpuPercent ?: 0.0 }.takeIf { samples.all { it.cpuPercent != null } },
                memoryBytes = samples.sumOf { it.memoryBytes ?: 0L }.takeIf { samples.all { it.memoryBytes != null } },
                processes = samples.sumOf { it.processes ?: 0 }.takeIf { samples.all { it.processes != null } },
                ageMillis = samples.maxOf { it.ageMillis ?: 0L }.takeIf { samples.all { it.ageMillis != null } },
                ipcIsolated = samples.all { it.ipcIsolated == true }.takeIf { samples.all { it.ipcIsolated != null } },
                utsIsolated = samples.all { it.utsIsolated == true }.takeIf { samples.all { it.utsIsolated != null } },
                processGuard = samples.all { it.processGuard == true }.takeIf { samples.all { it.processGuard != null } }
            )
        }
    }
}
