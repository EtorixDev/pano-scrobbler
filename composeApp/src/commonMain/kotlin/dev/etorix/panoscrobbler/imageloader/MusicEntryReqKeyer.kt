package dev.etorix.panoscrobbler.imageloader

import coil3.key.Keyer
import coil3.request.Options
import dev.etorix.panoscrobbler.api.MetadataLookupEntity
import dev.etorix.panoscrobbler.api.lastfm.Album
import dev.etorix.panoscrobbler.api.lastfm.Artist
import dev.etorix.panoscrobbler.api.lastfm.Track

class MusicEntryReqKeyer : Keyer<MusicEntryImageReq> {
    override fun key(data: MusicEntryImageReq, options: Options) = genKey(data)

    companion object {
        fun genKey(
            data: MusicEntryImageReq,
            altMetadataSource: MetadataLookupEntity.Source? = data.altMetadataSource,
        ): String {
            val prefix =
                "MusicEntryReqKeyer|accountType=${data.accountType}|source=${altMetadataSource?.name}"
            return when (data.musicEntry) {
                is Artist -> prefix + "|artist=" + data.musicEntry.name
                is Album -> prefix + "|artist=" + data.musicEntry.artist!!.name + "|album=" + data.musicEntry.name
                is Track -> {
                    val album = data.musicEntry.album
                    if (album != null) {
                        prefix + "|artist=" + (album.artist?.name ?: data.musicEntry.artist.name) +
                                "|album=" + album.name
                    } else {
                        prefix + "|artist=" + data.musicEntry.artist.name + "|track=" + data.musicEntry.name
                    }
                }
            }
        }
    }
}
