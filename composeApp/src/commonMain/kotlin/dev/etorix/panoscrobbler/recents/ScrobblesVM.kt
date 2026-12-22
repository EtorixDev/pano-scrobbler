package dev.etorix.panoscrobbler.recents

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.filter
import androidx.paging.insertSeparators
import androidx.paging.map
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.ScrobbleEverywhere
import dev.etorix.panoscrobbler.api.UserCached
import dev.etorix.panoscrobbler.api.lastfm.LastFm
import dev.etorix.panoscrobbler.api.lastfm.ScrobbleData
import dev.etorix.panoscrobbler.api.lastfm.Track
import dev.etorix.panoscrobbler.api.listenbrainz.ListenBrainz
import dev.etorix.panoscrobbler.db.PanoDb
import dev.etorix.panoscrobbler.db.PendingScrobble
import dev.etorix.panoscrobbler.db.PendingListenBrainzMutation
import dev.etorix.panoscrobbler.db.PendingListenBrainzMutationKind
import dev.etorix.panoscrobbler.ui.PanoSnackbarVisuals
import dev.etorix.panoscrobbler.ui.generateKey
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import dev.etorix.panoscrobbler.work.CommonWorkState
import dev.etorix.panoscrobbler.work.PendingScrobblesWork
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private data class PendingTrackDisplay(
    val item: TrackWrapper.TrackItem,
    val hidden: Boolean,
)

class ScrobblesVM(
    val user: UserCached,
    track: Track?, // for track-specific scrobbles view
) : ViewModel() {
    private val _retryScheduling = MutableStateFlow(false)
    val retryScheduling = _retryScheduling.asStateFlow()
    val pendingWorkState = PendingScrobblesWork.state()
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(replayExpirationMillis = 0),
            CommonWorkState.RUNNING
        )

    fun retryPendingScrobbles() = schedulePendingRetry(overrideBackoff = false)

    fun retryAllPendingNow() = schedulePendingRetry(overrideBackoff = true)

    private fun schedulePendingRetry(overrideBackoff: Boolean) {
        if (!user.isSelf || !_retryScheduling.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                val dao = PanoDb.db.getPendingScrobblesDao()
                if (dao.count() == 0 || (!overrideBackoff && !dao.canForceRetry())) return@launch

                var requested = false
                withTimeoutOrNull(5.seconds) {
                    // Subscribe before enqueueing; Android can report a new request with the same state.
                    PendingScrobblesWork.state().first { state ->
                        if (requested || state == CommonWorkState.RUNNING || !user.isSelf) return@first true
                        PendingScrobblesWork.schedule(true)
                        requested = true
                        true
                    }
                }
                if (requested) {
                    delay(2.seconds)
                }
            } finally {
                _retryScheduling.value = false
            }
        }
    }

    private val androidDbPollRunning = MutableStateFlow(true)
    private val pendingScrobblesExpanded = MutableStateFlow(false)
    val pendingScrobblesPreviewCount = 3
    private val _pendingScrobblesFlow = pendingScrobblesExpanded
        .flatMapLatest { expanded ->
            val dao = PanoDb.db.getPendingScrobblesDao()
            dao.allFlow(
                if (expanded) 10000 else pendingScrobblesPreviewCount
            ).map { ps ->
                val count = if (expanded) ps.size else dao.count()
                ps to count
            }
        }

    private val _pendingScrobbles = if (PlatformStuff.isDesktop)
        _pendingScrobblesFlow
    else
        androidDbPollRunning
            .flatMapLatest { inForeground ->
                if (!inForeground) {
                    emptyFlow() // stop polling, let stateIn hold the last value
                } else {
                    flow {
                        while (true) {
                            emit(Unit)
                            delay(5.seconds)
                        }
                    }
                        .flatMapLatest { _pendingScrobblesFlow }
                }
            }

    val pendingScrobblesWithCount = _pendingScrobbles
        .stateIn(
            viewModelScope,
            SharingStarted.Lazily,
            emptyList<PendingScrobble>() to 0
        )

    val pendingScrobbleLastErrored = PanoDb.db.getPendingScrobblesDao()
        .lastErrored()
        .stateIn(
            viewModelScope,
            SharingStarted.Lazily,
            null
        )

    private val editsAndDeletes = MutableStateFlow<Map<String, Track?>>(emptyMap())
    val deletedTracksCount = editsAndDeletes
        .map { it.count { [k, v] -> v == null } }
        .stateIn(viewModelScope, SharingStarted.Lazily, 0)
    private val _pkgMap = MutableStateFlow<Map<Long, String>>(emptyMap())
    val pkgMap = _pkgMap.asStateFlow()
    private val _input = MutableStateFlow<ScrobblesInput?>(null)
    private val _firstScrobbleTime = MutableStateFlow<Long?>(null)
    val firstScrobbleTime = _firstScrobbleTime.asStateFlow()
    private val _total = MutableStateFlow(track?.userplaycount)
    val total = _total.asStateFlow()

    var totalPages = 1
        private set

    private val _loadedCachedVersion = MutableStateFlow(false)
    private val _firstPageLoadedTime = MutableStateFlow<Long?>(null)
    val firstPageLoadedTime = _firstPageLoadedTime.asStateFlow()

    private val pagingConfig = PagingConfig(
        pageSize = Stuff.DEFAULT_PAGE_SIZE,
        enablePlaceholders = true,
        initialLoadSize = Stuff.DEFAULT_PAGE_SIZE,
        prefetchDistance = 4
    )

    val tracks: Flow<PagingData<TrackWrapper>> = _input
        .filterNotNull()
        .combine(_loadedCachedVersion) { input, loadedCachedVersion ->
            val loadedCachedVersion =
                if (user.isSelf && track == null)
                    loadedCachedVersion
                else
                    true
            input to loadedCachedVersion
        }
        .flatMapLatest { [input, loadedCachedVersion] ->
            val currentScrobblable = Scrobblables.current
            val listenBrainzMutationsFlow: Flow<List<PendingListenBrainzMutation>> =
                if (currentScrobblable is ListenBrainz && user.isSelf && track == null && !input.loadLoved) {
                    PanoDb.db.getPendingListenBrainzMutationsDao().allForAccountFlow(
                        apiRoot = PendingListenBrainzMutation.accountApiRoot(currentScrobblable.userAccount),
                        username = user.name,
                    )
                } else {
                    flowOf(emptyList())
                }
            Pager(
                config = pagingConfig,
                pagingSourceFactory = {
                    ScrobblesPagingSource(
                        username = user.name,
                        loadLovedTracks = input.loadLoved,
                        timeJumpMillis = input.timeJumpMillis,
                        track = track,
                        cachedOnly = !loadedCachedVersion,
                        scrobbleSources = input.showScrobbleSources,
                        addToPkgMap = { time, pkg -> _pkgMap.value += time to pkg },
                        onSetFirstScrobbleTime = { _firstScrobbleTime.value = it },
                        onSetFirstPageLoadedTime = {
                            _firstPageLoadedTime.value = it
                        },
                        onSetTotal = {
                            // show total only if loading loved tracks or track-specific scrobbles
                            _total.value = if (input.loadLoved || track != null)
                                it
                            else
                                null
                        },
                        onClearOverrides = ::clearOverrides
                    )
                }
            )
                .flow
                .cachedIn(viewModelScope)
                .combine(editsAndDeletes) { pagingData, editsAndDeletesMap ->
                    pagingData to editsAndDeletesMap
                }
                .combine(listenBrainzMutationsFlow) { (pagingData, editsAndDeletesMap), listenBrainzMutations ->
                    if (!_loadedCachedVersion.value) {
                        viewModelScope.launch {
                            delay(50.milliseconds)
                            _loadedCachedVersion.value = true
                        }
                    }

                    val keysTillNow = mutableSetOf<String>()
                    val cal = Calendar.getInstance()!!
                    val now = System.currentTimeMillis()
                    val activeListenBrainzMutations = listenBrainzMutations
                        .filter { it.expiresAtMillis > now }
                    val listenBrainzMutationMap = activeListenBrainzMutations
                        .filter { it.kind != PendingListenBrainzMutationKind.UNRESOLVED_EDIT }
                        .groupBy { it.identityKey }
                        .mapValues { (_, mutations) -> mutations.maxBy { it.createdAtMillis } }
                    val unresolvedListenBrainzEdits = activeListenBrainzMutations
                        .filter { it.kind == PendingListenBrainzMutationKind.UNRESOLVED_EDIT }
                    val latestListenBrainzDeletesByTimestamp = activeListenBrainzMutations
                        .filter { it.kind == PendingListenBrainzMutationKind.DELETE }
                        .groupBy { it.listenedAtMillis }
                        .mapValues { (_, mutations) -> mutations.maxBy { it.createdAtMillis } }
                    val latestListenBrainzEditsByTimestamp = activeListenBrainzMutations
                        .filter {
                            it.kind == PendingListenBrainzMutationKind.EDIT ||
                                    it.kind == PendingListenBrainzMutationKind.UNRESOLVED_EDIT
                        }
                        .groupBy { it.listenedAtMillis }
                        .mapValues { (_, mutations) -> mutations.maxBy { it.createdAtMillis } }

                    // filter duplicates to prevent a crash in LazyColumn
                    pagingData.map { track ->
                        val key = track.generateKey()
                        val hasLocalOverride = key in editsAndDeletesMap
                        val editedTrack = editsAndDeletesMap[key]
                        val listenBrainzMutation = PendingListenBrainzMutation.identityKey(track)
                            ?.let { listenBrainzMutationMap[it] }
                            ?: unresolvedListenBrainzEdits
                                .firstOrNull { it.matchesUnresolvedOriginal(track) }
                        val latestListenBrainzEdit = listenBrainzMutation
                            ?.takeIf {
                                it.kind == PendingListenBrainzMutationKind.EDIT ||
                                        it.kind == PendingListenBrainzMutationKind.UNRESOLVED_EDIT
                            }
                            ?.let { latestListenBrainzEditsByTimestamp[it.listenedAtMillis] ?: it }
                        val latestListenBrainzDelete =
                            track.date?.let { latestListenBrainzDeletesByTimestamp[it] }
                        val deleteWinsForTimestamp =
                            latestListenBrainzDelete != null &&
                                    latestListenBrainzDelete.createdAtMillis >=
                                    (latestListenBrainzEdit?.createdAtMillis ?: 0)

                        val displayTrack = when {
                            hasLocalOverride -> editedTrack
                            deleteWinsForTimestamp -> null
                            listenBrainzMutation?.kind == PendingListenBrainzMutationKind.DELETE -> null
                            listenBrainzMutation?.kind == PendingListenBrainzMutationKind.EDIT ->
                                latestListenBrainzEdit?.toReplacementTrack(track)

                            listenBrainzMutation?.kind == PendingListenBrainzMutationKind.UNRESOLVED_EDIT ->
                                latestListenBrainzEdit?.toReplacementTrack(track)

                            else -> track
                        }

                        PendingTrackDisplay(
                            item = TrackWrapper.TrackItem(
                                displayTrack ?: track,
                                displayTrack?.generateKey() ?: key
                            ),
                            hidden = displayTrack == null
                        )
                    }
                        .filter {
                            if (it.hidden) return@filter false
                            val keep =
                                it.item.key !in keysTillNow &&
                                        (editsAndDeletesMap[it.item.key] != null || it.item.key !in editsAndDeletesMap)
                            keysTillNow += it.item.key
                            keep
                        }
                        .map { it.item }
                        .let {
                            if (track == null && !input.loadLoved) {
                                it.insertSeparators { before, after ->
                                    if (before?.track?.date == null ||
                                        after?.track?.date == null
                                    )
                                        return@insertSeparators null

                                    cal.timeInMillis = before.track.date
                                    val beforeDay = cal[Calendar.DAY_OF_YEAR]
                                    cal.timeInMillis = after.track.date
                                    val afterDay = cal[Calendar.DAY_OF_YEAR]

                                    if (beforeDay != afterDay)
                                        TrackWrapper.SeparatorItem(
                                            after.track.date,
                                            "sep_${after.track.date}"
                                        )
                                    else
                                        null
                                }
                            } else
                                it.map { item -> item as TrackWrapper }
                        }
                }
        }.cachedIn(viewModelScope)

    init {
        if (user.isSelf) {
            viewModelScope.launch {
                PendingScrobblesWork.getProgress()
                    .collect {
                        if (it.state == CommonWorkState.RUNNING || it.state == CommonWorkState.FAILED) {
                            val snackbarData = PanoSnackbarVisuals(
                                message = it.message,
                                isError = it.isError
                            )
                            Stuff.globalSnackbarFlow.emit(snackbarData)
                        }
                    }
            }

            viewModelScope.launch {
                fetchLovesForCacheIfNeeded()
            }
        }
    }

    fun setScrobblesInput(input: ScrobblesInput) {
        _input.value = input
    }

    fun setForeground(fg: Boolean) {
        androidDbPollRunning.value = fg
    }

    fun setPendingScrobblesExpanded(expanded: Boolean) {
        pendingScrobblesExpanded.value = expanded
    }

    /*
    private suspend fun loadRecents(
        page: Int,
        username: String,
        timePeriod: TimePeriod?,
    ) {
        val isListenbrainz = Scrobblables.current is ListenBrainz
        val _to = if (isListenbrainz && page > 1)
            tracks.value?.lastOrNull()?.date ?: -1L
        else
            timePeriod?.end ?: -1L

        _hasLoaded.emit(false)

        val includeNowPlaying = _input.value?.timePeriod == null && page == 1

        val pr = Scrobblables.current!!.getRecents(
            page,
            username,
            cached = !loadedInitialCachedVersion,
            to = _to,
            limit = limit,
            includeNowPlaying = includeNowPlaying,
        )

        if (!loadedInitialCachedVersion) {
            selectedPos = 0
            loadedInitialCachedVersion = true
            viewModelScope.launch {
                loadRecents(page, username, timePeriod)
            }
        }

        // time jump pg 1 always resets selection
        if (_to != -1L && page == 1)
            selectedPos = 0

        pr.onSuccess {
            totalPages = max(1, it.attr.totalPages) //dont let totalpages be 0
            _fileException.emit(null)

            // mark first scrobble of the day
            val t = when {
                it.attr.page == 1 -> it.entries.firstOrNull()
                it.entries.isNotEmpty() -> it.entries.last()
                else -> null
            }

            cal.timeInMillis = t?.date ?: System.currentTimeMillis()

            var prevDate = cal[Calendar.DAY_OF_YEAR]
            it.entries.forEach { track ->
                if (track in deletedTracksSet || track.date == null)
                    return@forEach


                cal.timeInMillis = track.date
                val currentDate = cal[Calendar.DAY_OF_YEAR]
                if (prevDate != currentDate)
                    _lastScrobbleOfTheDaySet += track.date
                prevDate = currentDate
            }
        }

        pr.onFailure {
            if (it is FileScrobblable.FException)
                _fileException.emit(it)
            else if ((it as? ApiException)?.code == 504)
                return
        }

        emitTracks(pr, page > 1)

//        if (setLoading) {
        yield()
        _hasLoaded.emit(true)
//        }
    }
*/

    private fun clearOverrides() {
        editsAndDeletes.value = emptyMap()
        _pkgMap.value = emptyMap()
    }

    fun removeTrack(item: TrackWrapper.TrackItem) {
        val previousOverride = editsAndDeletes.value[item.key]
        editsAndDeletes.value += item.key to null

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                val currentScrobblable = Scrobblables.current
                val optimisticMutation = (currentScrobblable as? ListenBrainz)
                    ?.let { PendingListenBrainzMutation.delete(it.userAccount, item.track) }

                optimisticMutation?.let {
                    PanoDb.db.getPendingListenBrainzMutationsDao().insertBounded(it)
                }

                val deleteResult = if (currentScrobblable is ListenBrainz)
                    currentScrobblable.deleteLinkedListens(item.track)
                else
                    currentScrobblable?.delete(item.track)

                deleteResult
                    ?.onFailure {
                        optimisticMutation?.let { mutation ->
                            PanoDb.db.getPendingListenBrainzMutationsDao().deleteExact(mutation)
                        }
                        if (previousOverride == null) {
                            editsAndDeletes.value -= item.key
                        } else {
                            editsAndDeletes.value += item.key to previousOverride
                        }

                        it.printStackTrace()
                        if (it is LastFm.CookiesInvalidatedException) {
                            Stuff.globalSnackbarFlow.emit(
                                PanoSnackbarVisuals(
                                    it.message,
                                    isError = true
                                )
                            )
                        } else
                            Stuff.globalExceptionFlow.emit(it)
                    }
            }
        }
    }

    fun loveOrUnlove(item: TrackWrapper.TrackItem, love: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            ScrobbleEverywhere.loveOrUnlove(
                ScrobbleData.fromTrack(item.track),
                love
            )
        }

        editTrack(
            item.key,
            item.track.copy(userloved = love)
        )
    }

    fun hateOrUnhate(item: TrackWrapper.TrackItem, hate: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val sd = ScrobbleData.fromTrack(item.track)
            if (hate)
                (Scrobblables.current as? ListenBrainz)?.hate(sd)
            else
                ScrobbleEverywhere.loveOrUnlove(sd, false)
        }
        editTrack(
            item.key,
            item.track.copy(userHated = hate)
        )
    }

    fun editTrack(key: String, editedTrack: Track) {
        editsAndDeletes.value += key to editedTrack
    }

    private suspend fun fetchLovesForCacheIfNeeded() {
        val currentScrobblable = Scrobblables.current

        if (user.isSelf && currentScrobblable?.userAccount?.type == AccountType.LASTFM &&
            !PlatformStuff.mainPrefs.data.map { it.lovesFetchedForCache }.first()
        ) {
            currentScrobblable.getLoves(1, limit = 1000)
                .onSuccess {
                    PlatformStuff.mainPrefs.updateData { it.copy(lovesFetchedForCache = true) }
                }
        }
    }
}

expect fun ScrobblesVM.shareTrack(track: Track, shareSig: String?)
