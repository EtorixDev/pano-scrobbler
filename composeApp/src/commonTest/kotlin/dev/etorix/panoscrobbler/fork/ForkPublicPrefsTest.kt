package dev.etorix.panoscrobbler.fork

import dev.etorix.panoscrobbler.BuildKonfig
import dev.etorix.panoscrobbler.api.MetadataLookupEntity
import dev.etorix.panoscrobbler.discordrpc.CoverUploader
import dev.etorix.panoscrobbler.pref.MainPrefs
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForkPublicPrefsTest {
    @Test
    fun publicExportAndImportPreserveNondefaultForkControls() {
        val source = MainPrefs(
            useTrackProgress = true,
            syncEditsAcrossServices = false,
            preventDuplicateAmbientScrobbles = true,
            linkHeartButtonToRating = true,
            discordRpc = MainPrefs.DiscordRpcSettings(
                enabled = true,
                detailsUrl = false,
                line1Format = "Now: \$artist",
            ),
        )

        val exported = Json.encodeToString(source.toPublicPrefs())
        val publicPrefs = Json.decodeFromString<MainPrefs.Public>(exported)
        val restored = MainPrefs().updateFromPublicPrefs(publicPrefs)

        assertTrue(restored.useTrackProgressP)
        assertFalse(restored.syncEditsAcrossServices)
        assertTrue(restored.preventDuplicateAmbientScrobbles)
        assertTrue(restored.linkHeartButtonToRating)
        assertEquals(source.discordRpc, restored.discordRpc)
    }

    @Test
    fun publicExportStripsZiplineTokenAndImportPreservesOnlyForSameUrl() {
        val local = MainPrefs(
            discordRpc = MainPrefs.DiscordRpcSettings(
                enabled = true,
                uploadApiUrl = "https://zipline.example/api/upload",
                uploadApiToken = "super-secret-zipline-token",
            )
        )

        val exported = Json.encodeToString(local.toPublicPrefs())
        assertFalse("super-secret-zipline-token" in exported)

        val sameUrlRestored = local.updateFromPublicPrefs(Json.decodeFromString(exported))
        assertEquals("super-secret-zipline-token", sameUrlRestored.discordRpc.uploadApiToken)

        val differentUrlExport = local.toPublicPrefs().copy(
            discordRpc = local.toPublicPrefs().discordRpc.copy(
                uploadApiUrl = "https://other.example/api/upload",
            )
        )
        val differentUrlRestored = local.updateFromPublicPrefs(differentUrlExport)
        assertEquals("", differentUrlRestored.discordRpc.uploadApiToken)

        assertTrue(CoverUploader.isValidUploadUrl("https://zipline.example/api/upload"))
        assertFalse(CoverUploader.isValidUploadUrl("http://zipline.example/api/upload"))
    }

    @Test
    fun legacyDiscordArtOptOutAndExplicitEmptySourcesArePreserved() {
        val legacyOptOut = Json.decodeFromString<MainPrefs>(
            """{"discordRpc":{"enabled":true,"albumArtFromNowPlaying":false}}"""
        )
        assertFalse(MainPrefs.DiscordRpcSettings.AlbumArtSources.LastfmNowPlaying in legacyOptOut.discordRpc.albumArtSourcesP)
        val migrated = legacyOptOut.copy(discordRpc = legacyOptOut.discordRpc.normalized())
        assertFalse(MainPrefs.DiscordRpcSettings.AlbumArtSources.LastfmNowPlaying in migrated.discordRpc.albumArtSourcesP)

        val explicitEmpty = Json.decodeFromString<MainPrefs>(
            """{"discordRpc":{"enabled":true,"albumArtSources":[]}}"""
        )
        assertEquals(emptySet(), explicitEmpty.discordRpc.albumArtSourcesP)

        val legacySpotifyImport = Json.decodeFromString<MainPrefs.Public>("""{"spotifyApi":true}""")
        val restoredSpotify = MainPrefs().updateFromPublicPrefs(legacySpotifyImport)
        assertEquals(
            MetadataLookupEntity.Source.spotify.takeIf { BuildKonfig.SPOTIFY_API_AVAILABLE },
            restoredSpotify.altMetadataSourceP,
        )
    }

    @Test
    fun legacyPublicExportUsesDefaultsForMissingForkControls() {
        val legacy = Json.decodeFromString<MainPrefs.Public>("""{"scrobblerEnabled":false}""")
        val restored = MainPrefs().updateFromPublicPrefs(legacy)

        assertFalse(restored.scrobblerEnabled)
        assertFalse(restored.useTrackProgressP)
        assertTrue(restored.syncEditsAcrossServices)
        assertFalse(restored.preventDuplicateAmbientScrobbles)
        assertFalse(restored.linkHeartButtonToRating)
        assertFalse(restored.discordRpc.enabled)
    }
}
