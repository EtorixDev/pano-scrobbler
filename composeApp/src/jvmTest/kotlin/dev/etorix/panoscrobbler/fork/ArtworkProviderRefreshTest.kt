package dev.etorix.panoscrobbler.fork

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.intercept.Interceptor
import coil3.memory.MemoryCache
import coil3.request.ErrorResult
import coil3.request.SuccessResult
import dev.etorix.panoscrobbler.api.AccountType
import dev.etorix.panoscrobbler.api.MetadataLookupEntity
import dev.etorix.panoscrobbler.api.lastfm.Artist
import dev.etorix.panoscrobbler.imageloader.MusicEntryImageReq
import dev.etorix.panoscrobbler.imageloader.MusicEntryReqKeyer
import dev.etorix.panoscrobbler.themes.AppTheme
import dev.etorix.panoscrobbler.ui.MusicEntryGridItem
import dev.etorix.panoscrobbler.ui.MusicEntryListItem
import dev.etorix.panoscrobbler.utils.DesktopStuff
import dev.etorix.panoscrobbler.utils.PlatformStuff
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ArtworkProviderRefreshTest {
    @Test
    fun genKeySeparatesArtworkProviders() {
        val artist = Artist("Radiohead")
        val noneKey = MusicEntryReqKeyer.genKey(
            MusicEntryImageReq(artist, AccountType.LASTFM, altMetadataSource = null)
        )
        val deezerKey = MusicEntryReqKeyer.genKey(
            MusicEntryImageReq(
                artist,
                AccountType.LASTFM,
                altMetadataSource = MetadataLookupEntity.Source.deezer,
            )
        )
        val spotifyKey = MusicEntryReqKeyer.genKey(
            MusicEntryImageReq(
                artist,
                AccountType.LASTFM,
                altMetadataSource = MetadataLookupEntity.Source.spotify,
            )
        )

        assertNotEquals(noneKey, deezerKey)
        assertNotEquals(deezerKey, spotifyKey)
        assertNotEquals(noneKey, spotifyKey)
    }

    @Test
    fun choosingArtworkProviderRestartsVisibleMusicEntryTiles() {
        runIsolatedUiScenario("artwork-provider", ArtworkProviderRefreshScenario::class.java)
    }
}

/** Runs only in [ArtworkProviderRefreshTest]'s isolated child process. */
object ArtworkProviderRefreshScenario {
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

    @OptIn(ExperimentalTestApi::class)
    private suspend fun runScenario(data: Path) {
        Locale.setDefault(Locale.US)
        Files.createDirectories(data)
        DesktopStuff.parseCmdlineArgs(arrayOf("--data-dir", data.toString(), "--no-update-check"))
        PlatformStuff.mainPrefs.updateData {
            it.copy(
                currentAccountType = AccountType.LASTFM,
                altMetadataSource = null,
                altMetadataLearnt = false,
                autoUpdates = false,
            )
        }

        val recorded = CopyOnWriteArrayList<MusicEntryImageReq>()
        SingletonImageLoader.setUnsafe { context ->
            ImageLoader.Builder(context)
                .components {
                    add(MusicEntryReqKeyer())
                    add(Interceptor { chain ->
                        val req = chain.request.data as? MusicEntryImageReq
                        if (req != null) {
                            recorded += req
                            if (req.altMetadataSource == MetadataLookupEntity.Source.deezer) {
                                SuccessResult(
                                    image = ColorImage(color = 0xFF336699.toInt(), width = 1, height = 1),
                                    request = chain.request,
                                    dataSource = DataSource.MEMORY,
                                    memoryCacheKey = MemoryCache.Key("deezer:${req.musicEntry.name}"),
                                )
                            } else {
                                ErrorResult(
                                    image = null,
                                    request = chain.request,
                                    throwable = IllegalStateException("no artwork source"),
                                )
                            }
                        } else {
                            chain.proceed()
                        }
                    })
                }
                .build()
        }

        val gridArtist = Artist("Grid Artist")
        val listArtist = Artist("List Artist")

        runComposeUiTest {
            setContent {
                AppTheme {
                    Column(modifier = Modifier.width(240.dp)) {
                        MusicEntryGridItem(
                            entry = gridArtist,
                            showArtist = true,
                            index = 0,
                            stonksDelta = null,
                            onClick = {},
                        )
                        MusicEntryListItem(
                            entry = listArtist,
                            onEntryClick = {},
                        )
                    }
                }
            }

            waitUntil("Initial placeholder requests dispatched", 10_000) {
                recorded.any { it.musicEntry == gridArtist && it.altMetadataSource == null } &&
                    recorded.any { it.musicEntry == listArtist && it.altMetadataSource == null }
            }

            PlatformStuff.mainPrefs.updateData {
                it.copy(
                    altMetadataSource = MetadataLookupEntity.Source.deezer.name,
                    altMetadataLearnt = true,
                )
            }

            waitUntil("Deezer requests dispatched for visible tiles", 10_000) {
                recorded.any {
                    it.musicEntry == gridArtist &&
                        it.altMetadataSource == MetadataLookupEntity.Source.deezer
                } && recorded.any {
                    it.musicEntry == listArtist &&
                        it.altMetadataSource == MetadataLookupEntity.Source.deezer
                }
            }

            val afterDeezerCount = recorded.size
            PlatformStuff.mainPrefs.updateData {
                it.copy(altMetadataSource = null)
            }

            waitUntil("Disabling provider restarts visible tiles", 10_000) {
                val tail = recorded.drop(afterDeezerCount)
                tail.any { it.musicEntry == gridArtist && it.altMetadataSource == null } &&
                    tail.any { it.musicEntry == listArtist && it.altMetadataSource == null }
            }

            val gridSources = recorded
                .filter { it.musicEntry == gridArtist }
                .map { it.altMetadataSource }
            assertEquals(
                listOf(null, MetadataLookupEntity.Source.deezer, null),
                gridSources,
            )
            val listSources = recorded
                .filter { it.musicEntry == listArtist }
                .map { it.altMetadataSource }
            assertEquals(
                listOf(null, MetadataLookupEntity.Source.deezer, null),
                listSources,
            )
        }
    }
}
