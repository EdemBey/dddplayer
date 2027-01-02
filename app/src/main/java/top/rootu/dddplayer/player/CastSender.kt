package top.rootu.dddplayer.player

import android.content.Context
import androidx.core.net.toUri
import androidx.media3.common.util.UnstableApi
import org.json.JSONObject
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.logic.CastLogic
import top.rootu.dddplayer.logic.CastPlaylist
import top.rootu.dddplayer.logic.DiscLogic
import top.rootu.dddplayer.logic.TorBoxLogic
import top.rootu.dddplayer.logic.TorrentLogic
import top.rootu.dddplayer.model.MediaItem
import java.io.IOException

/** Sends the playing video to another device. Everything here blocks. */
@UnstableApi
object CastSender {

    /**
     * The video for the other device to open by itself, the phone is not needed any more.
     * Null: its link works only on this device.
     */
    fun wholeMessage(context: Context, playlist: CastPlaylist): JSONObject? {
        val uri = playlist.items[playlist.index].uri
        // The direct link has no file name, and a disc image is known only by it
        if (TorBoxLogic.parseUri(uri) != null && DiscLogic.isImage(uri.lastPathSegment.orEmpty())) return null
        val own = CastClient.ownAddresses()
        return CastLogic.encode(forOtherDevice(context, playlist)) { _, url -> url.takeIf { !CastLogic.isLocalOnly(it, own) } }
    }

    private fun forOtherDevice(context: Context, playlist: CastPlaylist): CastPlaylist {
        val item = playlist.items[playlist.index]
        TorrentLogic.parseUri(item.uri)?.let { file ->
            val known = SettingsRepository.getInstance(context).getTorrentHistory().firstOrNull { it.hash == file.infoHash }
            val magnet = known?.uri?.takeIf { TorrentLogic.isMagnet(it) } ?: TorrentLogic.magnetForHash(file.infoHash)
            return CastPlaylist(
                listOf(MediaItem(uri = magnet.toUri(), title = known?.name ?: item.title, posterUri = item.posterUri)), 0,
                startUri = item.uri.toString(), startPositionMs = item.startPositionMs
            )
        }
        val cloud = TorBoxLogic.parseUri(item.uri) ?: return playlist
        // The other device may have no key
        val link = TorBoxClient.requestDownloadUrl(SettingsRepository.getInstance(context).getTorBoxApiKey(), cloud.torrentId, cloud.fileId)
        return playlist.copy(items = playlist.items.toMutableList().also {
            it[playlist.index] = item.copy(uri = link.toUri(), resumeKey = item.resumeKey ?: item.uri.toString())
        })
    }

    fun sendViaPhone(context: Context, device: CastDevice, playlist: CastPlaylist) {
        val title = playlist.items[playlist.index].title.orEmpty()
        val proxy = CastService.openProxy(context, device, title, CastClient.ownAddressFor(device))
        try {
            // The phone adds the headers itself
            val message = CastLogic.encode(playlist, withHeaders = false, proxy::link) ?: throw IOException("Nothing to send")
            CastClient.play(device, message)
        } catch (e: Exception) {
            CastService.stopProxy(context)
            throw e
        }
        CastService.startProxy(context)
    }
}
