package top.rootu.dddplayer.ui

import android.app.Activity
import android.net.Uri
import top.rootu.dddplayer.R
import top.rootu.dddplayer.logic.FileBrowserLogic
import top.rootu.dddplayer.model.HistoryEntry
import top.rootu.dddplayer.model.HistorySource
import top.rootu.dddplayer.player.Download
import top.rootu.dddplayer.player.DownloadService

/** What a row of the downloads does, on the start screen and in the menu of the player. */
@androidx.media3.common.util.UnstableApi
object DownloadActions {

    /** @param onPlay before the file is opened */
    fun click(activity: Activity, download: Download, onPlay: () -> Unit = {}) {
        val actions = when (download.state) {
            Download.State.DONE -> listOf(R.string.pip_action_play, R.string.download_remove, R.string.download_delete)
            Download.State.FAILED -> listOf(R.string.download_retry, R.string.download_delete)
            else -> listOf(R.string.download_cancel)
        }
        ChoiceDialog.show(activity, download.title, actions.map(activity::getString), -1) {
            when (actions[it]) {
                R.string.pip_action_play -> {
                    onPlay()
                    play(activity, download)
                }
                R.string.download_retry -> DownloadService.retry(activity, download.id)
                R.string.download_delete -> if (download.state == Download.State.DONE) DownloadService.delete(activity, download) else DownloadService.cancel(download.id)
                else -> DownloadService.cancel(download.id)
            }
        }
    }

    private fun play(activity: Activity, download: Download) {
        val file = download.file ?: return
        val uri = Uri.fromFile(file)
        val folder = file.parentFile ?: return
        // As if it was opened from its folder
        val source = if (FileBrowserLogic.isPlaylist(file.name)) HistorySource(HistoryEntry.KIND_PLAYLIST, uri.toString(), download.title)
        else HistorySource(HistoryEntry.KIND_FOLDER, folder.path, folder.name)
        activity.startActivity(activity.playerIntent(listOf(uri), listOf(file.name), 0, source))
    }
}
