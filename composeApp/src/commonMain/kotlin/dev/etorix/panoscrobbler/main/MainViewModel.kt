package dev.etorix.panoscrobbler.main

import androidx.annotation.Keep
import androidx.compose.runtime.mutableStateMapOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.BuildKonfig
import dev.etorix.panoscrobbler.api.DrawerData
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.UserAccountSerializable
import dev.etorix.panoscrobbler.api.UserCached
import dev.etorix.panoscrobbler.api.lastfm.ApiException
import dev.etorix.panoscrobbler.api.teal.Teal
import dev.etorix.panoscrobbler.db.PanoDb
import dev.etorix.panoscrobbler.edits.EditScrobbleUtils
import dev.etorix.panoscrobbler.ui.PanoSnackbarVisuals
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import dev.etorix.panoscrobbler.utils.redactedMessage
import dev.etorix.panoscrobbler.work.CommonWorkState
import dev.etorix.panoscrobbler.work.DigestWork
import dev.etorix.panoscrobbler.work.DigestWorker
import dev.etorix.panoscrobbler.work.PendingScrobblesWork
import dev.etorix.panoscrobbler.work.UpdaterWork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.SerializationException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class MainViewModel(val isMainUi: Boolean = true) : ViewModel() {

    val drawerDataMap = mutableStateMapOf<UserCached, DrawerData>()

    val editScrobbleUtils = EditScrobbleUtils(viewModelScope)

    private val _scrobblerStateFlow = MutableStateFlow<ScrobblerState>(ScrobblerState.Unknown)
    val scrobblerStateFlow = _scrobblerStateFlow.asStateFlow()
    private var loadDrawerDataJob: Job? = null

    init {
        Stuff.globalExceptionFlow.map { e ->
            if (BuildKonfig.DEBUG)
                e.printStackTrace()

            if ((e is ApiException && e.code != 504) || Teal.isPermanentPlayError(e)) { // suppress cache not found exceptions
                Stuff.globalSnackbarFlow.emit(
                    PanoSnackbarVisuals(
                        message = e.redactedMessage,
                        isError = true
                    )
                )
            }

            if (e is SerializationException) {
                Logger.w(e.cause) { "SerializationException" }
            }
        }.launchIn(viewModelScope)

        if (!PlatformStuff.isDesktop && !PlatformStuff.isTv)
            viewModelScope.launch {
                if (DigestWork.state().first() == null) {
                    val [nextWeek, nextMonth] = DigestWorker.nextWeekAndMonth()

                    DigestWork.schedule(
                        nextWeek,
                        nextMonth,
                    )
                }
            }

        if (isMainUi) {
            // schedule pending scrobbles work on UI start
            viewModelScope.launch {
                val force = PanoDb.db.getPendingScrobblesDao().canForceRetry()
                val hasPending = if (!force)
                    PanoDb.db.getPendingScrobblesDao().count() > 0
                else
                    true

                val isRunning = PendingScrobblesWork.state().first() == CommonWorkState.RUNNING

                if (hasPending && !isRunning) {
                    PendingScrobblesWork.schedule(force)
                }
            }

            updateScrobblerServiceState(true)

            if (!PlatformStuff.isDesktop && !PlatformStuff.noUpdateCheck && !PlatformStuff.isTv) {
                viewModelScope.launch {
                    delay(2.seconds)

                    if (PlatformStuff.mainPrefs.data.map {
                            it.autoUpdates
                                    &&
                                    (System.currentTimeMillis() -
                                            (it.lastUpdateCheckTime
                                                ?: 0)) > 12.hours.inWholeMilliseconds
                        }.first()
                    ) {
                        UpdaterWork.schedule(true)
                    }
                }
            }
        }
    }

    fun updateScrobblerServiceState(requestRebind: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            if (requestRebind)
                delay(2.seconds)

            val state = PlatformStuff.checkScrobblerState(requestRebind)
            _scrobblerStateFlow.value = state

            if (!killedReasonReported && requestRebind &&
                state is ScrobblerState.Killed && state.reason?.isProbablySystemKill == true
            ) {
                killedReasonReported = true
                val message = state.reason.formatted()
                val pss = " ${state.reason.pssMb} MB"
                val importance = " ${state.reason.importance} i"
                val notiState = if (!state.reason.fgNoti) " noFgNoti" else ""
                Logger.e(AppExitException(message + pss + importance + notiState)) { message }
            }
        }
    }

    override fun onCleared() {
    }

    fun loadDrawerData(user: UserCached) {
        loadDrawerDataJob?.cancel()
        loadDrawerDataJob = viewModelScope.launch {
            val scrobblable = Scrobblables.current ?: return@launch
            val targetAccount = scrobblable.userAccount
            val isSelf = targetAccount.user.name == user.name && targetAccount.user.url == user.url
            val matchesTargetAccount: (UserAccountSerializable) -> Boolean = { account ->
                account.type == targetAccount.type &&
                    account.user.name == targetAccount.user.name &&
                    account.apiRoot == targetAccount.apiRoot
            }
            val exists = user in drawerDataMap

            if (exists)
                delay(2.seconds)

            if (isSelf) {
                val prefs = PlatformStuff.mainPrefs.data.first()
                if (prefs.scrobbleAccounts.none(matchesTargetAccount)) {
                    return@launch
                }
                prefs.drawerData[targetAccount.type]?.let { drawerDataMap[user] = it }
            }

            scrobblable
                .loadDrawerData(user.name)
                ?.onSuccess { dd ->
                    var shouldStoreInMap = true
                    if (isSelf) {
                        PlatformStuff.mainPrefs.updateData { p ->
                            if (p.scrobbleAccounts.none(matchesTargetAccount)) {
                                shouldStoreInMap = false
                                return@updateData p
                            }
                            p.copy(
                                drawerData = p.drawerData + (targetAccount.type to dd),
                                scrobbleAccounts = p.scrobbleAccounts.map {
                                    if (matchesTargetAccount(it) &&
                                        dd.profilePicUrl != null &&
                                        dd.profilePicUrl != it.user.largeImage
                                    ) {
                                        val u = it.user.copy(largeImage = dd.profilePicUrl)
                                        it.copy(user = u)
                                    } else {
                                        it
                                    }
                                }
                            )
                        }
                    }
                    if (shouldStoreInMap) {
                        drawerDataMap[user] = dd
                    }
                }
        }
    }


    companion object {
        private var killedReasonReported = false
    }
}

@Keep
private class AppExitException(override val message: String) : RuntimeException()
