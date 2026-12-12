package com.aicode.feature.agent.presentation.runtime

import com.aicode.feature.agent.domain.container.ExecutionBackendRegistry
import java.util.Collections
import java.util.IdentityHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll

/** 和会话登记共用同一把锁；只在锁内冻结任务集合，取消和等待均在锁外。 */
internal class ExecutionBackendJobFence(private val lock: Any = Any()) {
    private val retiring = Collections.newSetFromMap(IdentityHashMap<ExecutionBackendRegistry.Publication, Boolean>())
    private val jobs = LinkedHashMap<Job, ExecutionBackendRegistry.Publication>()

    fun track(job: Job, publication: ExecutionBackendRegistry.Publication): Boolean = synchronized(lock) {
        if (publication in retiring || job.isCompleted || job.isCancelled) return@synchronized false
        jobs[job]?.let { return@synchronized it === publication }
        jobs[job] = publication
        job.invokeOnCompletion { synchronized(lock) { jobs.remove(job) } }
        true
    }

    fun isRetiring(publication: ExecutionBackendRegistry.Publication): Boolean = synchronized(lock) { publication in retiring }

    suspend fun <T> retire(publication: ExecutionBackendRegistry.Publication, action: suspend () -> T): T {
        val departingJobs = synchronized(lock) {
            check(retiring.add(publication)) { "Backend retirement is already in progress" }
            jobs.filterValues { it === publication }.keys.toList()
        }
        try {
            departingJobs.forEach(Job::cancel)
            departingJobs.joinAll()
            return action()
        } finally {
            synchronized(lock) { retiring.remove(publication) }
        }
    }
}
