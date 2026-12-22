package dev.etorix.panoscrobbler.pref

import androidx.datastore.core.DataMigration
import dev.etorix.panoscrobbler.BuildKonfig
import dev.etorix.panoscrobbler.api.MetadataLookupEntity


class MainPrefsMigration6 : DataMigration<MainPrefs> {
    private val version = 7

    override suspend fun shouldMigrate(currentData: MainPrefs) =
        currentData.version < version

    override suspend fun migrate(currentData: MainPrefs): MainPrefs {
        val migrated = if (currentData.changelogSeenHashcode == null) // first install
            currentData.copy(
                discordRpc = currentData.discordRpc.normalized(),
                version = version,
            )
        // keep altMetadataSource = spotifyApi and legacy Discord art opt-out for existing installations
        else
            currentData.copy(
                altMetadataSource = MetadataLookupEntity.Source.spotify.name.takeIf {
                    currentData.spotifyApi && BuildKonfig.SPOTIFY_API_AVAILABLE
                },
                discordRpc = currentData.discordRpc.normalized(),
                version = version,
            )

        return migrated.constrainedForBuild()
    }

    override suspend fun cleanUp() {

    }
}