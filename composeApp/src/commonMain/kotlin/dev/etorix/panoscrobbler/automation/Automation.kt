package dev.etorix.panoscrobbler.automation

import dev.etorix.panoscrobbler.media.PlayingTrackNotifyEvent
import dev.etorix.panoscrobbler.media.notifyPlayingTrackEvent
import dev.etorix.panoscrobbler.utils.PlatformStuff
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking

object Automation {
    const val ENABLE = "scrobbler-on"
    const val DISABLE = "scrobbler-off"
    const val LOVE = "love"
    const val UNLOVE = "unlove"
    const val CANCEL = "cancel"
    const val ALLOWLIST = "allowlist"
    const val BLOCKLIST = "blocklist"

    const val DESKTOP_FOCUS_EXISTING = "focus-existing"
    const val DESKTOP_QUIT = "quit"
    const val ANDROID_NOW_PLAYING = "now-playing"
    const val ANDROID_REQUEST_REBIND = "request-rebind"

    const val PREFIX = "dev.etorix.panoscrobbler.automation"

    fun executeAction(
        command: String,
        arg: String?,
        callingPackage: String?
    ): Boolean {
        val mainPrefs = PlatformStuff.mainPrefs

        if (!PlatformStuff.isDesktop && callingPackage !in runBlocking {
                mainPrefs.data.map { it.allowedAutomationPackages }.first()
            }) {
            return false
        }

        when (command) {
            ENABLE, DISABLE -> {
                runBlocking {
                    mainPrefs.updateData { it.copy(scrobblerEnabled = (command == ENABLE)) }
                }
            }

            LOVE, UNLOVE -> {
                val event = PlayingTrackNotifyEvent.CurrentTrackLovedUnloved(command == LOVE)

                notifyPlayingTrackEvent(event)
            }

            CANCEL -> {
                val event = PlayingTrackNotifyEvent.TrackCancelled(
                    hash = null,
                    showUnscrobbledNotification = false,
                )

                notifyPlayingTrackEvent(event)
            }

            ALLOWLIST, BLOCKLIST -> {
                if (arg != null) {
                    val appIdOrName = arg
                    val allow = (command == ALLOWLIST)
                    runBlocking {
                        mainPrefs.updateData {
                            val appId = if (PlatformStuff.isDesktop) {
                                if (appIdOrName in it.seenApps)
                                    appIdOrName
                                else
                                    it.seenApps.entries.firstOrNull { [_, name] ->
                                        name.equals(appIdOrName, ignoreCase = true)
                                    }?.key ?: appIdOrName
                            } else {
                                appIdOrName
                            }

                            it.allowOrBlockAppCopied(appId, allow)
                        }
                    }
                } else {
                    return false
                }
            }

            else -> {
                return false
            }
        }

        return true
    }
}