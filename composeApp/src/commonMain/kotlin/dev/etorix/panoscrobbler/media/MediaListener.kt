package dev.etorix.panoscrobbler.media


import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.BuildKonfig
import dev.etorix.panoscrobbler.api.ScrobbleEverywhere
import dev.etorix.panoscrobbler.discordrpc.CoverUploader
import dev.etorix.panoscrobbler.discordrpc.DiscordRpc
import dev.etorix.panoscrobbler.pref.MainPrefs
import dev.etorix.panoscrobbler.utils.PanoNotifications
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import dev.etorix.panoscrobbler.utils.Stuff.stateInWithCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.Objects
import kotlin.math.abs
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

abstract class MediaListener(
    protected val scope: CoroutineScope,
    private val scrobbleQueue: ScrobbleQueue,
) {
    private data class ScrobbleTimingPrefs(
        val delayPercent: Int,
        val delaySecs: Int,
        val minDurationSecs: Int,
        val useTrackProgress: Boolean,
    )

    private val mainPrefs = PlatformStuff.mainPrefs

    protected val allowedPackages = mainPrefs.data.stateInWithCache(scope) { it.allowedPackages }

    protected val scrobblerEnabled =
        mainPrefs.data.stateInWithCache(scope) {
            it.scrobblerEnabled && it.scrobbleAccounts.any { account -> account.canScrobble }
        }
    protected val scrobbleSpotifyRemote =
        mainPrefs.data.stateInWithCache(scope) { it.scrobbleSpotifyRemote }

    private var scrobblerPausedTill = -1L

    private val scrobbleTimingPrefs =
        PlatformStuff.mainPrefs.data.stateInWithCache(scope) {
            ScrobbleTimingPrefs(
                delayPercent = it.delayPercentP,
                delaySecs = it.delaySecsP,
                minDurationSecs = it.minDurationSecsP,
                useTrackProgress = it.useTrackProgressP,
            )
        }

    protected val needAlbumArtBytes =
        combine(
            mainPrefs.data.map {
                val d = it.discordRpc
                d.enabled &&
                        MainPrefs.DiscordRpcSettings.AlbumArtSources.Upload in d.albumArtSourcesP &&
                        d.uploadApiUrl.isNotEmpty() && d.uploadApiToken.isNotEmpty()
            },
            DiscordRpc.wasUnsuccessful
        ) { uploadAlbumArt, wasUnsuccessful ->
            uploadAlbumArt && !wasUnsuccessful
        }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, false)

    protected val sessionTrackers = mutableMapOf<MediaTrackerKey, SessionTracker>()
    private val cachedInfos = mutableMapOf<String, PlayingTrackInfo>()
    protected var mutedHash: Int? = null

    private var scrobbleLockKey: MediaTrackerKey? = null

    init {
        scope.launch {
            mainPrefs.data.map { it.scrobblerPausedTill }
                .distinctUntilChanged()
                .collect {
                    pauseAllSessionsTill(it)
                }
        }
    }

    private fun PlayingTrackInfo.isEligibleForScrobble() = isPlaying &&
            title.isNotEmpty() &&
            artist.isNotEmpty() &&
            scrobbledState < PlayingTrackInfo.ScrobbledState.CANCELLED

    // Called right before a session wants to actually submit a scrobble.
    @Synchronized
    private fun claimScrobbleLock(
        requesterKey: MediaTrackerKey,
        onWon: () -> Unit,
        onLost: (winnerTrackInfo: PlayingTrackInfo) -> Unit,
    ) {
        val holderKey = scrobbleLockKey

        if (holderKey == null || holderKey == requesterKey) {
            scrobbleLockKey = requesterKey
            onWon()
            return
        }

        val holder = sessionTrackers[holderKey]

        if (holder == null || !holder.trackInfo.isEligibleForScrobble()) {
            // stale holder, take over outright
            scrobbleLockKey = requesterKey
            onWon()
            return
        }

        // genuine contention - give it SCROBBLE_LOCK_GRACE_S to resolve itself
        scope.launch {
            delay(SCROBBLE_LOCK_GRACE_S.seconds)

            synchronized(this@MediaListener) {
                if (scrobbleLockKey != holderKey)
                    return@synchronized // already resolved some other way in the meantime

                val holderTrackInfo = sessionTrackers[holderKey]?.trackInfo
                val requesterTrackInfo = sessionTrackers[requesterKey]?.trackInfo

                val holderStillPlaying = holderTrackInfo?.isEligibleForScrobble() ?: false

                if (holderStillPlaying) {
                    val holderAppId = holderTrackInfo.appId
                    val requesterAppId = requesterTrackInfo?.appId

                    Logger.i { "duplicate detected, requester=$requesterAppId holder=$holderAppId" }
                    Logger.d { "requesterTrackInfo:$requesterTrackInfo\nholderTrackInfo:$holderTrackInfo" }

                    onLost(holderTrackInfo)
                } else {
                    scrobbleLockKey = requesterKey
                    onWon()
                }
            }
        }
    }

    @Synchronized
    private fun releaseScrobbleLockIfHeldBy(key: MediaTrackerKey) {
        if (scrobbleLockKey == key) {
            scrobbleLockKey = null
            promoteNextEligibleTracker()
        }
    }

    private fun promoteNextEligibleTracker() {
        sessionTrackers.values
            .filter {
                it.trackInfo.isEligibleForScrobble() &&
                        it.trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED &&
                        !scrobbleQueue.has(it.trackInfo)
            }
            .minByOrNull { it.trackInfo.sessionStartTime }
            ?.scrobble()
    }

    abstract fun isMediaPlaying(): Boolean

    fun findTrackerByHash(hash: Int) =
        sessionTrackers.values.find { it.trackInfo.hash == hash }

    fun findPlayingTracker() =
        sessionTrackers.values.find { it.trackInfo.isPlaying }

    fun createTrackInfo(appId: String, notiKey: String, hasMediaSession: Boolean = true): PlayingTrackInfo {
        val trackInfo = PlayingTrackInfo(
            appId,
            notiKey,
            cachedInfos[appId],
            hasMediaSession = hasMediaSession,
        )

        cachedInfos[appId] = trackInfo

        return trackInfo
    }

    abstract fun mute(hash: Int)

    abstract fun unmute(clearMutedHash: Boolean)

    @Synchronized
    fun removeSessions(
        keysToKeep: Set<MediaTrackerKey>,
    ) {
        val it = sessionTrackers.iterator()
        while (it.hasNext()) {
            val [sessionKey, sessionTracker] = it.next()
            if (sessionKey !in keysToKeep) {
                sessionTracker.stop()
                releaseScrobbleLockIfHeldBy(sessionKey)
                it.remove()
            }
        }
    }

    private fun pauseAllSessionsTill(time: Long) {
        scrobblerPausedTill = time

        if (time > System.currentTimeMillis())
            sessionTrackers.values.forEach { it.pause() }
    }

    abstract fun shouldScrobble(rawAppId: String): Boolean

    abstract inner class SessionTracker(
        private val key: MediaTrackerKey,
        val trackInfo: PlayingTrackInfo,
    ) {

        private var lastPlaybackState: CommonPlaybackState? = null
        var isMuted = false
        private var lastUserRating: Float? = null

        fun scrobble(reschedule: Boolean = false) {
            Logger.d { "playing: timePlayed=${trackInfo.timePlayed} title=${trackInfo.title} hash=${trackInfo.hash.toHexString()}" }

            scrobbleQueue.remove(trackInfo.lastScrobbleHash)

            // if another player tried to scrobble, unmute whatever was muted
            // if self was muted, clear the muted hash too
            unmute(clearMutedHash = isMuted)

            // don't scrobble < n seconds
            // -subtract some to round off. Sometimes 30 second tracks are reported as 29988ms
            var finalDelay = if (trackInfo.durationMillis > 0) {
                min(
                    trackInfo.durationMillis * scrobbleTimingPrefs.value.delayPercent / 100,
                    scrobbleTimingPrefs.value.delaySecs.seconds.inWholeMilliseconds
                ).coerceAtLeast(scrobbleTimingPrefs.value.minDurationSecs * 1000L - 600L)
            } else {
                30.seconds.inWholeMilliseconds
            }

            val progress = when {
                scrobbleTimingPrefs.value.useTrackProgress -> trackInfo.effectiveProgressMillis()
                reschedule -> trackInfo.elapsedPlaybackMillis()
                else -> trackInfo.timePlayed
            }
            finalDelay = (finalDelay - progress)
                .coerceAtLeast(2000)// deal with negative or 0 delay

            val inferredStartTimestamp =
                if (scrobbleTimingPrefs.value.useTrackProgress && trackInfo.timelineStartTime > 0L) {
                    trackInfo.timelineStartTime
                } else {
                    null
                }

            claimScrobbleLock(
                requesterKey = key,
                onWon = {
                    onBeforeScrobble()
                    scrobbleQueue.scrobble(
                        trackInfo = trackInfo,
                        delay = finalDelay,
                        timestampOverride = inferredStartTimestamp,
                        reschedule = reschedule,
                    )
                },
                onLost = { winnerTrackInfo ->
                    scrobbleQueue.remove(trackInfo.hash)
                    if (winnerTrackInfo.notiKey != trackInfo.notiKey)
                        PanoNotifications.removeNotificationByKey(trackInfo.notiKey)
                },
            )
        }


        fun metadataChanged(
            metadata: MetadataInfo,
            ignoreScrobble: Boolean,
        ) {
            val sameAsOld =
                metadata.artist == trackInfo.origArtist &&
                        metadata.title == trackInfo.origTitle &&
                        metadata.album == trackInfo.origAlbum &&
                        metadata.albumArtist == trackInfo.origAlbumArtist
            // Some players continuously adjust the reported duration by a few milliseconds,
            // or flap between -1000/-1/0 and the real value. Ignore >0 -> <=0 but accept <=0 -> positive.
            val onlyDurationUpdated = sameAsOld && metadata.duration > 0 &&
                    (trackInfo.durationMillis <= 0 || abs(metadata.duration - trackInfo.durationMillis) > 1000L)

            if (BuildKonfig.DEBUG || (!sameAsOld || onlyDurationUpdated))
                Logger.i { "$metadata $lastPlaybackState ${hashCode().toHexString()}" }

            if (!sameAsOld || onlyDurationUpdated) {
                if (sameAsOld) {
                    trackInfo.updateDuration(metadata.duration)
                    trackInfo.updateAdditionalMetadata(metadata.extraTags, metadata.artUrl)
                } else {
                    trackInfo.putOriginals(
                        artist = metadata.artist,
                        title = metadata.title,
                        album = metadata.album,
                        albumArtist = metadata.albumArtist,
                        trackNumber = metadata.trackNumber,
                        durationMillis = metadata.duration,
                        normalizedUrlHost = metadata.normalizedUrlHost,
                        extraTags = metadata.extraTags,
                    )
                    if (metadata.artUrl != null)
                        trackInfo.setArtUrl(metadata.artUrl)
                    trackInfo.resetPlaybackProgress()
                }

                if (mutedHash != null && trackInfo.hash != mutedHash && lastPlaybackState == CommonPlaybackState.Playing)
                    unmute(clearMutedHash = isMuted)

                if (System.currentTimeMillis() < scrobblerPausedTill)
                    return

                if (ignoreScrobble || metadata.artist.isEmpty() || metadata.title.isEmpty()) {
                    ignoreScrobble()
                } else if ((!scrobbleQueue.has(trackInfo) || onlyDurationUpdated) &&
                    (lastPlaybackState == CommonPlaybackState.Playing ||
                            lastPlaybackState == CommonPlaybackState.Waiting && trackInfo.isPlaying) &&
                    trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                ) {
                    // for cases:
                    // - meta is sent after play
                    // - "gapless playback", where playback state never changes
                    scrobble(reschedule = onlyDurationUpdated)
                }

                if (sameAsOld && trackInfo.isPlaying &&
                    trackInfo.scrobbledState in PlayingTrackInfo.ScrobbledState.PREPROCESSED..
                            PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                ) {
                    PanoNotifications.updatePlayingTrackState(trackInfo.toTrackPlayingEvent())
                }
            } else if (trackInfo.updateAdditionalMetadata(metadata.extraTags, metadata.artUrl) &&
                trackInfo.isPlaying &&
                trackInfo.scrobbledState in PlayingTrackInfo.ScrobbledState.PREPROCESSED..
                        PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
            ) {
                PanoNotifications.updatePlayingTrackState(trackInfo.toTrackPlayingEvent())
            }

            checkRatingChanged(metadata.userRating, lastUserRating, sameAsOld)

            lastUserRating = metadata.userRating
        }

        fun ignoreScrobble() {
            // scrobbling may have already started from onMetadataChanged
            scrobbleQueue.remove(trackInfo.lastScrobbleHash)
            PanoNotifications.removeNotificationByKey(trackInfo.notiKey)
            trackInfo.cancelled()
            // do not scrobble again
            lastPlaybackState = CommonPlaybackState.None

            releaseScrobbleLockIfHeldBy(key)
        }

        fun playbackStateChanged(
            playbackInfo: PlaybackInfo,
            ignoreScrobble: Boolean,
        ) {
            if (System.currentTimeMillis() < scrobblerPausedTill)
                return

            if (BuildKonfig.DEBUG || (lastPlaybackState != playbackInfo.state))
                Logger.i { "$playbackInfo lastPlaybackState: $lastPlaybackState ${hashCode().toHexString()}" }

            if (ignoreScrobble) {
                ignoreScrobble()
                return
            }

            val previousPosition = trackInfo.lastKnownPlaybackPositionMillis
            val repeatEndThreshold =
                (trackInfo.durationMillis * 0.85).toLong()
                    .coerceAtLeast(trackInfo.durationMillis - REPEAT_POLL_END_MARGIN)
            val isPossiblyAtStart = trackInfo.durationMillis > 0 && playbackInfo.position >= 0 &&
                    (playbackInfo.position <= START_POS_LIMIT ||
                            previousPosition >= repeatEndThreshold &&
                            playbackInfo.position <= REPEAT_POLL_START_LIMIT &&
                            previousPosition - playbackInfo.position > trackInfo.durationMillis * 0.75)

            val timelineChanged = playbackInfo.state == CommonPlaybackState.Playing &&
                    trackInfo.setTimelineStartTime(playbackInfo.position)

            val playbackStateChanged = lastPlaybackState != playbackInfo.state
            val restarted = isPossiblyAtStart && timelineChanged &&
                    trackInfo.hash == trackInfo.lastScrobbleHash &&
                    (previousPosition > START_POS_LIMIT ||
                            trackInfo.elapsedPlaybackMillis() >=
                            (trackInfo.durationMillis - START_POS_LIMIT).coerceAtLeast(START_POS_LIMIT * 2))

            if (!playbackStateChanged /* bandcamp does this */ &&
                !(playbackInfo.state == CommonPlaybackState.Playing && isPossiblyAtStart) &&
                !timelineChanged
            ) {
                return
            }

            when (playbackInfo.state) {
                CommonPlaybackState.Paused,
                CommonPlaybackState.Stopped,
                CommonPlaybackState.None,
                    -> {
                    pause()
                    Logger.d { "paused timePlayed=${trackInfo.timePlayed}" }
                }

                CommonPlaybackState.Playing -> {
                    if (mutedHash != null && trackInfo.hash != mutedHash)
                        unmute(clearMutedHash = isMuted)

                    if (!isMuted && trackInfo.hash == mutedHash)
                        mute(trackInfo.hash)

                    if (trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.CANCELLED) {
                        trackInfo.resumed()

                        if (restarted) {
                            trackInfo.resetMetadata()
                        }

                        if (trackInfo.hash != trackInfo.lastScrobbleHash || restarted)
                            trackInfo.resetTimePlayed()

                        if (timelineChanged &&
                            scrobbleTimingPrefs.value.useTrackProgress &&
                            trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                        ) {
                            scrobbleQueue.remove(trackInfo.lastScrobbleHash)
                            scrobble()
                        } else if (!scrobbleQueue.has(trackInfo) &&
                            trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED &&
                            (restarted ||
                                    // ignore state=playing, pos=lowValue spam
                                    !(!playbackStateChanged &&
                                            trackInfo.lastScrobbleHash == trackInfo.hash &&
                                            System.currentTimeMillis() - trackInfo.playStartTime < START_POS_LIMIT * 2
                                            )
                                    )
                        ) {
                            scrobble()
                        } else if ((timelineChanged || playbackStateChanged) &&
                            trackInfo.scrobbledState < PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                        ) {
                            // update notification
                            notifyPlayingTrackEvent(trackInfo.toTrackPlayingEvent())
                        } else if ((timelineChanged || playbackStateChanged) &&
                            trackInfo.scrobbledState == PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                        ) {
                            // Resume presence without restarting scrobbling or restoring edit actions.
                            PanoNotifications.updatePlayingTrackState(trackInfo.toTrackPlayingEvent())
                        }
                    }
                }

                CommonPlaybackState.Waiting -> trackInfo.buffering()

                CommonPlaybackState.Other -> {
                }
            }

            lastPlaybackState = playbackInfo.state

        }

        private fun checkRatingChanged(newRating: Float?, oldRating: Float?, trackIsSame: Boolean) {
            val ratingBool =
                if (newRating != null && oldRating != null && newRating != oldRating && trackIsSame) {
                    newRating >= 0.75f
                } else {
                    Logger.d { "newRating=$newRating, skipping" }
                    return
                }

            if (trackInfo.userLovedMayEcho && trackInfo.userLoved != ratingBool || !trackInfo.userLovedMayEcho) {
                Logger.d { "ratingEvent=$ratingBool" }
                val ratedHash = trackInfo.hash
                val ratedScrobbleData = trackInfo.toScrobbleData(false)
                val ratedTimestamp = ratedScrobbleData.timestamp
                Stuff.appScope.launch(Dispatchers.IO) {
                    val linkRatingToLoved =
                        PlatformStuff.mainPrefs.data.map { it.linkRatingToLoved }.first()
                    if (linkRatingToLoved) {
                        if (trackInfo.hash == ratedHash &&
                            trackInfo.toScrobbleData(false).timestamp == ratedTimestamp
                        ) {
                            trackInfo.loved(userLoved = ratingBool, mayEcho = false)
                            if (trackInfo.isPlaying &&
                                trackInfo.notiKey in PanoNotifications.playingTrackStates.value
                            ) {
                                PanoNotifications.notifyScrobble(trackInfo.toTrackPlayingEvent())
                            }
                        }

                        ScrobbleEverywhere.loveOrUnlove(
                            ratedScrobbleData,
                            love = ratingBool
                        )
                    }
                }
            }
        }

        open fun pause() {
            if (lastPlaybackState == CommonPlaybackState.Playing) {
                trackInfo.addTimePlayed()
            }
            trackInfo.paused()

            scrobbleQueue.remove(trackInfo.lastScrobbleHash)
            PanoNotifications.removeNotificationByKey(trackInfo.notiKey)
            if (isMuted)
                unmute(clearMutedHash = false)

            releaseScrobbleLockIfHeldBy(key)

            DiscordRpc.paused(trackInfo.hash)
        }

        open fun stop() {
            DiscordRpc.paused(trackInfo.hash)
            CoverUploader.dequeue(key)
        }

        abstract fun love()
        abstract fun unlove()
        abstract fun skip()
        abstract fun onBeforeScrobble()
        fun onAlbumArt(artImage: SessionArtImage) {
            if (!trackInfo.artUrlState.url.isNullOrEmpty())
                return

            val artTrackHash = trackInfo.hash
            val artTrackGeneration = trackInfo.trackGeneration
            val metaHash = Objects.hash(artImage.metaHash(), artTrackHash)
            if (metaHash == trackInfo.localAlbumArtMetaHash)
                return

            Stuff.appScope.launch(Dispatchers.IO) {
                val contentHash = artImage.contentHash()
                if (contentHash == 0L)
                    return@launch
                if (trackInfo.hash != artTrackHash ||
                    trackInfo.trackGeneration != artTrackGeneration
                )
                    return@launch

                CoverUploader.enqueue(key, artImage, contentHash)

                if (trackInfo.hash == artTrackHash &&
                    trackInfo.trackGeneration == artTrackGeneration
                ) {
                    val changed = trackInfo.localAlbumArtHash != contentHash
                    trackInfo.putLocalAlbumArtHash(metaHash, contentHash)
                    if (changed &&
                        trackInfo.isPlaying &&
                        trackInfo.artUrlState.url.isNullOrEmpty() &&
                        trackInfo.scrobbledState in PlayingTrackInfo.ScrobbledState.PREPROCESSED..
                                PlayingTrackInfo.ScrobbledState.SCROBBLE_SUBMITTED
                    ) {
                        PanoNotifications.updatePlayingTrackState(trackInfo.toTrackPlayingEvent())
                    }
                }
            }
        }
    }

    companion object {
        private const val START_POS_LIMIT = 1500L
        private const val REPEAT_POLL_START_LIMIT = 5_000L
        private const val REPEAT_POLL_END_MARGIN = 10_000L

        // how long a newly-arriving session is given to find out whether the
        // current lock holder is just lingering through a state-update lag
        // (transition overlap) vs. genuinely still playing (real concurrency)
        private const val SCROBBLE_LOCK_GRACE_S = 8
    }
}
