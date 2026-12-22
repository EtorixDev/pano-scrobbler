package dev.etorix.panoscrobbler.fork

import com.jsoizo.kotlincsv.csvReader
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.UserAccountSerializable
import dev.etorix.panoscrobbler.api.UserCached
import dev.etorix.panoscrobbler.api.file.FileScrobblable
import dev.etorix.panoscrobbler.api.lastfm.ScrobbleData
import dev.etorix.panoscrobbler.api.listenbrainz.ListenBrainzMbidResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FileScrobblableTest {

    private fun accountFor(file: File) = UserAccountSerializable(
        type = AccountType.FILE,
        user = UserCached(
            name = file.name,
            url = file.toURI().toString(),
            realname = file.name,
            country = "",
            registeredTime = 0L,
        ),
        authKey = FileScrobblable.FileFormat.csv.name,
        apiRoot = file.toURI().toString(),
    )

    @Test
    fun legacyCsvHeaderMigrationPreservesExistingRowsAndSerializesConcurrentWrites() = runBlocking {
        val tempDir = Files.createTempDirectory("pano-file-scrobblable-test-").toFile()
        try {
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            val csvFile = File(tempDir, "scrobbles.csv")
            csvFile.writeText(
                "timeHuman,timeMs,artist,track,album,albumArtist,durationMs,mediaPlayerPackage,mediaPlayerName,mediaPlayerVersion,event\n" +
                    "2026-01-01 00:00:00,1767225600000,Legacy Artist,Legacy Track,Legacy Album,Legacy Artist,180000,,,,scrobble\n"
            )

            val writers = List(4) { FileScrobblable(accountFor(csvFile)) { cacheDir } }
            val results = writers.mapIndexed { idx, writer ->
                async(Dispatchers.IO) {
                    writer.scrobble(
                        ScrobbleData(
                            artist = "Artist $idx",
                            track = "Track $idx",
                            album = "Album $idx",
                            timestamp = 1767225601000L + idx * 1000L,
                            albumArtist = "Artist $idx",
                            duration = 200_000L,
                            appId = null,
                            extraTags = mapOf(ListenBrainzMbidResolver.MUSICBRAINZ_TRACKID to "mbid-$idx"),
                        )
                    )
                }
            }.awaitAll()

            assertTrue(results.all { it.isSuccess })

            val lines = csvFile.readLines()
            assertEquals(FileScrobblable.CSV_HEADER, lines.first())
            assertEquals(6, lines.size) // header + 1 legacy row + 4 concurrent rows

            val recents = writers.first().getRecents(1, "scrobbles.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(5, recents.entries.size)
            assertTrue(recents.entries.any { it.artist.name == "Legacy Artist" && it.name == "Legacy Track" })
            for (idx in 0 until 4) {
                assertTrue(lines.any { "Artist $idx" in it && "Track $idx" in it && "mbid-$idx" in it })
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun headerlessCsvRetainsFirstDataRowAndFeedbackUsesActionTimestamp() = runBlocking {
        val tempDir = Files.createTempDirectory("pano-file-scrobblable-headerless-").toFile()
        try {
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            val csvFile = File(tempDir, "headerless.csv")
            csvFile.writeText(
                "2026-01-01 00:00:00,1767225600000,First Artist,First Track,First Album,First Artist,180000,,,,scrobble\n"
            )

            val scrobblable = FileScrobblable(accountFor(csvFile)) { cacheDir }
            val play = ScrobbleData(
                artist = "Second Artist",
                track = "Second Track",
                album = "Second Album",
                timestamp = 1767225605000L,
                albumArtist = "Second Artist",
                duration = 120_000L,
                appId = null,
                extraTags = mapOf(ListenBrainzMbidResolver.MUSICBRAINZ_TRACKID to "feedback-mbid"),
            )
            assertTrue(scrobblable.scrobble(play).isSuccess)
            val beforeLove = System.currentTimeMillis()
            assertTrue(scrobblable.loveOrUnlove(play, love = true).isSuccess)

            val lines = csvFile.readLines()
            assertEquals(FileScrobblable.CSV_HEADER, lines[0])
            assertEquals(4, lines.size)
            val loveRow = csvReader().readAll(lines.last()).single()
            assertEquals("love", loveRow[10])
            assertEquals("feedback-mbid", loveRow[11])
            assertTrue(loveRow[1].toLong() >= beforeLove)
            assertTrue(loveRow[1].toLong() != play.timestamp)

            val recents = scrobblable.getRecents(1, "headerless.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(3, recents.entries.size)
            assertTrue(recents.entries.any { it.name == "First Track" })
            assertTrue(recents.entries.any { it.name == "Second Track" && it.userloved != true })
            assertTrue(recents.entries.any { it.name == "Second Track" && it.userloved == true })
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun atomicReplacePreservesSymlinkAndPosixPermissionsAndFallbackMigratesInReadOnlyDir() = runBlocking {
        val tempDir = Files.createTempDirectory("pano-file-scrobblable-posix-").toFile()
        try {
            val cacheDir = File(tempDir, "cache").apply { mkdirs() }
            val targetDir = File(tempDir, "target").apply { mkdirs() }
            val realCsv = File(targetDir, "v1.csv")
            realCsv.writeText(
                "timeHuman,timeMs,artist,track,album,albumArtist,durationMs,event\n" +
                    "2024-03-10 20:00:00,1710100800000,Old Artist,Loved Track,Old Album,Old Artist,180000,love\n"
            )
            val privatePerms = PosixFilePermissions.fromString("rw-------")
            Files.setPosixFilePermissions(realCsv.toPath(), privatePerms)

            val symlinkPath = File(tempDir, "link.csv").toPath()
            Files.createSymbolicLink(symlinkPath, realCsv.toPath())

            val play = ScrobbleData(
                artist = "New Artist",
                track = "New Track",
                album = "New Album",
                timestamp = 1767225605000L,
                albumArtist = "New Artist",
                duration = 200_000L,
                appId = null,
            )
            val scrobblable = FileScrobblable(accountFor(symlinkPath.toFile())) { cacheDir }
            assertTrue(scrobblable.scrobble(play).isSuccess)

            assertTrue(Files.isSymbolicLink(symlinkPath))
            assertEquals(privatePerms, Files.getPosixFilePermissions(realCsv.toPath()))
            val recents = scrobblable.getRecents(1, "link.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(2, recents.entries.size)
            assertEquals(true, recents.entries.single { it.name == "Loved Track" }.userloved)

            // Fallback path when atomic replacement cannot stage a temp file in a read-only dir.
            val roDir = File(tempDir, "ro").apply { mkdirs() }
            val roCsv = File(roDir, "fallback.csv")
            roCsv.writeText(
                "timeHuman,timeMs,artist,track,album,albumArtist,durationMs,mediaPlayerPackage,mediaPlayerName,mediaPlayerVersion,event\n" +
                    "2026-01-01 00:00:00,1767225600000,RO Artist,RO Track,RO Album,RO Artist,180000,,,,scrobble\n"
            )
            try {
                assertTrue(roDir.setWritable(false))
                val roScrobblable = FileScrobblable(accountFor(roCsv)) { cacheDir }
                assertTrue(roScrobblable.scrobble(play).isSuccess)
                val roLines = roCsv.readLines()
                assertEquals(FileScrobblable.CSV_HEADER, roLines[0])
                assertEquals(3, roLines.size)
            } finally {
                roDir.setWritable(true)
            }
            // Legacy CSV without trailing newline and BOM-prefixed header remain readable after migration.
            val noNewlineCsv = File(tempDir, "no-newline.csv")
            noNewlineCsv.writeText(
                "timeHuman,timeMs,artist,track,album,albumArtist,durationMs,mediaPlayerPackage,mediaPlayerName,mediaPlayerVersion,event\n" +
                    "2026-01-01 00:00:00,1767225600000,Legacy Artist,Legacy Track,Legacy Album,Legacy Artist,180000,,,,scrobble"
            )
            val noNewlineScrobblable = FileScrobblable(accountFor(noNewlineCsv)) { cacheDir }
            assertTrue(noNewlineScrobblable.scrobble(play).isSuccess)
            val noNewlineRecents = noNewlineScrobblable.getRecents(1, "no-newline.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(2, noNewlineRecents.entries.size)

            val bomCsv = File(tempDir, "bom.csv")
            bomCsv.writeText(
                "\uFEFFtimeHuman,timeMs,artist,track,album,albumArtist,durationMs,mediaPlayerPackage,mediaPlayerName,mediaPlayerVersion,event\n" +
                    "2026-01-01 00:00:00,1767225600000,BOM Artist,BOM Track,BOM Album,BOM Artist,180000,,,,scrobble\n"
            )
            val bomScrobblable = FileScrobblable(accountFor(bomCsv)) { cacheDir }
            val bomRecentsBefore = bomScrobblable.getRecents(1, "bom.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(1, bomRecentsBefore.entries.size)
            assertEquals("BOM Track", bomRecentsBefore.entries.single().name)
            assertTrue(bomScrobblable.scrobble(play).isSuccess)
            val bomRecents = bomScrobblable.getRecents(1, "bom.csv", false, 0, 0, false, 50).getOrThrow()
            assertEquals(2, bomRecents.entries.size)
            assertTrue(bomRecents.entries.any { it.name == "BOM Track" })
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
