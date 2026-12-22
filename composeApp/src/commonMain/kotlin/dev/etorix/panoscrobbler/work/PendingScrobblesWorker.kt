package dev.etorix.panoscrobbler.work

import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.BuildKonfig
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.Scrobblable
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.ScrobbleEvent
import dev.etorix.panoscrobbler.api.ScrobbleResult
import dev.etorix.panoscrobbler.api.file.FileScrobblable
import dev.etorix.panoscrobbler.api.lastfm.ApiException
import dev.etorix.panoscrobbler.api.pleroma.Pleroma
import dev.etorix.panoscrobbler.api.teal.Teal
import dev.etorix.panoscrobbler.db.AccountBitmaskConverter
import dev.etorix.panoscrobbler.db.PanoDb
import dev.etorix.panoscrobbler.db.PendingScrobble
import dev.etorix.panoscrobbler.utils.Stuff
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import pano_scrobbler.composeapp.generated.resources.Res
import pano_scrobbler.composeapp.generated.resources.pending_batch
import pano_scrobbler.composeapp.generated.resources.submitting_loves
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class PendingScrobblesWorker(
    override val setProgress: suspend (CommonWorkProgress) -> Unit,
) : CommonWorker {

    private val dao by lazy { PanoDb.db.getPendingScrobblesDao() }

    private val failsMap = AccountType.entries.associateWith { 0 }.toMutableMap()

    override suspend fun doWork(): CommonWorkerResult {
        var errored: Boolean

        val exHandler = CoroutineExceptionHandler { coroutineContext, throwable ->
            throwable.printStackTrace()
            errored = true
        }

        var retryNeeded = false
        withContext(Dispatchers.IO + exHandler) {
            deleteForLoggedOutServices()
            retryNeeded = submitLoves()
            submitScrobbles()
            if (!retryNeeded && failsMap.values.all { it == 0 } && dao.allLovesForSubmission(1).isNotEmpty()) {
                retryNeeded = submitLoves()
            }

            errored = retryNeeded || failsMap.values.any { it > 0 }
        }

        return if (errored) {
            CommonWorkerResult.Retry
        } else {
            CommonWorkerResult.Success
        }
    }

    private suspend fun submitScrobbles() {
        val entries = dao.allScrobblesForSubmission(HARD_LIMIT)
        val scrobbleAccounts = Scrobblables.all.filter { it.userAccount.canScrobble }

        for (chunk in entries.chunked(BATCH_SIZE)) {
            submitScrobbleBatch(chunk)

            if (scrobbleAccounts.all { failsMap[it.userAccount.type]!! > MAX_FAILURES_PER_SERVICE })
                return
        }
    }

    private suspend fun submitScrobbleBatch(entries: List<PendingScrobble>) {
        setProgress(
            CommonWorkProgress(
                message = getString(Res.string.pending_batch),
                progress = 0.5f,
            )
        )

        if (entries.isEmpty()) return

        val currentEntries = entries.associateBy { it._id }.toMutableMap()
        val entryExceptionsById = mutableMapOf<Long, MutableList<Throwable>>()
        val orderedScrobblables = Scrobblables.all.sortedWith(
            compareBy<Scrobblable>(
                {
                    when (it) {
                        is FileScrobblable -> 0
                        is Teal, is Pleroma -> 2
                        else -> 1
                    }
                },
                { it.userAccount.type.ordinal },
            )
        )

        suspend fun persistOutcome(
            entryId: Long,
            accountType: AccountType,
            result: Result<ScrobbleResult>,
            clearOnInvalidParams: Boolean,
        ) {
            val current = currentEntries[entryId] ?: return
            val err = result.exceptionOrNull()
            val apiErr = err as? ApiException
            val isPermanentTealError =
                accountType == AccountType.TEALFM && err != null && Teal.isPermanentPlayError(err)
            val cleared = result.isSuccess ||
                isPermanentTealError ||
                (clearOnInvalidParams && (apiErr?.code == 6 || apiErr?.code == 7))

            if (cleared) {
                val remaining = current.services - accountType
                if (remaining.isEmpty()) {
                    if (!MOCK) {
                        dao.delete(listOf(current._id))
                    }
                    currentEntries.remove(current._id)
                    entryExceptionsById.remove(current._id)
                } else if (remaining != current.services) {
                    if (!MOCK) {
                        dao.updateServices(
                            current._id,
                            AccountBitmaskConverter.accountTypesToBitMask(remaining),
                        )
                    }
                    currentEntries[current._id] = current.copy(services = remaining)
                }
            } else if (err != null) {
                val exceptions = entryExceptionsById.getOrPut(current._id) { mutableListOf() }
                exceptions += err
                if (!MOCK) {
                    dao.logFailure(listOf(current._id), exceptions)
                }
            }
        }

        // Persist each completed service batch (and each per-play Pleroma or teal.fm write)
        // before starting the next request so mid-run cancellation or timeout never retries
        // already-accepted writes.
        orderedScrobblables.forEach { scrobblable ->
            val filteredData = filterForService(scrobblable, currentEntries.values.toList())
            if (filteredData.isEmpty()) return@forEach

            val accountType = scrobblable.userAccount.type
            when (scrobblable) {
                is Teal -> {
                    scrobblable.scrobbleBatch(filteredData.map { it.scrobbleData }) { index, result ->
                        withContext(NonCancellable) {
                            val err = result.exceptionOrNull()
                            if (err != null && Teal.isPermanentPlayError(err)) {
                                Logger.w(err) { "Dropping permanent teal.fm failure from pending queue" }
                                Stuff.globalExceptionFlow.tryEmit(err)
                            } else if (err != null) {
                                failsMap[accountType] = failsMap[accountType]!! + 1
                            }
                            persistOutcome(
                                entryId = filteredData[index]._id,
                                accountType = accountType,
                                result = result,
                                clearOnInvalidParams = false,
                            )
                        }
                    }
                }

                is Pleroma -> {
                    for ((index, entry) in filteredData.withIndex()) {
                        val result = scrobblable.scrobble(entry.scrobbleData)
                        withContext(NonCancellable) {
                            if (result.isFailure) {
                                failsMap[accountType] = failsMap[accountType]!! + 1
                            }
                            persistOutcome(
                                entryId = entry._id,
                                accountType = accountType,
                                result = result,
                                clearOnInvalidParams = true,
                            )
                        }
                        if (result.isFailure) break
                        if (index + 1 < filteredData.size) {
                            delay(1.seconds)
                        }
                    }
                }

                else -> {
                    val result = scrobblable.scrobble(filteredData.map { it.scrobbleData })

                    withContext(NonCancellable) {
                        if (result.isFailure) {
                            failsMap[accountType] = failsMap[accountType]!! + 1
                        }

                        filteredData.forEach { entry ->
                            persistOutcome(
                                entryId = entry._id,
                                accountType = accountType,
                                result = result,
                                clearOnInvalidParams = true,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun submitLoves(): Boolean {
        for (pass in 0 until MAX_LOVE_PASSES) {
            val entries = dao.allLovesForSubmission(100)
            if (entries.isEmpty()) return false

            var hasSupersedingUpdate = false
            val total = entries.size
            for ([submitted, entry] in entries.withIndex()) {
                setProgress(
                    CommonWorkProgress(
                        message = getString(Res.string.submitting_loves, total - submitted),
                        progress = submitted.toFloat() / total,
                    )
                )

                var currentServices = entry.services
                val entryExceptions = mutableListOf<Throwable>()
                val orderedScrobblables = Scrobblables.all.sortedWith(
                    compareBy<Scrobblable>(
                        { if (it is FileScrobblable) 0 else 1 },
                        { it.userAccount.type.ordinal },
                    )
                )

                for (scrobblable in orderedScrobblables) {
                    val accountType = scrobblable.userAccount.type
                    if (failsMap[accountType]!! > MAX_FAILURES_PER_SERVICE || accountType !in currentServices) {
                        continue
                    }

                    val result =
                        scrobblable.loveOrUnlove(entry.scrobbleData, entry.event == ScrobbleEvent.love)

                    var superseded = false
                    withContext(NonCancellable) {
                        if (result.isSuccess) {
                            val remaining = currentServices - accountType
                            val expectedBitset =
                                AccountBitmaskConverter.accountTypesToBitMask(currentServices)
                            if (!MOCK) {
                                val affected = if (remaining.isEmpty()) {
                                    dao.deleteIfUnchanged(entry._id, entry.event, expectedBitset)
                                } else {
                                    dao.updateServicesIfUnchanged(
                                        id = entry._id,
                                        event = entry.event,
                                        expectedServicesBitset = expectedBitset,
                                        remainingServicesBitset =
                                            AccountBitmaskConverter.accountTypesToBitMask(remaining),
                                    )
                                }
                                if (affected == 0) {
                                    superseded = true
                                }
                            }
                            if (!superseded) {
                                currentServices = remaining
                            }
                        } else {
                            // Rate Limit Exceeded - Too many scrobbles in a short period. Please try again later
//                            if ((result.exceptionOrNull() as? ApiException)?.code in arrayOf(29, 9))
//                                return false
                            failsMap[accountType] = failsMap[accountType]!! + 1
                            result.exceptionOrNull()?.let { entryExceptions += it }
                            if (!MOCK && entryExceptions.isNotEmpty()) {
                                if (dao.logFailureIfUnchanged(entry._id, entry.event, entryExceptions) == 0) {
                                    superseded = true
                                }
                            }
                        }
                    }

                    if (superseded) {
                        hasSupersedingUpdate = true
                        break
                    }
                }

                delay(DELAY.milliseconds)
            }

            if (!hasSupersedingUpdate) return false
        }

        return dao.allLovesForSubmission(1).isNotEmpty()
    }

    private fun filterForService(
        scrobblable: Scrobblable,
        pendingScrobbles: List<PendingScrobble>,
    ): List<PendingScrobble> {
        if (!scrobblable.userAccount.canScrobble)
            return emptyList()

        if (failsMap[scrobblable.userAccount.type]!! > MAX_FAILURES_PER_SERVICE)
            return emptyList()

        return pendingScrobbles.filter { pendingScrobble ->
            scrobblable.userAccount.type in pendingScrobble.services
        }
    }

    private suspend fun deleteForLoggedOutServices() {
        val loggedOutAccounts =
            AccountType.entries.toSet() - Scrobblables.all.map { it.userAccount.type }.toSet()

        val loggedOutAccountsBitset =
            AccountBitmaskConverter.accountTypesToBitMask(loggedOutAccounts)

        if (loggedOutAccounts.isNotEmpty())
            dao.removeLoggedOutAccounts(loggedOutAccountsBitset)

        dao.deleteEmptyAccounts()
    }


    companion object {
        const val NAME = "pending_scrobbles"
        private val MOCK = BuildKonfig.DEBUG && false
        private const val HARD_LIMIT = 700
        private var BATCH_SIZE = 50 //max 50
        private const val DELAY = 1000L
        private const val MAX_FAILURES_PER_SERVICE = 1
        private const val MAX_LOVE_PASSES = 5
    }
}
