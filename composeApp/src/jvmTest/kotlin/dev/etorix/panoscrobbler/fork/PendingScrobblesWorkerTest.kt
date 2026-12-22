package dev.etorix.panoscrobbler.fork

import com.sun.net.httpserver.HttpServer
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.Scrobblables
import dev.etorix.panoscrobbler.api.ScrobbleEvent
import dev.etorix.panoscrobbler.api.UserAccountSerializable
import dev.etorix.panoscrobbler.api.UserCached
import dev.etorix.panoscrobbler.api.lastfm.ScrobbleData
import dev.etorix.panoscrobbler.db.PanoDb
import dev.etorix.panoscrobbler.db.PendingScrobble
import dev.etorix.panoscrobbler.pref.MainPrefs
import dev.etorix.panoscrobbler.utils.DesktopStuff
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.work.CommonWorkerResult
import dev.etorix.panoscrobbler.work.PendingScrobblesWorker
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.system.exitProcess

class PendingScrobblesWorkerTest {
    @Test
    fun disabledServiceRetainsQueuedScrobblesAndAllowsLoves() {
        runIsolatedUiScenario("pending-scrobbles", PendingScrobblesWorkerScenario::class.java)
    }
}

/** Runs only in [PendingScrobblesWorkerTest]'s isolated child JVM. */
object PendingScrobblesWorkerScenario {
    @JvmStatic
    fun main(args: Array<String>) {
        try {
            runBlocking { runScenario(Path.of(args.single())) }
        } catch (error: Throwable) {
            error.printStackTrace()
            exitProcess(1)
        }
        exitProcess(0)
    }

    private suspend fun runScenario(data: Path) {
        DesktopStuff.parseCmdlineArgs(arrayOf("--data-dir", data.toString(), "--no-update-check"))
        assertEquals(data.toFile().canonicalFile, DesktopStuff.appDataRoot.canonicalFile)

        val output = Files.createFile(data.resolveSibling("submissions.jsonl"))
        val account = UserAccountSerializable(
            type = AccountType.FILE,
            user = UserCached("Local Test", "", "", "", 0),
            authKey = "jsonl",
            apiRoot = output.toUri().toString(),
            canScrobble = false,
        )
        PlatformStuff.mainPrefs.updateData {
            MainPrefs(
                scrobbleAccounts = listOf(account),
                currentAccountType = AccountType.FILE,
            )
        }
        awaitAccounts(setOf(account))

        val dao = PanoDb.db.getPendingScrobblesDao()
        val scrobble = ScrobbleData(
            artist = "Artist",
            track = "Queued Track",
            timestamp = System.currentTimeMillis() - 60_000,
            album = "Album",
            albumArtist = "Album Artist",
            duration = 180_000,
            appId = null,
            extraTags = mapOf("org.musicbrainz.MUSICBRAINZ_TRACKID" to "recording-one"),
        )
        val loved = scrobble.copy(track = "Loved Track")
        val queued = PendingScrobble(
            scrobbleData = scrobble,
            event = ScrobbleEvent.scrobble,
            services = setOf(AccountType.FILE),
            lastFailedTimestamp = 1_704_000_000_000,
            lastFailedReason = "Connection refused",
            canForceRetry = true,
        )
        dao.insertIgnore(queued)
        dao.insert(loved, ScrobbleEvent.love, listOf(AccountType.FILE), emptyList())
        val original = dao.allScrobblesForSubmission(10).single()
        assertEquals(queued.copy(_id = original._id), original)

        assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
        val retained = dao.allScrobblesForSubmission(10).single()
        assertEquals(original, retained)
        assertTrue(dao.allLovesForSubmission(10).isEmpty())
        assertEquals(listOf("love" to "Loved Track"), submissions(output))

        val enabled = account.copy(canScrobble = true)
        PlatformStuff.mainPrefs.updateData { it.copy(scrobbleAccounts = listOf(enabled)) }
        awaitAccounts(setOf(enabled))

        assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
        assertTrue(dao.allScrobblesForSubmission(10).isEmpty())
        assertEquals(
            listOf("love" to "Loved Track", "scrobble" to "Queued Track"),
            submissions(output),
        )

        val disabledRequests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            disabledRequests.incrementAndGet()
            exchange.requestBody.use { it.readBytes() }
            exchange.sendResponseHeaders(503, -1)
            exchange.close()
        }
        server.start()
        try {
            val disabled = UserAccountSerializable(
                type = AccountType.GNUFM,
                user = UserCached("Disabled Local Test", "", "", "", 0),
                authKey = "dummy-local-token",
                apiRoot = "http://127.0.0.1:${server.address.port}/",
                canScrobble = false,
            )
            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(enabled, disabled))
            }
            awaitAccounts(setOf(enabled, disabled))

            val mixed = queued.copy(
                scrobbleData = scrobble.copy(track = "Mixed Track"),
                services = setOf(AccountType.FILE, AccountType.GNUFM),
            )
            dao.insertIgnore(mixed)
            val mixedOriginal = dao.allScrobblesForSubmission(10).single()

            assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
            assertEquals(
                mixedOriginal.copy(services = setOf(AccountType.GNUFM)),
                dao.allScrobblesForSubmission(10).single(),
            )
            assertFalse(Scrobblables.all.single { it.userAccount.type == AccountType.GNUFM }.userAccount.canScrobble)
            assertEquals(0, disabledRequests.get())
            assertEquals(
                listOf(
                    "love" to "Loved Track",
                    "scrobble" to "Queued Track",
                    "scrobble" to "Mixed Track",
                ),
                submissions(output),
            )

            dao.insert(scrobble, ScrobbleEvent.scrobble, listOf(AccountType.FILE), emptyList())
            PlatformStuff.mainPrefs.updateData { it.copy(scrobbleAccounts = emptyList()) }
            awaitAccounts(emptySet())

            assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
            assertEquals(0, dao.count())
            assertEquals(3, submissions(output).size)
            assertEquals(0, disabledRequests.get())

            verifyCompletedServicePersistedBeforeCancellation(dao, output, enabled, scrobble)
            verifyMultiServiceFailureMetadataPreserved(dao, scrobble)
            verifyPleromaPerPlayPersistence(dao, scrobble)
            verifyPermanentTealErrorsDoNotBlockQueue(dao, output, enabled, scrobble)
        } finally {
            server.stop(0)
        }
    }

    private suspend fun verifyCompletedServicePersistedBeforeCancellation(
        dao: dev.etorix.panoscrobbler.db.PendingScrobblesDao,
        output: Path,
        fileAccount: UserAccountSerializable,
        scrobble: ScrobbleData,
    ) {
        val requestStarted = CompletableDeferred<Unit>()
        val releaseRequest = CountDownLatch(1)
        val failMode = AtomicReference("block")
        val lbServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        lbServer.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (failMode.get() == "block") {
                requestStarted.complete(Unit)
                releaseRequest.await(5, TimeUnit.SECONDS)
                val body = """{"code":502,"error":"Gateway timeout"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(502, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                val body = """{"status":"ok"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        lbServer.start()
        try {
            val lbAccount = UserAccountSerializable(
                type = AccountType.CUSTOM_LISTENBRAINZ,
                user = UserCached("LB Local Test", "", "", "", 0),
                authKey = "dummy-lb-token",
                apiRoot = "http://127.0.0.1:${lbServer.address.port}/",
                canScrobble = true,
            )
            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(fileAccount, lbAccount))
            }
            awaitAccounts(setOf(fileAccount, lbAccount))

            val beforeCount = submissions(output).size
            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = "Cancel Mid Batch Track"),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.FILE, AccountType.CUSTOM_LISTENBRAINZ),
                )
            )

            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                PendingScrobblesWorker {}.doWork()
            }
            withTimeout(5_000) { requestStarted.await() }
            job.cancelAndJoin()
            releaseRequest.countDown()

            val remaining = dao.allScrobblesForSubmission(10).single()
            assertEquals(setOf(AccountType.CUSTOM_LISTENBRAINZ), remaining.services)
            assertEquals(beforeCount + 1, submissions(output).size)

            failMode.set("ok")
            assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
            assertEquals(0, dao.count())
            assertEquals(beforeCount + 1, submissions(output).size)
        } finally {
            releaseRequest.countDown()
            lbServer.stop(0)
        }
    }

    private suspend fun verifyMultiServiceFailureMetadataPreserved(
        dao: dev.etorix.panoscrobbler.db.PendingScrobblesDao,
        scrobble: ScrobbleData,
    ) {
        val secondMode = AtomicReference("ok")
        val firstServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        firstServer.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """{"code":502,"error":"Upstream gateway failure"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(502, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        val secondServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        secondServer.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            if (secondMode.get() == "ok") {
                val body = """{"status":"ok"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                val body = """{"code":400,"error":"Invalid listen"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(400, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        firstServer.start()
        secondServer.start()
        try {
            val firstAccount = UserAccountSerializable(
                type = AccountType.CUSTOM_LISTENBRAINZ,
                user = UserCached("LB One", "", "", "", 0),
                authKey = "dummy-lb-1",
                apiRoot = "http://127.0.0.1:${firstServer.address.port}/",
                canScrobble = true,
            )
            val secondAccount = UserAccountSerializable(
                type = AccountType.CUSTOM_LISTENBRAINZ_2,
                user = UserCached("LB Two", "", "", "", 0),
                authKey = "dummy-lb-2",
                apiRoot = "http://127.0.0.1:${secondServer.address.port}/",
                canScrobble = true,
            )
            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(firstAccount, secondAccount))
            }
            awaitAccounts(setOf(firstAccount, secondAccount))

            // Service 1 fails with retryable 502; Service 2 succeeds and updates services only.
            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = "Partial Failure Preserve Track"),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.CUSTOM_LISTENBRAINZ, AccountType.CUSTOM_LISTENBRAINZ_2),
                    lastFailedTimestamp = 1_704_000_000_000L,
                    lastFailedReason = "Old stale error",
                    canForceRetry = false,
                )
            )
            assertEquals(CommonWorkerResult.Retry, PendingScrobblesWorker {}.doWork())
            val afterPartial = dao.allScrobblesForSubmission(10).single()
            assertEquals(setOf(AccountType.CUSTOM_LISTENBRAINZ), afterPartial.services)
            assertTrue(afterPartial.lastFailedTimestamp > 1_704_000_000_000L)
            assertNotEquals("Old stale error", afterPartial.lastFailedReason)
            assertTrue(afterPartial.canForceRetry)
            dao.nuke()

            // Service 1 fails with retryable 502; Service 2 fails with non-retryable 400.
            secondMode.set("400")
            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = "Mixed Retryable Failure Track"),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.CUSTOM_LISTENBRAINZ, AccountType.CUSTOM_LISTENBRAINZ_2),
                    canForceRetry = false,
                )
            )
            assertEquals(CommonWorkerResult.Retry, PendingScrobblesWorker {}.doWork())
            val afterMixed = dao.allScrobblesForSubmission(10).single()
            assertEquals(
                setOf(AccountType.CUSTOM_LISTENBRAINZ, AccountType.CUSTOM_LISTENBRAINZ_2),
                afterMixed.services,
            )
            assertTrue(afterMixed.canForceRetry)
            dao.nuke()
        } finally {
            firstServer.stop(0)
            secondServer.stop(0)
        }
    }

    private suspend fun verifyPleromaPerPlayPersistence(
        dao: dev.etorix.panoscrobbler.db.PendingScrobblesDao,
        scrobble: ScrobbleData,
    ) {
        val requests = AtomicInteger()
        val failSecond = AtomicReference(true)
        val pleromaServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        pleromaServer.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val count = requests.incrementAndGet()
            if (count == 2 && failSecond.get()) {
                val body = """{"error":"Temporary failure"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(500, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            } else {
                val body = """{"id":"ok-$count"}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            exchange.close()
        }
        pleromaServer.start()
        try {
            val pleromaAccount = UserAccountSerializable(
                type = AccountType.PLEROMA,
                user = UserCached("Pleroma Local Test", "", "", "", 0),
                authKey = "dummy-pleroma-token",
                apiRoot = "http://127.0.0.1:${pleromaServer.address.port}/",
                canScrobble = true,
            )
            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(pleromaAccount))
            }
            awaitAccounts(setOf(pleromaAccount))

            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = "Pleroma First", timestamp = scrobble.timestamp - 10_000),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.PLEROMA),
                )
            )
            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = "Pleroma Second", timestamp = scrobble.timestamp - 5_000),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.PLEROMA),
                )
            )

            assertEquals(CommonWorkerResult.Retry, PendingScrobblesWorker {}.doWork())
            val remaining = dao.allScrobblesForSubmission(10)
            assertEquals(1, remaining.size)
            assertEquals("Pleroma Second", remaining.single().scrobbleData.track)

            failSecond.set(false)
            assertEquals(CommonWorkerResult.Success, PendingScrobblesWorker {}.doWork())
            assertEquals(0, dao.count())
            assertEquals(3, requests.get())
        } finally {
            pleromaServer.stop(0)
        }
    }

    private suspend fun verifyPermanentTealErrorsDoNotBlockQueue(
        dao: dev.etorix.panoscrobbler.db.PendingScrobblesDao,
        output: Path,
        fileAccount: UserAccountSerializable,
        scrobble: ScrobbleData,
    ) {
        val failingServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        failingServer.createContext("/") { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val body = """{"code":502,"error":"Gateway failure"}""".toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(502, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            exchange.close()
        }
        failingServer.start()
        try {
            val tealAccount = UserAccountSerializable(
                type = AccountType.TEALFM,
                user = UserCached("teal.test", "", "", "", 0),
                authKey = """{"did":"did:plc:test","handle":"teal.test","pds":"https://pds.example","accessJwt":"a","refreshJwt":"r","id":"session-1"}""",
                apiRoot = "https://pds.example",
                canScrobble = true,
            )
            val lbAccount = UserAccountSerializable(
                type = AccountType.CUSTOM_LISTENBRAINZ,
                user = UserCached("LB Local Test", "", "", "", 0),
                authKey = "dummy-lb-token",
                apiRoot = "http://127.0.0.1:${failingServer.address.port}/",
                canScrobble = true,
            )
            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(fileAccount, tealAccount))
            }
            awaitAccounts(setOf(fileAccount, tealAccount))

            val oversizedTrack = "X".repeat(300)
            val beforeFileRows = submissions(output).size
            dev.etorix.panoscrobbler.api.ScrobbleEverywhere.scrobble(
                scrobble.copy(track = oversizedTrack)
            )
            assertEquals(beforeFileRows + 1, submissions(output).size)
            assertEquals(0, dao.count())

            PlatformStuff.mainPrefs.updateData {
                it.copy(scrobbleAccounts = listOf(tealAccount, lbAccount))
            }
            awaitAccounts(setOf(tealAccount, lbAccount))

            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = oversizedTrack, timestamp = scrobble.timestamp - 20_000),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.TEALFM),
                )
            )
            dao.insertIgnore(
                PendingScrobble(
                    scrobbleData = scrobble.copy(track = oversizedTrack, timestamp = scrobble.timestamp - 10_000),
                    event = ScrobbleEvent.scrobble,
                    services = setOf(AccountType.TEALFM, AccountType.CUSTOM_LISTENBRAINZ),
                )
            )

            assertEquals(CommonWorkerResult.Retry, PendingScrobblesWorker {}.doWork())
            val remaining = dao.allScrobblesForSubmission(10)
            assertEquals(1, remaining.size)
            assertEquals(setOf(AccountType.CUSTOM_LISTENBRAINZ), remaining.single().services)
            assertTrue(remaining.single().canForceRetry)
            dao.nuke()
        } finally {
            failingServer.stop(0)
        }
    }

    private suspend fun awaitAccounts(expected: Set<UserAccountSerializable>) {
        PlatformStuff.mainPrefs.data.first()
        withTimeout(5_000) {
            while (Scrobblables.all.map { it.userAccount }.toSet() != expected) {
                delay(20)
            }
        }
    }

    private fun submissions(path: Path): List<Pair<String, String>> {
        return Files.readAllLines(path).map { line ->
            val row: JsonObject = Json.parseToJsonElement(line).jsonObject
            row.getValue("event").jsonPrimitive.content to row.getValue("track").jsonPrimitive.content
        }
    }
}
