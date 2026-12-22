package dev.etorix.panoscrobbler.api

import androidx.collection.LruCache
import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.api.lastfm.Album
import dev.etorix.panoscrobbler.api.lastfm.Artist
import dev.etorix.panoscrobbler.api.lastfm.FULL_ARTIST_CREDIT_TAG
import dev.etorix.panoscrobbler.api.lastfm.ScrobbleData
import dev.etorix.panoscrobbler.api.lastfm.Track
import dev.etorix.panoscrobbler.api.teal.Teal
import dev.etorix.panoscrobbler.db.BlockPlayerAction
import dev.etorix.panoscrobbler.db.BlockedMetadataDao.Companion.getBlockedEntry
import dev.etorix.panoscrobbler.db.PanoDb
import dev.etorix.panoscrobbler.db.RegexEditsDao
import dev.etorix.panoscrobbler.db.ScrobbleSource
import dev.etorix.panoscrobbler.db.SeenTrackAlbumAssociation
import dev.etorix.panoscrobbler.db.SimpleEditsDao.Companion.findAndPerformEdit
import dev.etorix.panoscrobbler.discordrpc.CoverUploader
import dev.etorix.panoscrobbler.edits.RegexPreset
import dev.etorix.panoscrobbler.edits.RegexPresets
import dev.etorix.panoscrobbler.edits.TitleParseException
import dev.etorix.panoscrobbler.imageloader.StarMapper
import dev.etorix.panoscrobbler.pref.MainPrefs
import dev.etorix.panoscrobbler.utils.FirstArtistExtractor
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import dev.etorix.panoscrobbler.utils.Stuff.mapConcurrently
import dev.etorix.panoscrobbler.work.PendingScrobblesWork
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource


data class PreprocessResult(
    val scrobbleData: ScrobbleData,
    val userEditsApplied: Boolean = false,
    val presetsApplied: Boolean = false,
    val titleParseFailed: Boolean = false,
    val blockPlayerAction: BlockPlayerAction? = null,
    val userLoved: Boolean = false,
    private val fetchAlbumValue: Boolean = false,
) {
    val canFetchAlbum: Boolean
        get() = (fetchAlbumValue || !userEditsApplied) && scrobbleData.album.isNullOrEmpty()
}

data class AdditionalMetadataResult(
    val scrobbleData: ScrobbleData?,
    val artUrl: String?,
    val shouldFetchAgain: Boolean = false,
) {
    companion object {
        val Empty = AdditionalMetadataResult(
            scrobbleData = null,
            artUrl = null,
        )
        val FetchAgain = AdditionalMetadataResult(
            scrobbleData = null,
            artUrl = null,
            shouldFetchAgain = true,
        )
    }
}

object ScrobbleEverywhere {
    private val altSourceAlbumsCache = LruCache<String, AlbumItem>(50)
    private val lastfmAlbumsCache = LruCache<String, Album>(50)
    private var artistWithDelimitersMaxId: Int? = null
    private class RateLimiter(private val maxRequests: Int, private val window: Duration) {
        private val timestamps = ArrayDeque<TimeMark>()

        @Synchronized
        fun tryAcquire(): Boolean {
            if (timestamps.size == maxRequests) {
                if (timestamps.first().elapsedNow() < window)
                    return false
                timestamps.removeFirst()
            }
            timestamps.addLast(TimeSource.Monotonic.markNow())
            return true
        }

        @Synchronized
        fun retryAfter(): Duration {
            if (timestamps.size < maxRequests) return Duration.ZERO
            val remaining = window - timestamps.first().elapsedNow()
            return if (remaining.isPositive()) remaining else Duration.ZERO
        }

        companion object {
            val nowPlaying = RateLimiter(2, 10.seconds)
            val altMetadata = RateLimiter(4, 60.seconds)
        }
    }

    fun altMetadataRetryAfter(): Duration = RateLimiter.altMetadata.retryAfter()

    private suspend fun performEditsAndBlocks(
        scrobbleData: ScrobbleData,
        trackUrlDomain: String?,
        runPresets: Boolean
    ): PreprocessResult {
        var scrobbleData = scrobbleData
        val blockedMetadata = PanoDb.db
            .getBlockedMetadataDao()
            .getBlockedEntry(scrobbleData)

        if (blockedMetadata != null)
            return PreprocessResult(
                scrobbleData,
                blockPlayerAction = blockedMetadata.blockPlayerAction
            )


        var userEditsApplied = false
        var presetsApplied = false
        var titleParseFailed = false
        var continueMatching = true
        var fetchAlbumValue = false

        PanoDb.db.getSimpleEditsDao().findAndPerformEdit(scrobbleData)
            ?.also { [newScrobbleData, _continueMatching] ->
                scrobbleData = newScrobbleData
                userEditsApplied = true
                continueMatching = _continueMatching
            }

        if (continueMatching) {
            val regexes = PanoDb.db
                .getRegexEditsDao()
                .enabledFlow()
                .first()

            val regexResults = RegexEditsDao.performRegexReplace(scrobbleData, regexes)

            if (regexResults.blockPlayerAction != null) {
                return PreprocessResult(
                    scrobbleData,
                    blockPlayerAction = regexResults.blockPlayerAction
                )
            } else if (regexResults.scrobbleData != null) {
                scrobbleData = regexResults.scrobbleData
                userEditsApplied = true
                continueMatching = regexResults.matches.last().continueMatching
                fetchAlbumValue = regexResults.matches.any { it.replacement?.fetchAlbum == true }
            }
        }

        if (continueMatching) {
            PanoDb.db.getSimpleEditsDao().findAndPerformEdit(scrobbleData)
                ?.also { [newScrobbleData, _continueMatching] ->
                    scrobbleData = newScrobbleData
                    userEditsApplied = true
                    continueMatching = _continueMatching
                }
        }

        if (runPresets && continueMatching) {
            try {
                val presetsResult = RegexPresets.applyAllPresets(
                    scrobbleData,
                    trackUrlDomain,
                    userEditsApplied
                )

                if (presetsResult != null) {
                    scrobbleData = presetsResult.scrobbleData
                    presetsApplied = true
                }
            } catch (_: TitleParseException) {
                titleParseFailed = true
            }

            // extract first artist if enabled
            if (!titleParseFailed &&
                scrobbleData.appId in
                PlatformStuff.mainPrefs.data.map { it.extractFirstArtistPackages }.first()
            ) {
                val parseTitleWithFallback =
                    PlatformStuff.mainPrefs.data.map {
                        it.getRegexPresetApps(RegexPreset.parse_title_with_fallback)
                    }.first()

                val artistWithDelimitersDao = PanoDb.db.getArtistsWithDelimitersDao()

                val maxId = artistWithDelimitersDao.maxId()

                val updatedUserAllowlist = if (artistWithDelimitersMaxId != maxId)
                    artistWithDelimitersDao.allFlow().first()
                else
                    null

                val firstArtist = FirstArtistExtractor.extract(
                    scrobbleData.artist,
                    useAnd = scrobbleData.appId in parseTitleWithFallback,
                    updatedUserAllowlist = updatedUserAllowlist
                )

                if (firstArtist != scrobbleData.artist)
                    presetsApplied = true

                scrobbleData = scrobbleData.copy(
                    artist = firstArtist,
                    extraTags = if (firstArtist != scrobbleData.artist)
                        scrobbleData.extraTags + (FULL_ARTIST_CREDIT_TAG to scrobbleData.artist)
                    else
                        scrobbleData.extraTags,
                    albumArtist = if (scrobbleData.albumArtist == scrobbleData.artist && firstArtist != scrobbleData.artist)
                        firstArtist
                    else
                        scrobbleData.albumArtist
                )
            }
        }

        return PreprocessResult(
            presetsApplied = presetsApplied,
            userEditsApplied = userEditsApplied,
            titleParseFailed = titleParseFailed,
            scrobbleData = scrobbleData.trimmed(),
            fetchAlbumValue = fetchAlbumValue,
        )
    }

    suspend fun preprocessMetadata(
        origScrobbleData: ScrobbleData,
        trackUrlDomain: String?,
    ): PreprocessResult {

        Logger.i { "preprocessMetadata " + origScrobbleData.artist + " - " + origScrobbleData.track }

        val preprocessResult = performEditsAndBlocks(origScrobbleData, trackUrlDomain, true)

        if (preprocessResult.blockPlayerAction != null) return preprocessResult

        val preprocessResult2 =
            if (!preprocessResult.userEditsApplied && preprocessResult.presetsApplied) {
                // don't try to parse title again here
                val edited =
                    performEditsAndBlocks(preprocessResult.scrobbleData, trackUrlDomain, false)
                if (edited.scrobbleData.artist == preprocessResult.scrobbleData.artist) edited
                else edited.copy(
                    scrobbleData = edited.scrobbleData.copy(
                        extraTags = edited.scrobbleData.extraTags - FULL_ARTIST_CREDIT_TAG,
                    )
                )
            } else {
                preprocessResult
            }

        val seenTrack = PanoDb.db.getSeenEntitiesDao()
            .getTrackWithLovedState(
                preprocessResult2.scrobbleData.artist,
                preprocessResult2.scrobbleData.track
            )

        return if (seenTrack != null)
            preprocessResult2.copy(
                userLoved = seenTrack.isLoved == true
            )
        else
            preprocessResult2
    }

    suspend fun fetchMissingMetadata(scrobbleData: ScrobbleData): AdditionalMetadataResult {
        when {
            scrobbleData.album.isNullOrEmpty() &&
                    PlatformStuff.mainPrefs.data.map { it.deezerApi }.first() && (
                    scrobbleData.appId == Stuff.PACKAGE_DEEZER_WIN ||
                            scrobbleData.appId == Stuff.PACKAGE_DEEZER_WIN_EXE ||
                            scrobbleData.appId.equals(
                                Stuff.PACKAGE_DEEZER_WIN_STORE,
                                ignoreCase = true
                            )
                    ) -> {
                return fetchAlbumFromAltSource(
                    requester = Requesters.getAltMetadataRequester(MetadataLookupEntity.Source.deezer),
                    scrobbleData = scrobbleData
                )
            }
        }

        return AdditionalMetadataResult.Empty
    }

    suspend fun nowPlaying(
        scrobbleData: ScrobbleData,
        canRequest: () -> Boolean = RateLimiter.nowPlaying::tryAcquire,
    ): Map<Scrobblable, Result<ScrobbleResult>> {
        if (!canRequest())
            return emptyMap()

        return Scrobblables.all
            .filter { it.userAccount.canScrobble }
            .mapConcurrently(5) {
                it to it.updateNowPlaying(scrobbleData)
            }.toMap()
    }

    suspend fun scrobble(scrobbleData: ScrobbleData) {
        Logger.i { "scrobble " + scrobbleData.artist + " - " + scrobbleData.track }

        // track player
        if (scrobbleData.appId != null) {
            val scrobbleSource = ScrobbleSource(
                timeMillis = scrobbleData.timestamp,
                pkg = scrobbleData.appId,
                artist = scrobbleData.artist,
                track = scrobbleData.track,
                album = scrobbleData.album,
            )
            PanoDb.db
                .getScrobbleSourcesDao()
                .insert(scrobbleSource)
        }

        val scrobblables = Scrobblables.all.filter { it.userAccount.canScrobble }

        val scrobbleResults = scrobblables
            .mapConcurrently(5) {
                it to it.scrobble(scrobbleData)
            }.toMap()

        val pendingScrobblesDao = PanoDb.db.getPendingScrobblesDao()

        val permanentTealError = scrobbleResults.entries.firstNotNullOfOrNull { (scrobblable, result) ->
            result.exceptionOrNull()?.takeIf { scrobblable is Teal && Teal.isPermanentPlayError(it) }
        }
        if (permanentTealError != null) {
            Logger.w(permanentTealError) { "Not queuing permanent teal.fm failure for retry" }
            Stuff.globalExceptionFlow.tryEmit(permanentTealError)
        }

        val retryableFailures = scrobbleResults.filter { (scrobblable, result) ->
            !result.isSuccess &&
                !(scrobblable is Teal && result.exceptionOrNull()?.let(Teal::isPermanentPlayError) == true)
        }

        val failed = scrobbleResults.isEmpty() || retryableFailures.isNotEmpty()

        if (failed) {
            val services = if (scrobbleResults.isEmpty())
                scrobblables.map { it.userAccount.type }
            else
                retryableFailures.keys.map { it.userAccount.type }

            val exceptions = retryableFailures.values.mapNotNull { it.exceptionOrNull() }

            pendingScrobblesDao.insert(scrobbleData, ScrobbleEvent.scrobble, services, exceptions)
            PendingScrobblesWork.schedule(false)
        } else {
            // all retryable services succeeded
            if (pendingScrobblesDao.canForceRetry())
                PendingScrobblesWork.schedule(true)
        }

        // if it has album, update cache

        if (!scrobbleData.album.isNullOrEmpty()) {
            PanoDb.db.getSeenEntitiesDao().saveRecentTracks(
                listOf(scrobbleData.toTrack()),
                mayHaveAlbumArt = false,
                savedLoved = false,
                priority = SeenTrackAlbumAssociation.Priority.MEDIA_PLAYER
            )
        }
    }

    suspend fun loveOrUnlove(scrobbleData: ScrobbleData, love: Boolean) {
        if (scrobbleData.artist.isEmpty() || scrobbleData.track.isEmpty())
            return

        // update the cache
        PanoDb.db.getSeenEntitiesDao()
            .saveLovedTracks(
                listOf(
                    scrobbleData.toTrack().copy(userloved = love)
                )
            )

        val dao = PanoDb.db.getPendingScrobblesDao()
        val pl = dao.findLoved(scrobbleData.artist, scrobbleData.track)
        val allScrobblables = Scrobblables.all
        val requestedEvent = if (love) ScrobbleEvent.love else ScrobbleEvent.unlove
        if (pl != null) {
            if (pl.event == requestedEvent) return
            val services = pl.services + allScrobblables.map { it.userAccount.type }
            val newPl = pl.copy(services = services, event = requestedEvent)
            if (dao.update(newPl) > 0) {
                PendingScrobblesWork.schedule(false)
                return
            }
        }

        val loveResults = allScrobblables.mapConcurrently(5) {
            it to it.loveOrUnlove(scrobbleData, love)
        }.toMap()

        if (loveResults.values.any { !it.isSuccess }) {
            val services = loveResults.mapNotNull { [scrobblable, result] ->
                if (!result.isSuccess)
                    scrobblable.userAccount.type
                else
                    null
            }

            val exceptions = loveResults.values.mapNotNull { it.exceptionOrNull() }

            if (services.isNotEmpty()) {
                dao.insert(scrobbleData, requestedEvent, services, exceptions)
                PendingScrobblesWork.schedule(false)
            }
        }
    }

    private fun createCacheKey(one: String, two: String): String {
        return "${one.lowercase()}||${two.lowercase()}"
    }

    suspend fun guessAlbumFromCacheLastfm(
        scrobbleData: ScrobbleData,
        canRequest: () -> Boolean = RateLimiter.altMetadata::tryAcquire,
    ): AdditionalMetadataResult {
        if (!scrobbleData.album.isNullOrEmpty() ||
            !PlatformStuff.mainPrefs.data.map { it.fetchAlbum }.first()) {
            return AdditionalMetadataResult.Empty
        }

        val album = PanoDb.db.getSeenEntitiesDao().getBestAlbumsForTrack(
            scrobbleData.artist,
            scrobbleData.track,
        ).firstOrNull()
        if (album != null) {
            return AdditionalMetadataResult(
                scrobbleData = scrobbleData.copy(album = album.album),
                artUrl = album.artUrl,
            )
        }

        val artist = scrobbleData.artist
        val title = scrobbleData.track

        var fetchedTrack: Track? = null

        val trackObj = Track(title, null, Artist(artist))
        if (!canRequest()) return AdditionalMetadataResult.FetchAgain
        Requesters.lastfmUnauthedRequester.getTrackInfo2(trackObj)
            .onSuccess {
                fetchedTrack = it
            }

        if (fetchedTrack != null)
            return extractAlbum(fetchedTrack, scrobbleData)

        return AdditionalMetadataResult.Empty
    }

    private fun extractAlbum(
        track: Track,
        scrobbleData: ScrobbleData,
    ): AdditionalMetadataResult {
        val albumArtistName = track.album?.artist?.name

        if (track.album != null) {
            var cacheKey = createCacheKey(
                track.artist.name,
                track.album.name
            )
            lastfmAlbumsCache.put(cacheKey, track.album)

            // also cache with album artist if different
            if (albumArtistName != null && albumArtistName != track.artist.name) {
                cacheKey = createCacheKey(
                    albumArtistName,
                    track.album.name
                )
                lastfmAlbumsCache.put(cacheKey, track.album)
            }
        }

        val sd = scrobbleData.copy(
            artist = track.artist.name,
            track = track.name,
            album = track.album?.name?.removeSuffix(" - Single"),
            albumArtist = albumArtistName,
        )

        val artUrl = track.album?.image?.medium?.let {
            it.takeIf { StarMapper.STAR_PATTERN !in it }
        }

        return AdditionalMetadataResult(
            scrobbleData = sd,
            artUrl = artUrl,
        )
    }

    // from bl4zee1g's fork
    // Deezer titles carry suffixes like "(feat. X)" that scrobblers often omit
    private fun String.comparableTitle(): String =
        replace(Regex("""\s*[(\[][^)\]]*[)\]]"""), "").trim().ifEmpty { trim() }.lowercase()

    private fun String.comparableArtist(): String =
        trim().lowercase().replace(Regex("""\s+"""), " ")

    private val artistSplitRegex = Regex("""(?i)\s*(?:,|;|&|\bfeat\.?\b|\bft\.?\b|\bfeaturing\b|\s/\s|\sx\s)\s*""")

    internal fun matchesArtistCredit(
        expectedArtists: List<String>,
        itemArtists: List<ArtistItem>,
    ): Boolean {
        val normalizedItemArtists = itemArtists
            .map { it.name.comparableArtist() }
            .filter { it.isNotEmpty() }
        if (normalizedItemArtists.isEmpty()) return false

        val expectedCandidates = buildSet {
            expectedArtists.forEach { raw ->
                val full = raw.comparableArtist()
                if (full.isNotEmpty()) {
                    add(full)
                    raw.split(artistSplitRegex)
                        .map { it.comparableArtist() }
                        .filter { it.isNotEmpty() }
                        .forEach(::add)
                }
            }
        }
        if (expectedCandidates.isEmpty()) return false

        val joinedItemArtists = normalizedItemArtists.joinToString(", ")
        return joinedItemArtists in expectedCandidates ||
                normalizedItemArtists.any { it in expectedCandidates }
    }

    suspend fun fetchAlbumArtForDiscordRpc(
        localAlbumArtHash: Long,
        scrobbleData: ScrobbleData,
        canRequest: () -> Boolean = RateLimiter.altMetadata::tryAcquire,
        attemptedSources: MutableSet<MainPrefs.DiscordRpcSettings.AlbumArtSources> = mutableSetOf(),
    ): AdditionalMetadataResult {
        // db cache
        if (!scrobbleData.album.isNullOrEmpty()) {
            val cacheKeyAlbum = createCacheKey(
                scrobbleData.artist,
                scrobbleData.album
            )

            val album =
                lastfmAlbumsCache[cacheKeyAlbum] ?: scrobbleData.albumArtist?.let { albumArtist ->
                    lastfmAlbumsCache[createCacheKey(albumArtist, scrobbleData.album)]
                }

            val cachedArtUrl = album?.image?.medium?.takeIf {
                it.isNotEmpty() && StarMapper.STAR_PATTERN !in it
            }
            if (cachedArtUrl != null) {
                return AdditionalMetadataResult(
                    scrobbleData = null,
                    artUrl = cachedArtUrl,
                )
            }

            val dao = PanoDb.db.getSeenEntitiesDao()

            val bestAlbum = dao.getBestAlbumsForTrack(
                scrobbleData.albumArtist ?: scrobbleData.artist,
                scrobbleData.track
            ).firstOrNull { it.artUpdatedAt != null }

            val dbArtUrl = bestAlbum?.artUrl?.takeIf {
                it.isNotEmpty() && StarMapper.STAR_PATTERN !in it
            }
            if (dbArtUrl != null) {
                return AdditionalMetadataResult(
                    scrobbleData = null,
                    artUrl = dbArtUrl,
                )
            }
        }

        val prefs = PlatformStuff.mainPrefs.data.first()

        val artSources = prefs.discordRpc.albumArtSourcesP

        // upload
        if (MainPrefs.DiscordRpcSettings.AlbumArtSources.Upload in artSources &&
            MainPrefs.DiscordRpcSettings.AlbumArtSources.Upload !in attemptedSources
        ) {
            attemptedSources += MainPrefs.DiscordRpcSettings.AlbumArtSources.Upload
            val uploadedUrl =
                CoverUploader.cachedOrUploadedUrl(localAlbumArtHash, prefs.discordRpc)

            if (uploadedUrl != null) {
                return AdditionalMetadataResult(
                    scrobbleData = null,
                    artUrl = uploadedUrl,
                )
            }
        }

        // cached alt metadata (check before rate-limited network calls)
        val altSource = prefs.altMetadataSourceP
        if (MainPrefs.DiscordRpcSettings.AlbumArtSources.AltMetadataSource in artSources &&
            altSource != null
        ) {
            val cachedAltArtUrl = cachedAltAlbum(altSource, scrobbleData)?.image?.medium?.takeIf { it.isNotEmpty() }
            if (cachedAltArtUrl != null) {
                return AdditionalMetadataResult(
                    scrobbleData = null,
                    artUrl = cachedAltArtUrl,
                )
            }
        }

        var rateLimited = false

        // lastfm now playing (requires album name to match against now playing entry)
        if (!scrobbleData.album.isNullOrEmpty() &&
            prefs.submitNowPlaying &&
            MainPrefs.DiscordRpcSettings.AlbumArtSources.LastfmNowPlaying in artSources &&
            MainPrefs.DiscordRpcSettings.AlbumArtSources.LastfmNowPlaying !in attemptedSources
        ) {
            var nowPlayingArtUrl: String? = null
            Scrobblables.all.firstOrNull { it.userAccount.type == AccountType.LASTFM && it.userAccount.canScrobble }
                ?.let { lastfm ->
                    if (!canRequest()) {
                        rateLimited = true
                    } else {
                        attemptedSources += MainPrefs.DiscordRpcSettings.AlbumArtSources.LastfmNowPlaying
                        delay(1.seconds) // wait a bit to let lastfm update now playing
                        lastfm.getRecents(1, includeNowPlaying = true, limit = 1)
                            .onSuccess {
                                val npTrack = it.entries.firstOrNull {
                                    it.album?.name?.equals(scrobbleData.album, ignoreCase = true) == true
                                }
                                if (npTrack != null) {
                                    nowPlayingArtUrl = extractAlbum(
                                        npTrack,
                                        scrobbleData,
                                    ).artUrl?.takeIf { it.isNotEmpty() }
                                } else {
                                    Logger.i { "no matching now playing album found" }
                                }
                            }
                    }
                }
            if (nowPlayingArtUrl != null) {
                return AdditionalMetadataResult(
                    scrobbleData = null,
                    artUrl = nowPlayingArtUrl,
                )
            }
        }

        // alt metadata (supports both album lookup and album-less track lookup)
        if (MainPrefs.DiscordRpcSettings.AlbumArtSources.AltMetadataSource in artSources &&
            MainPrefs.DiscordRpcSettings.AlbumArtSources.AltMetadataSource !in attemptedSources &&
            prefs.altMetadataSourceP != null
        ) {
            if (!canRequest()) {
                rateLimited = true
            } else {
                attemptedSources += MainPrefs.DiscordRpcSettings.AlbumArtSources.AltMetadataSource
                val altResult = fetchAlbumFromAltSource(
                    requester = Requesters.getAltMetadataRequester(prefs.altMetadataSourceP!!),
                    scrobbleData = scrobbleData
                ).copy(scrobbleData = null)
                if (!altResult.artUrl.isNullOrEmpty()) return altResult
            }
        }

        return if (rateLimited) AdditionalMetadataResult.FetchAgain else AdditionalMetadataResult.Empty
    }

    internal fun altAlbumCacheKey(
        source: MetadataLookupEntity.Source,
        scrobbleData: ScrobbleData,
    ): String {
        val albumName = scrobbleData.album?.ifEmpty { null }
        return if (albumName != null) {
            val albumArtistName = scrobbleData.albumArtist?.ifEmpty { null } ?: scrobbleData.artist
            createCacheKey("${source.name}:$albumArtistName", "al:$albumName")
        } else {
            createCacheKey("${source.name}:${scrobbleData.artist}", "tr:${scrobbleData.track}")
        }
    }

    private fun cachedAltAlbum(
        source: MetadataLookupEntity.Source,
        scrobbleData: ScrobbleData,
    ): AlbumItem? = altSourceAlbumsCache[altAlbumCacheKey(source, scrobbleData)]

    private suspend fun fetchAlbumFromAltSource(
        requester: MetadataLookupSource,
        scrobbleData: ScrobbleData,
    ): AdditionalMetadataResult {
        val artistName = scrobbleData.albumArtist ?: scrobbleData.artist
        val albumName = scrobbleData.album?.ifEmpty { null }
        val lookupCacheKey = altAlbumCacheKey(requester.source, scrobbleData)
        var cachedAlbum = altSourceAlbumsCache[lookupCacheKey]

        if (cachedAlbum == null) {
            val expectedArtists = listOfNotNull(scrobbleData.albumArtist, scrobbleData.artist)
            if (albumName != null) {
                requester.searchAlbums(
                    "\"$artistName\" \"$albumName\"",
                    limit = 5
                ).onFailure {
                    Logger.w(it) { "Failed to search Deezer for album" }
                }.onSuccess {
                    Logger.d { "deezer albums: ${it.joinToString("\n")}" }
                    cachedAlbum = it.firstOrNull {
                        it.name.comparableTitle() == albumName.comparableTitle() &&
                                matchesArtistCredit(expectedArtists, it.artists)
                    }
                }
            } else {
                requester.searchTracks(
                    "\"${scrobbleData.artist}\" \"${scrobbleData.track}\"",
                    limit = 5
                ).onFailure {
                    Logger.w(it) { "Failed to search Deezer for track" }
                }.onSuccess {
                    Logger.d { "deezer tracks: ${it.joinToString("\n")}" }
                    cachedAlbum = it.firstOrNull {
                        it.name.comparableTitle() == scrobbleData.track.comparableTitle() &&
                                matchesArtistCredit(
                                    expectedArtists,
                                    it.artists.ifEmpty { it.album?.artists.orEmpty() },
                                )
                    }?.album
                }
            }
        }

        if (cachedAlbum != null) {
            val sd = scrobbleData.copy(
                album = albumName ?: cachedAlbum.name
            )

            altSourceAlbumsCache.put(lookupCacheKey, cachedAlbum)
            if (albumName == null && !sd.album.isNullOrEmpty()) {
                altSourceAlbumsCache.put(
                    altAlbumCacheKey(requester.source, sd),
                    cachedAlbum
                )
            }

            return AdditionalMetadataResult(
                scrobbleData = sd,
                artUrl = cachedAlbum.image?.medium,
            )
        }

        return AdditionalMetadataResult.Empty
    }
}
