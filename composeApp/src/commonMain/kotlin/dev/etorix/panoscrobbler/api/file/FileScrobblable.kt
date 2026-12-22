package dev.etorix.panoscrobbler.api.file

import co.touchlab.kermit.Logger
import com.jsoizo.kotlincsv.csvReader
import com.jsoizo.kotlincsv.csvWriter
import com.jsoizo.kotlincsv.writer.write
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.Scrobblable
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.ScrobbleEvent
import dev.etorix.panoscrobbler.api.ScrobbleResult
import dev.etorix.panoscrobbler.api.UserAccountSerializable
import dev.etorix.panoscrobbler.api.UserCached
import dev.etorix.panoscrobbler.api.cache.CacheStrategy
import dev.etorix.panoscrobbler.api.lastfm.Album
import dev.etorix.panoscrobbler.api.lastfm.Artist
import dev.etorix.panoscrobbler.api.lastfm.MusicEntry
import dev.etorix.panoscrobbler.api.lastfm.PageAttr
import dev.etorix.panoscrobbler.api.lastfm.PageResult
import dev.etorix.panoscrobbler.api.lastfm.ScrobbleData
import dev.etorix.panoscrobbler.api.lastfm.Track
import dev.etorix.panoscrobbler.api.lastfm.User
import dev.etorix.panoscrobbler.api.listenbrainz.ListenBrainzMbidResolver
import dev.etorix.panoscrobbler.charts.ListeningActivity
import dev.etorix.panoscrobbler.charts.TimePeriod
import dev.etorix.panoscrobbler.ui.PackageName
import dev.etorix.panoscrobbler.ui.PackageNameMetadata.englishLabel
import dev.etorix.panoscrobbler.ui.PackageNameMetadata.version
import dev.etorix.panoscrobbler.utils.PanoTimeFormatter
import dev.etorix.panoscrobbler.utils.PlatformFile
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.Stuff
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.cancellation.CancellationException

class FileScrobblable internal constructor(
    userAccount: UserAccountSerializable,
    private val cacheDirProvider: () -> File,
) : Scrobblable(userAccount) {
    constructor(userAccount: UserAccountSerializable) : this(
        userAccount = userAccount,
        cacheDirProvider = { PlatformStuff.cacheDir },
    )

    private val fileType = FileFormat.valueOf(userAccount.authKey)

    private val platformFile = PlatformFile(userAccount.apiRoot!!)
    private val csvReader by lazy { csvReader() }
    private val csvWriter by lazy { csvWriter() }
    private var csvHeaderChecked = false

    private suspend fun checkFile(ensureHeader: Boolean = true) {
        if (!platformFile.isWritable())
            throw FException("File is not writable")

        if (ensureHeader) {
            ensureCsvHeader()
        }
    }

    override suspend fun updateNowPlaying(scrobbleData: ScrobbleData): Result<ScrobbleResult> {
        // no op
        return Result.success(ScrobbleResult(false))
    }

    override suspend fun scrobble(scrobbleData: ScrobbleData): Result<ScrobbleResult> =
        appendEntries(listOf(scrobbleData), ScrobbleEvent.scrobble)

    override suspend fun scrobble(scrobbleDatas: List<ScrobbleData>): Result<ScrobbleResult> =
        appendEntries(scrobbleDatas, ScrobbleEvent.scrobble)

    override suspend fun loveOrUnlove(
        scrobbleData: ScrobbleData,
        love: Boolean
    ): Result<ScrobbleResult> =
        appendEntries(
            listOf(scrobbleData.copy(timestamp = System.currentTimeMillis())),
            if (love) ScrobbleEvent.love else ScrobbleEvent.unlove,
        )

    private suspend fun appendEntries(
        scrobbleDatas: List<ScrobbleData>,
        event: ScrobbleEvent,
    ): Result<ScrobbleResult> {
        if (scrobbleDatas.isEmpty()) return Result.success(ScrobbleResult(false))

        return try {
            mutexFor(platformFile.uri).withLock {
                checkFile()

                val payload = ByteArrayOutputStream().also { buffer ->
                    when (fileType) {
                        FileFormat.csv -> {
                            csvWriter.write(
                                scrobbleDatas.map { Entry.fromScrobbleData(it, event).toCsvRow() },
                                buffer,
                            )
                        }

                        FileFormat.jsonl -> {
                            scrobbleDatas.forEach { data ->
                                buffer.write(
                                    (Entry.fromScrobbleData(data, event).toJson() + "\n").toByteArray()
                                )
                            }
                        }
                    }
                }.toByteArray()

                platformFile.writeAppend { outputStream ->
                    outputStream.write(payload)
                }
            }

            Result.success(ScrobbleResult(false))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    override suspend fun delete(track: Track): Result<Unit> {
        // no op
        return Result.success(Unit)
    }

    override suspend fun getRecents(
        page: Int,
        username: String,
        cached: Boolean,
        from: Long,
        to: Long,
        includeNowPlaying: Boolean,
        limit: Int, // ignore the limit for files, we go by max bytes instead
    ): Result<PageResult<Track>> {

        return try {
            if (cached)
                throw IllegalStateException("Cache not supported")

            mutexFor(platformFile.uri).withLock {
                checkFile(ensureHeader = false)

                val entries = mutableListOf<Track>()

                var readFirstLine = false

                platformFile.readLastNBytes(MAX_SIZE) { inputStream, nExceedsLength ->
                    inputStream.bufferedReader().useLines { sequence ->
                        sequence.forEach { line ->
                            val cleanLine = if (!readFirstLine) {
                                readFirstLine = true
                                val normalized = line.removePrefix("\uFEFF")

                                // if lengthExceeds, the first line is probably incomplete, so discard it
                                if (nExceedsLength ||
                                    fileType == FileFormat.csv && normalized.startsWith(Entry::timeHuman.name)
                                )
                                    return@forEach

                                normalized
                            } else {
                                line
                            }

                            val entry: Entry
                            if (fileType == FileFormat.csv) {
                                val row = csvReader.readAll(cleanLine).firstOrNull() ?: return@forEach
                                entry = Entry.fromCsvRow(row)
                            } else {
                                entry = try {
                                    Entry.fromJson(cleanLine)
                                } catch (e: SerializationException) {
                                    return@forEach
                                }
                            }

                            entries += Track(
                                name = entry.track,
                                artist = Artist(entry.artist),
                                album = entry.album?.let { albumName ->
                                    Album(albumName, entry.albumArtist?.let { Artist(it) })
                                },
                                userloved = entry.event == ScrobbleEvent.love,
                                userHated = entry.event == ScrobbleEvent.unlove,
                                duration = entry.durationMs,
                                date = entry.timeMs,
                                appId = entry.mediaPlayerPackage,
                            )
                        }
                    }
                }

                Result.success(
                    PageResult(
                        PageAttr(
                            page = 1,
                            totalPages = 1,
                            total = entries.size
                        ),
                        entries = entries.asReversed(),
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    override suspend fun getLoves(
        page: Int,
        username: String,
        cacheStrategy: CacheStrategy,
        limit: Int,
    ): Result<PageResult<Track>> {
        // no op
        return Result.success(createEmptyPageResult())
    }

    override suspend fun getFriends(
        page: Int,
        username: String,
        cached: Boolean,
        limit: Int,
    ): Result<PageResult<User>> {
        // no op
        return Result.success(createEmptyPageResult())
    }

    override suspend fun loadDrawerData(username: String) = null

    override suspend fun getCharts(
        type: Int,
        timePeriod: TimePeriod,
        page: Int,
        username: String,
        cacheStrategy: CacheStrategy,
        limit: Int,
    ): Result<PageResult<out MusicEntry>> {
        // no op
        return Result.success(createEmptyPageResult())
    }

    override suspend fun getListeningActivity(
        timePeriod: TimePeriod,
        user: UserCached?,
        cacheStrategy: CacheStrategy,
    ): ListeningActivity {
        // no op
        return ListeningActivity()
    }

    suspend fun convert(fromFile: PlatformFile, fromType: FileFormat) {
        if (!platformFile.isWritable() || !fromFile.isWritable())
            throw FException("File is not writable")

        val fileName = fromFile.name()

        require(fileName.lowercase().endsWith(".${fromType.name}")) {
            "\"$fileName\" must end with .${fromType.name}"
        }

        require(fromType != fileType) { "Source and destination file types are the same" }

        mutexFor(platformFile.uri).withLock {
            checkFile()

            platformFile.writeAppend { outputStream ->
                fromFile.read { inputStream ->
                    withContext(Dispatchers.IO) {
                        var readFirstLine = false
                        inputStream.bufferedReader().useLines { sequence ->
                            sequence.forEach { line ->
                                val cleanLine = if (!readFirstLine) {
                                    readFirstLine = true
                                    val normalized = line.removePrefix("\uFEFF")

                                    if (fromType == FileFormat.csv && normalized.startsWith(Entry::timeHuman.name))
                                        return@forEach

                                    normalized
                                } else {
                                    line
                                }

                                if (fromType == FileFormat.csv && fileType == FileFormat.jsonl) {
                                    val row = csvReader.readAll(cleanLine).firstOrNull() ?: return@forEach
                                    val entry = Entry.fromCsvRow(row)
                                    val convertedLine = entry.toJson() + "\n"

                                    outputStream.write(convertedLine.toByteArray())

                                } else if (fromType == FileFormat.jsonl && fileType == FileFormat.csv) {
                                    try {
                                        val entry = Entry.fromJson(cleanLine)
                                        val row = entry.toCsvRow()
                                        val convertedLine = csvWriter.writeAll(listOf(row))

                                        outputStream.write(convertedLine.toByteArray())
                                    } catch (e: SerializationException) {
                                        return@forEach
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun ensureCsvHeader() {
        if (fileType != FileFormat.csv || csvHeaderChecked) return

        var readCompleted = false
        var firstLine: String? = null
        platformFile.read { raw ->
            withContext(Dispatchers.IO) {
                readCompleted = true
                firstLine = raw.bufferedReader().readLine()
            }
        }
        if (!readCompleted) {
            throw FException("File is not readable")
        }
        if (firstLine == CSV_HEADER) {
            csvHeaderChecked = true
            return
        }

        var alreadyCurrent = false
        val replaced = platformFile.replaceAtomically { staged ->
            writeMigratedCsv(staged) { alreadyCurrent = true }
        }
        if (replaced || alreadyCurrent) {
            csvHeaderChecked = true
            return
        }

        val tmp = withContext(Dispatchers.IO) {
            File.createTempFile("scrobble_csv_migrate_", ".tmp", cacheDirProvider())
        }
        var copySucceeded = false
        try {
            if (!writeMigratedCsv(tmp) { alreadyCurrent = true }) {
                if (alreadyCurrent) {
                    csvHeaderChecked = true
                    copySucceeded = true
                }
                return
            }

            var wrote = false
            platformFile.overwrite { out ->
                withContext(Dispatchers.IO) {
                    wrote = true
                    tmp.inputStream().use { it.copyTo(out) }
                }
            }
            if (!wrote) {
                throw FException("File is not writable")
            }
            copySucceeded = true
            csvHeaderChecked = true
        } finally {
            if (copySucceeded) {
                tmp.delete()
            } else {
                Logger.w { "Preserving CSV migration backup at ${tmp.absolutePath} after write failure" }
            }
        }
    }

    private suspend fun writeMigratedCsv(
        destination: File,
        onAlreadyCurrent: () -> Unit,
    ): Boolean {
        var readCompleted = false
        var wrote = false
        platformFile.read { raw ->
            withContext(Dispatchers.IO) {
                readCompleted = true
                val reader = raw.bufferedReader()
                val firstLine = reader.readLine()
                if (firstLine == CSV_HEADER) {
                    onAlreadyCurrent()
                    return@withContext
                }
                val normalizedFirstLine = firstLine?.removePrefix("\uFEFF")

                destination.bufferedWriter().use { out ->
                    out.write(CSV_HEADER + "\n")
                    // first line was a data row, not a header: keep it
                    if (normalizedFirstLine != null && !normalizedFirstLine.startsWith(Entry::timeHuman.name)) {
                        out.write(normalizedFirstLine + "\n")
                    }
                    val buffer = CharArray(DEFAULT_BUFFER_SIZE)
                    var lastChar: Char? = null
                    while (true) {
                        val read = reader.read(buffer)
                        if (read == -1) break
                        if (read > 0) {
                            out.write(buffer, 0, read)
                            lastChar = buffer[read - 1]
                        }
                    }
                    if (lastChar != null && lastChar != '\n' && lastChar != '\r') {
                        out.write('\n'.code)
                    }
                }
                wrote = true
            }
        }
        if (!readCompleted) {
            throw FException("File is not readable")
        }
        return wrote
    }

    @Serializable
    private data class Entry(
        val timeHuman: String,
        val timeMs: Long,
        val event: ScrobbleEvent,
        val artist: String,
        val track: String,
        val album: String?,
        val albumArtist: String?,
        val durationMs: Long?,
        val mediaPlayerPackage: String? = null,
        val mediaPlayerName: String? = null,
        val mediaPlayerVersion: String? = null,
        val recordingMbid: String? = null,
        val releaseMbid: String? = null,
        val artistMbids: String? = null, // delimiter separated string
        val releaseGroupMbid: String? = null,
        val trackMbid: String? = null,
        val isrc: String? = null,
    ) {
        fun toJson() = Stuff.myJson.encodeToString(this)

        fun toCsvRow() = listOf(
            timeHuman,
            timeMs.toString(),
            artist,
            track,
            album.orEmpty(),
            albumArtist.orEmpty(),
            durationMs?.toString().orEmpty(),
            mediaPlayerPackage.orEmpty(),
            mediaPlayerName.orEmpty(),
            mediaPlayerVersion.orEmpty(),
            event.name,
            recordingMbid.orEmpty(),
            releaseMbid.orEmpty(),
            artistMbids.orEmpty(),
            releaseGroupMbid.orEmpty(),
            trackMbid.orEmpty(),
            isrc.orEmpty(),
        )

        companion object {
            fun fromJson(json: String) = Stuff.myJson.decodeFromString<Entry>(json)

            fun fromCsvRow(row: List<String>): Entry {
                if (row.size == 8 && row[7] in VALID_EVENT_NAMES) {
                    return Entry(
                        timeHuman = row[0],
                        timeMs = row[1].toLong(),
                        artist = row[2],
                        track = row[3],
                        album = row[4],
                        albumArtist = row[5],
                        durationMs = row[6].toLongOrNull(),
                        event = ScrobbleEvent.valueOf(row[7]),
                    )
                }
                return Entry(
                    timeHuman = row[0],
                    timeMs = row[1].toLong(),
                    artist = row[2],
                    track = row[3],
                    album = row[4],
                    albumArtist = row[5],
                    durationMs = row[6].toLongOrNull(),
                    mediaPlayerPackage = row.getOrNull(7),
                    mediaPlayerName = row.getOrNull(8),
                    mediaPlayerVersion = row.getOrNull(9),
                    event = ScrobbleEvent.valueOf(
                        row.getOrNull(10)?.ifEmpty { null } ?: ScrobbleEvent.scrobble.name
                    ),
                    recordingMbid = row.getOrNull(11),
                    releaseMbid = row.getOrNull(12),
                    artistMbids = row.getOrNull(13),
                    releaseGroupMbid = row.getOrNull(14),
                    trackMbid = row.getOrNull(15),
                    isrc = row.getOrNull(16),
                )
            }

            fun fromScrobbleData(scrobbleData: ScrobbleData, event: ScrobbleEvent) = Entry(
                timeHuman = PanoTimeFormatter.full(scrobbleData.timestamp),
                timeMs = scrobbleData.timestamp,
                artist = scrobbleData.artist,
                track = scrobbleData.track,
                album = scrobbleData.album,
                albumArtist = scrobbleData.albumArtist,
                durationMs = scrobbleData.duration,
                mediaPlayerPackage = scrobbleData.appId,
                mediaPlayerName = scrobbleData.appId?.let { PackageName(it).englishLabel },
                mediaPlayerVersion = scrobbleData.appId?.let { PackageName(it).version },
                recordingMbid = scrobbleData.extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_TRACKID],
                releaseMbid = scrobbleData.extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_ALBUMID],
                // is multi-value
                artistMbids = scrobbleData.extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_ARTISTID],
                releaseGroupMbid = scrobbleData.extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_RELEASEGROUPID],
                trackMbid = scrobbleData.extraTags[ListenBrainzMbidResolver.MUSICBRAINZ_RELEASETRACKID],
                isrc = scrobbleData.extraTags[ListenBrainzMbidResolver.ISRC],
                event = event
            )
        }
    }

    enum class FileFormat {
        csv, jsonl
    }

    class FException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    companion object {
        private const val MAX_SIZE = 1 * 1024 * 1024L // 1MB

        private val fileMutexes = ConcurrentHashMap<String, Mutex>()

        private fun mutexFor(uri: String): Mutex =
            fileMutexes.computeIfAbsent(uri) { Mutex() }

        private val VALID_EVENT_NAMES = ScrobbleEvent.entries.map { it.name }.toSet()

        internal val CSV_HEADER =
            "${Entry::timeHuman.name},${Entry::timeMs.name},${Entry::artist.name},${Entry::track.name},${Entry::album.name},${Entry::albumArtist.name},${Entry::durationMs.name},${Entry::mediaPlayerPackage.name},${Entry::mediaPlayerName.name},${Entry::mediaPlayerVersion.name},${Entry::event.name},${Entry::recordingMbid.name},${Entry::releaseMbid.name},${Entry::artistMbids.name},${Entry::releaseGroupMbid.name},${Entry::trackMbid.name},${Entry::isrc.name}"

        suspend fun authAndGetAccount(
            platformFile: PlatformFile,
            format: FileFormat,
        ): Result<UserAccountSerializable> {
            return kotlin.runCatching {
                val fileName = platformFile.name()

                require(fileName.lowercase().endsWith(".${format.name}")) {
                    "\"$fileName\" must end with .${format.name}"
                }

                platformFile.takePersistableUriPermission(readWrite = true)

                mutexFor(platformFile.uri).withLock {
                    // always trigger a write to create the file if it doesn't exist
                    if (platformFile.length() == 0L) {
                        platformFile.overwrite { outputStream ->
                            if (format == FileFormat.csv) {
                                withContext(Dispatchers.IO) {
                                    outputStream.bufferedWriter().use {
                                        it.write(CSV_HEADER + "\n")
                                    }
                                }
                            }
                        }
                    }
                }

                val account = UserAccountSerializable(
                    AccountType.FILE,
                    UserCached(
                        fileName,
                        platformFile.uri,
                        fileName,
                        "",
                        platformFile.lastModified().takeIf { it > 0 } ?: System.currentTimeMillis(),
                    ),
                    format.name,
                    platformFile.uri,
                )

                Scrobblables.add(account)

                account
            }
        }
    }

}
