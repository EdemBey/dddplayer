package top.rootu.dddplayer.logic

import android.content.Context
import androidx.annotation.StringRes
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.av1.Dav1dLibrary
import androidx.media3.exoplayer.DefaultRenderersFactory
import top.rootu.dddplayer.R
import top.rootu.dddplayer.player.FfmpegVideoRenderer

/** Names of the decoder priorities, the same in the settings and in the player's menu. */
object DecoderLogic {

    val MODES = listOf(
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON,
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
    )

    /** The device first, then the built-in ones: for video, where it is the default, this is called auto. */
    fun label(context: Context, mode: Int, video: Boolean): String = when (mode) {
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF -> "HW"
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON -> if (video) context.getString(R.string.decoder_video_auto) else "HW+"
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER -> "SW"
        else -> "Unknown"
    }

    @StringRes
    fun description(mode: Int, video: Boolean): Int = when (mode) {
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF -> R.string.decoder_only_device
        DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER ->
            if (video) R.string.decoder_video_prefer_app else R.string.decoder_audio_prefer_app
        else -> if (video) R.string.decoder_video_prefer_device else R.string.decoder_audio_prefer_device
    }

    /** Whether the app has its own decoder for this video, used in every mode except HW. */
    fun hasBuiltIn(mimeType: String?): Boolean =
        if (mimeType == MimeTypes.VIDEO_AV1) runCatching { Dav1dLibrary.isAvailable() }.getOrDefault(false)
        else FfmpegVideoRenderer.supports(mimeType)
}
