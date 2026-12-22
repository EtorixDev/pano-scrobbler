# Privacy Policy

#### Last updated

2026, December 2 UTC

### Introduction

This fork, Pano Scrobbler ETD, is maintained by EtorixDev and is based on the original app by
kawaiiDango. It is a Free and Open Source app licensed under GPLv3 or later, provided at no cost
and intended for use as is, without any warranty or fitness for a particular purpose. One may
freely obtain its complete source code at:
[EtorixDev/pano-scrobbler](https://github.com/EtorixDev/pano-scrobbler)

If you choose to use this fork, then you agree to the collection and use of information in relation
to this policy. I will not use or share your information with anyone except as described in this
Privacy Policy.

### Personal Information Collected

User-identifiable information such as usernames, session keys, and API tokens is stored locally on
your device and used to log in to music tracking services you choose, such as Last.fm, Libre.fm,
ListenBrainz, Teal.fm, and decentralized or self-hosted instances. Pano Scrobbler ETD is not
affiliated with any of these websites or services.

### Non-Personal Information Collected

- The app sends non-personal information such as titles of music playing on the device and other
  music metadata, to the previously mentioned music tracking services of your choice, for its core
  functionality.
- To fetch missing metadata of artists, albums, or tracks, the name of the artist, album, or track
  is sent to Spotify or Deezer, based on your choice. This functionality is disabled by default.
- To fetch the missing albums while scrobbling Deezer on Windows, the app uses the Deezer API.
- If you have opted in for Discord Rich Presence functionality (disabled by default), the metadata
  of the music playing is sent to the native Discord app (if installed) via inter-process
  communication to show a "Rich Presence" on your profile. You can customize, omit, or reformat the
  data used for Rich Presence. No Discord user data is queried or processed for this. If you
  optionally enable Zipline cover uploads and configure your own Zipline HTTPS endpoint and API
  token, encoded album cover images are uploaded to that instance with a requested 1-hour expiry
  (`x-zipline-deletes-at: 1h`) so Discord can display the artwork. More details at
  https://docs.discord.com/developers/platform/rich-presence
- If update checks are enabled for this fork, the app requests release metadata from GitHub for the
  `EtorixDev/pano-scrobbler` repository.

### Third Party Services

The app uses third party services for optional features and core scrobbling functionality. Those
services may already have information used to identify you according to their own policies.

Link to privacy policies of third party service providers used by the app

- [Last.fm](https://www.last.fm/legal/privacy)
- [Libre.fm](https://libre.fm/privacy)
- [ListenBrainz](https://metabrainz.org/privacy)
- [Spotify](https://www.spotify.com/legal/privacy-policy)
- [Deezer](https://www.deezer.com/legal/personal-datas)
- [Discord](https://discord.com/privacy)
- [GitHub](https://docs.github.com/en/site-policy/privacy-policies/github-general-privacy-statement)

### Log Data

The app does not send logs or crash reports automatically.

If you choose to export logs or send a bug report manually, the information you include is shared
only through the destination you choose, such as your email provider or a GitHub issue. That
information is used only to diagnose and fix bugs you report.

### Cookies

Cookies are files with a small amount of data that are commonly used as anonymous unique
identifiers. These are sent to your browser from the websites that you visit and are stored on your
device's internal memory.

This app uses a webview for logging in to Last.fm. This 3rd party website may use cookies to keep
track of logged-in sessions and to improve their services.

On Linux, the app uses an ephemeral webview session. On Android, it requests cookie removal and
destroys the webview when the login screen closes. On Windows, WebView2 stores profile data in the
app's local webview directory and the app requests clearing of browsing data (including cookies,
localStorage, and cache) when the login screen closes through the app or the app exits; closing the
native WebView2 window directly with its window close button skips that request.

### Notification Read, Reply and Control (Android Permission)

The permission is used to read music metadata and playing state from other apps using the
[MediaSessionManager](https://developer.android.com/reference/android/media/session/MediaSessionManager)
API. The app does not access or parse actual notification texts except from the apps mentioned
below, if they have been enabled for scrobbling by you:

- Shazam
- Ambient Music Mod
- Audile
- Pixel's Now Playing

### Links to Other Sites

This app may contain links to other sites. If you click on a third-party link, you will be directed
to that site. Note that these external sites are not operated by me. Therefore, I strongly advise
you to review the Privacy Policy of these websites. I have no control over and assume no
responsibility for the content, privacy policies, or practices of any third-party sites or services.

### Children’s Privacy

This app is intended for a general audience. I do not knowingly collect personally identifiable
contact information from children under 13.

### Changes to This Privacy Policy

This Privacy Policy may be updated from time to time. Changes are effective immediately after they
are posted on this page.

### Contact Us

If you have any questions or suggestions about this Privacy Policy, please open an issue at
[EtorixDev/pano-scrobbler](https://github.com/EtorixDev/pano-scrobbler/issues).
