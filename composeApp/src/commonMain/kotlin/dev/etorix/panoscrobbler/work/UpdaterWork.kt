package dev.etorix.panoscrobbler.work

import dev.etorix.panoscrobbler.api.github.GithubReleases
import dev.etorix.panoscrobbler.updates.UpdateAction

expect object UpdaterWork : CommonWork {
    fun schedule(force: Boolean)
    suspend fun doAfterUpdateCheck(releases: GithubReleases): UpdateAction?
}