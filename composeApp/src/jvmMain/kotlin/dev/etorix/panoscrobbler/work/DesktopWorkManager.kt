package dev.etorix.panoscrobbler.work

import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.utils.redactedMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

data class WorkState(
    val id: String,
    val status: CommonWorkerResult? = null,
    val progress: CommonWorkProgress? = null,
)


object DesktopWorkManager {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stateLock = Any()
    private val workMap = mutableMapOf<String, Job>()

    private val _workStateFlow = MutableStateFlow<Map<String, WorkState>>(emptyMap())

    fun scheduleWork(
        uniqueName: String,
        delayMillis: Long,
        worker: ((CommonWorkProgress) -> Unit) -> CommonWorker,
        retryPolicy: RetryPolicy = RetryPolicy(),
        replace: Boolean = true,
        timeout: Duration = 2.minutes,
    ) {
        val job = synchronized(stateLock) {
            if (!replace && workMap[uniqueName]?.isActive == true) {
                return
            }

            val newJob = scope.launch(start = CoroutineStart.LAZY) {
                val currentJob = coroutineContext[Job]!!
                try {
                    delay(delayMillis.milliseconds)
                    executeWork(uniqueName, currentJob, worker, retryPolicy, timeout)
                } finally {
                    synchronized(stateLock) {
                        if (workMap[uniqueName] === currentJob) {
                            workMap.remove(uniqueName)
                        }
                    }
                }
            }
            workMap.put(uniqueName, newJob)?.cancel()
            updateStateLocked(uniqueName, WorkState(uniqueName))
            newJob
        }
        job.start()
    }

    private suspend fun executeWork(
        id: String,
        currentJob: Job,
        worker: ((CommonWorkProgress) -> Unit) -> CommonWorker,
        retryPolicy: RetryPolicy,
        timeout: Duration,
    ) {
        var attempt = 0
        var backoffDelay = retryPolicy.initialDelayMillis

        while (attempt < retryPolicy.maxAttempts) {
            val result: CommonWorkerResult = try {
                withTimeoutOrNull(timeout) {
                    if (!updateStateIfOwned(
                            id,
                            currentJob,
                            WorkState(id, null, CommonWorkProgress("$id started", 0f))
                        )
                    ) {
                        return@withTimeoutOrNull CommonWorkerResult.Failure("Replaced")
                    }
                    worker {
                        updateStateIfOwned(id, currentJob, WorkState(id, progress = it))
                    }.doWork()
                } ?: CommonWorkerResult.Failure("Timed out")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CommonWorkerResult.Failure(e.redactedMessage)
            }

            val isLastAttempt = attempt >= retryPolicy.maxAttempts - 1
            val publishedResult =
                if (isLastAttempt && result is CommonWorkerResult.Retry) {
                    CommonWorkerResult.Failure("Retry limit reached")
                } else {
                    result
                }
            if (!updateStateIfOwned(id, currentJob, WorkState(id, publishedResult))) return

            if (result !is CommonWorkerResult.Retry && !(result is CommonWorkerResult.Failure && !isLastAttempt) ||
                isLastAttempt
            ) return

            attempt++
            delay(backoffDelay.milliseconds)
            backoffDelay = (backoffDelay * retryPolicy.backoffFactor).toLong()
        }
    }

    fun getProgress(id: String): Flow<CommonWorkProgress?> {
        return _workStateFlow.map {
            it[id]?.progress
        }
    }

    fun state(id: String): Flow<CommonWorkState?> =
        _workStateFlow.map {
            val s = it[id]
            if (s != null &&
                (s.status == null || s.status == CommonWorkerResult.Retry) &&
                s.progress == null
            )
                CommonWorkState.ENQUEUED
            else
                s?.progress?.state
        }.distinctUntilChanged()

    fun setProgress(id: String, progress: CommonWorkProgress) {
        synchronized(stateLock) {
            updateStateLocked(id, WorkState(id, progress = progress))
        }
    }

    fun cancelWork(id: String) {
        synchronized(stateLock) {
            workMap.remove(id)?.cancel()
            updateStateLocked(id, WorkState(id, CommonWorkerResult.Failure("Cancelled")))
        }
    }

    private fun updateStateIfOwned(id: String, currentJob: Job, state: WorkState): Boolean =
        synchronized(stateLock) {
            if (workMap[id] !== currentJob) return false
            updateStateLocked(id, state)
            true
        }

    private fun updateStateLocked(id: String, state: WorkState) {
        Logger.d { "WorkManager: $id - $state" }

        _workStateFlow.update { it + (id to state) }
    }

    fun clearAll() {
        synchronized(stateLock) {
            workMap.values.forEach { it.cancel() }
            workMap.clear()
            _workStateFlow.value = emptyMap()
        }
    }
}

data class RetryPolicy(
    val maxAttempts: Int = 3,
    val initialDelayMillis: Long = 10_000,
    val backoffFactor: Double = 2.0,
)