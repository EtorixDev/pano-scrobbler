package dev.etorix.panoscrobbler.work

import co.touchlab.kermit.Logger
import dev.etorix.panoscrobbler.api.github.GithubReleases
import dev.etorix.panoscrobbler.updates.AutoUpdater
import dev.etorix.panoscrobbler.updates.UpdateAction
import dev.etorix.panoscrobbler.utils.DesktopStuff
import dev.etorix.panoscrobbler.utils.PlatformStuff
import dev.etorix.panoscrobbler.utils.VariantStuff
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.hours

actual object UpdaterWork : CommonWorkImpl(UpdaterWorker.NAME) {

    actual fun schedule(force: Boolean) {
        if (PlatformStuff.noUpdateCheck || VariantStuff.githubApiUrl == null) return

        if (force)
            DesktopWorkManager.cancelWork(uniqueName)

        DesktopWorkManager.scheduleWork(
            uniqueName,
            if (force)
                0
            else
                12.hours.inWholeMilliseconds,
            { UpdaterWorker(it) },
        )
    }

    actual suspend fun doAfterUpdateCheck(releases: GithubReleases): UpdateAction? {
        val updateFile = AutoUpdater.update(releases) ?: return null

        val path = updateFile.absolutePath

        return UpdateAction(
            urlOrFilePath = path,
            version = releases.versionName,
            changelog = releases.body,
            action = {
                try {
                    if (DesktopStuff.IS_WINDOWS) {
                        // there doesn't seem to be a way to pass arguments to the installer when launching with explorer.exe
                        ProcessBuilder("explorer.exe", path)
                            .start()
                    } else if (DesktopStuff.IS_LINUX) {
                        val appDir = System.getenv("APPDIR")
                        val relauncher = "$appDir/usr/libexec/pano-scrobbler-etd/relaunch.sh"
                        ProcessBuilder(relauncher, path)
                            .inheritIO()
                            .start()
                    }
                } catch (e: Exception) {
                    Logger.e(e) { "Failed to relaunch after update" }
                }

                exitProcess(0)
            }
        )
    }
}