package top.rootu.dddplayer.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.core.os.BundleCompat
import androidx.core.os.ConfigurationCompat
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withStarted
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.AspectRatioFrameLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import okhttp3.OkHttpClient
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.disc.DiscJava
import top.rootu.dddplayer.disc.DiscMenuEngine
import top.rootu.dddplayer.logic.DiscLogic
import top.rootu.dddplayer.player.BlurayTsExtractor
import top.rootu.dddplayer.player.DiscMenuClient
import top.rootu.dddplayer.player.DiscMenuDataSource
import top.rootu.dddplayer.utils.IntentUtils
import top.rootu.dddplayer.utils.LegacyTls.withLegacyTrust
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

/**
 * The menu of a Blu-ray disc: its own picture and buttons over its own video. It lies above the player in [PlayerActivity],
 * which plays a chosen film and shows the menu again after it. Without a usable menu the film is opened at once.
 */
@UnstableApi
class DiscMenuFragment : Fragment(R.layout.fragment_disc_menu), DiscMenuEngine.Listener {

    /** The activity of this fragment. */
    interface Host {
        /** @param film what opens it in the player, as from another app */
        fun openDiscFilm(film: Intent)
        /** There is no menu: [film] is played without it. */
        fun openWithoutDiscMenu(film: Intent)
    }

    private lateinit var frame: AspectRatioFrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var picture: ImageView
    private lateinit var loading: View
    private lateinit var loadingText: TextView

    private lateinit var playerIntent: Intent
    private lateinit var uri: Uri
    private lateinit var menu: DiscMenuClient
    private lateinit var player: ExoPlayer

    /** The newest part of the disc, and the last one in the list of the player. */
    private var newestPart = -1
    private var lastPart = -1
    private var isPartShown = false
    private var hasVideo = false
    private var isFilmSearched = false
    private var isStill = false
    private var isOnScreen = false
    private var isDead = false
    /** The player has the screen. */
    var isFilmOpened = false
        private set
    private var drawn: Bitmap? = null
    private var pictureSize: Size? = null
    private var drainJob: Job? = null
    private var loadingJob: Job? = null
    private var lastBackMs = -EXIT_CONFIRM_WINDOW_MS
    private var touchX = 0f
    private var touchY = 0f

    private val host get() = requireActivity() as Host

    private val backCallback = object : OnBackPressedCallback(true) {
        // The same as in the player: the first press only warns
        override fun handleOnBackPressed() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackMs < EXIT_CONFIRM_WINDOW_MS || !SettingsRepository.getInstance(appContext).isConfirmExitEnabled()) {
                requireActivity().finish()
            } else {
                lastBackMs = now
                Toast.makeText(appContext, R.string.press_back_exit, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val appContext get() = requireContext().applicationContext

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        playerIntent = BundleCompat.getParcelable(requireArguments(), ARG_PLAYER_INTENT, Intent::class.java)!!
        uri = BundleCompat.getParcelable(requireArguments(), ARG_DISC, Uri::class.java)!!

        frame = view.findViewById(R.id.disc_frame)
        surface = view.findViewById(R.id.disc_video)
        picture = view.findViewById(R.id.disc_picture)
        loading = view.findViewById(R.id.disc_loading)
        loadingText = view.findViewById(R.id.disc_loading_text)
        // Above the surface of the player, which may still have the last frame of a film
        surface.setZOrderMediaOverlay(true)
        frame.setAspectRatio(16f / 9f)
        frame.setOnTouchListener(::onTouch)

        createPlayer()
        val locale = ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.ENGLISH
        val language = runCatching { locale.isO3Language }.getOrDefault("").ifEmpty { "eng" }
        val country = locale.country.lowercase(Locale.ROOT).ifEmpty { "us" }
        menu = DiscMenuClient(appContext, uri, language, country, this)
        menu.open()
    }

    private fun createPlayer() {
        val loadControl = DefaultLoadControl.Builder()
            // What the disc draws goes together with what it reads: a longer buffer shows buttons before their time
            .setBufferDurationsMs(BUFFER_MS, BUFFER_MS, 250, 500)
            .build()
        player = ExoPlayer.Builder(appContext, DefaultRenderersFactory(appContext).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true
            )
            .build()
        // Subtitles of the disc are drawn by nobody here
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
        player.setVideoSurfaceView(surface)
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                if (!isFilmSearched) menu.findFilm()
                isFilmSearched = true
                hasVideo = true
                // A short part may have ended already, and a player that has ended does not go on to an added one
                if (player.duration == C.TIME_UNSET || player.duration > 1000) {
                    isPartShown = true
                    addParts()
                }
                hideLoading()
                drawPicture()
            }

            override fun onPlaybackStateChanged(playbackState: Int) = playNextAfterEnd()

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (player.currentMediaItemIndex > 0) player.removeMediaItems(0, player.currentMediaItemIndex)
                // This part was added when the player had just ended: only a seek starts it again
                if (player.playbackState == Player.STATE_ENDED) player.seekToDefaultPosition()
            }

            // A part that is empty or damaged: the next one
            override fun onPlayerError(error: PlaybackException) {
                val failed = currentPart() ?: return
                Log.w(TAG, "Part $failed is not played", error)
                menu.drained(failed)
                playFrom(failed + 1)
            }
        })
    }

    private fun currentPart(): Int? = player.currentMediaItem?.mediaId?.toIntOrNull()

    private fun source(part: Int) = ProgressiveMediaSource.Factory({ DiscMenuDataSource(menu, part) }, ExtractorsFactory {
        arrayOf<Extractor>(BlurayTsExtractor(DefaultSubtitleParserFactory(), TS_FLAGS, TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES))
    }).createMediaSource(MediaItem.Builder().setUri("discmenu:$part").setMediaId("$part").build())

    /**
     * Only [part] at first: a decoder gives the last frame after the end of the list, and a warning or a menu may be
     * one frame. The next parts are added when something has been shown.
     */
    private fun playFrom(part: Int) {
        lastPart = part
        isPartShown = false
        // An error of the old list may be on its way: without a stop it is told about the new one, and a good part is skipped
        player.stop()
        player.setMediaSource(source(part))
        player.prepare()
        updatePlaying()
    }

    /** One more than the disc has come to, so that the player does not stop between them. */
    private fun addParts() {
        while (lastPart <= newestPart) player.addMediaSource(source(++lastPart))
    }

    private fun playNextAfterEnd() {
        val ended = currentPart() ?: return
        if (player.playbackState == Player.STATE_ENDED && newestPart > ended) playFrom(ended + 1)
    }

    private fun updatePlaying() {
        player.playWhenReady = isOnScreen && !isStill && !isFilmOpened
    }

    // ==================== News from the disc ====================

    override fun onReady() = Unit

    override fun onPicture() = drawPicture()

    private fun drawPicture() {
        val new = menu.picture(withBackground = !hasVideo) ?: return
        picture.setImageBitmap(new)
        // 8 MB each, and a menu may change many times a second
        drawn?.recycle()
        drawn = new
        pictureSize = Size(new.width, new.height)
        hideLoading()
    }

    private fun hideLoading() {
        loadingJob?.cancel()
        loading.isVisible = false
    }

    override fun onPart(part: Int, cut: Boolean) {
        newestPart = part
        if (cut || lastPart < 0) {
            isStill = false
            hasVideo = false
            playFrom(part)
            // The disc may think for ten seconds after a jump, and the old picture stands still
            loadingJob?.cancel()
            loadingJob = viewLifecycleOwner.lifecycleScope.launch {
                delay(1000)
                loading.isVisible = true
                // A menu may also stay without video and without a new picture on purpose
                delay(20_000)
                loading.isVisible = false
            }
        } else if (isPartShown && player.playbackState != Player.STATE_ENDED) {
            addParts()
        } else {
            playNextAfterEnd()
        }
    }

    override fun onDrain(part: Int) {
        drainJob?.cancel()
        drainJob = viewLifecycleOwner.lifecycleScope.launch {
            while (!isShown(part)) delay(40)
            menu.drained(part)
            // A loop goes on at once, and the player must not stop in it
            delay(300)
            endWith(part)
        }
    }

    /** See [playFrom]: otherwise a part of one frame after a video is not shown either. */
    private fun endWith(part: Int) {
        if (newestPart != part || currentPart() != part) return
        // The player is already leaving this part: without the next one it would play this one again, from nothing
        if (player.currentPosition >= player.duration) return
        val next = (0 until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == "${part + 1}" } ?: return
        player.removeMediaItems(next, player.mediaItemCount)
        lastPart = part
    }

    private fun isShown(part: Int): Boolean {
        val current = currentPart() ?: return false
        // The length of a part is known only after all of it has been read
        return current > part || current == part && player.duration != C.TIME_UNSET && player.currentPosition >= player.duration - 120
    }

    override fun onStill(paused: Boolean) {
        isStill = paused
        updatePlaying()
    }

    override fun onFilm(playlist: Int, isMain: Boolean, startMs: Long, audioPid: Int, subtitlePid: Int) {
        // The decoder is for the film
        player.stop()
        player.clearMediaItems()
        loadingJob?.cancel()
        setFilmOpened(true)
        val film = if (isMain) uri else uri.buildUpon().fragment(DiscLogic.playlistFragment(playlist)).build()
        val intent = filmIntent(film, startMs, audioPid, subtitlePid)
        onScreen { host.openDiscFilm(intent) }
    }

    private fun setFilmOpened(opened: Boolean) {
        isFilmOpened = opened
        // The surface of the menu goes away with it
        requireView().isVisible = !opened
        backCallback.isEnabled = !opened
        updatePlaying()
    }

    /** The film is closed. @return false if the menu has died meanwhile */
    fun showAgain(): Boolean {
        if (isDead) return false
        loading.isVisible = true
        setFilmOpened(false)
        menu.filmDone()
        return true
    }

    private fun filmIntent(film: Uri, startMs: Long, audioPid: Int, subtitlePid: Int): Intent {
        val index = playerIntent.getIntExtra("start_index", 0)
        return Intent(playerIntent).apply {
            putParcelableArrayListExtra("video_list", arrayListOf(film))
            listOf("video_list.name", "video_list.filename").forEach { key ->
                playerIntent.getStringArrayExtra(key)?.getOrNull(index)?.let { putExtra(key, arrayOf(it)) }
            }
            removeExtra("video_list.subtitles")
            putExtra("start_index", 0)
            // The first seconds are the beginning: then the player may offer to go on from the last place
            putExtra(IntentUtils.EXTRA_DISC_CHOICE, longArrayOf(if (startMs < 2000) 0 else startMs, audioPid.toLong(), subtitlePid.toLong()))
        }
    }

    override fun onFailed(reason: Int) {
        Log.w(TAG, "No menu, reason $reason")
        isDead = true
        when {
            // The film goes on, and the screen closes after it
            isFilmOpened -> Unit
            reason == DiscMenuEngine.FAIL_JAVA && DiscJava.isSupported && DiscJava.installed(appContext.filesDir) == null -> askForJava()
            else -> openFilmAtOnce()
        }
    }

    private fun openFilmAtOnce() = onScreen { host.openWithoutDiscMenu(playerIntent) }

    /** A film must not start behind another app. */
    private fun onScreen(action: () -> Unit) {
        viewLifecycleOwner.lifecycleScope.launch { requireActivity().lifecycle.withStarted(action) }
    }

    // ==================== The Java machine ====================

    private var javaDialog: Dialog? = null

    private fun askForJava() {
        val dialog = Dialog(requireContext(), R.style.Theme_App_Dialog)
        dialog.setContentView(R.layout.dialog_session_prompt)
        DialogFit.fit(dialog)
        dialog.findViewById<TextView>(R.id.prompt_title).setText(R.string.disc_java_title)
        dialog.findViewById<TextView>(R.id.prompt_message).setText(R.string.disc_java_message)
        dialog.findViewById<View>(R.id.prompt_dont_ask).isVisible = false
        dialog.findViewById<Button>(R.id.btn_prompt_cancel).apply {
            setText(R.string.disc_java_skip)
            setOnClickListener { dialog.dismiss(); openFilmAtOnce() }
        }
        val download = dialog.findViewById<Button>(R.id.btn_prompt_ok)
        download.setText(R.string.disc_java_download)
        download.setOnClickListener { dialog.dismiss(); downloadJava() }
        dialog.setOnCancelListener { activity?.finish() }
        dialog.show()
        javaDialog = dialog
        download.requestFocus()
    }

    private fun downloadJava() {
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (files, cache) = appContext.filesDir to appContext.cacheDir
                runInterruptible(Dispatchers.IO) {
                    var shown = -1
                    DiscJava.install(files, cache, OkHttpClient.Builder().withLegacyTrust().build()) { percent ->
                        if (percent != shown) {
                            shown = percent
                            loadingText.post { if (isAdded) loadingText.text = getString(R.string.disc_java_progress, percent) }
                        }
                    }
                }
                loadingText.setText(R.string.disc_menu_loading)
                isDead = false
                menu.start() ?: openFilmAtOnce()
            } catch (e: IOException) {
                Log.w(TAG, "Java is not installed", e)
                loadingText.setText(R.string.disc_java_failed)
                delay(3000)
                openFilmAtOnce()
            }
        }
    }

    // ==================== Keys and touches ====================

    private var keyDownTime = -1L

    /** The whole press: what began in the menu must not go on in the player. */
    fun handleKeyEvent(event: KeyEvent): Boolean {
        if (event.downTime == keyDownTime && (event.action == KeyEvent.ACTION_UP || isFilmOpened)) return true
        if (isFilmOpened || event.action != KeyEvent.ACTION_DOWN) return false
        if (event.keyCode == KeyEvent.KEYCODE_MEDIA_TOP_MENU) menu.topMenu()
        else menu.key(DiscLogic.menuKey(event.keyCode) ?: return false)
        keyDownTime = event.downTime
        return true
    }

    /** Few menus know a pointer, so a swipe moves between the buttons and a tap presses the one under it or the selected one. */
    @SuppressLint("ClickableViewAccessibility")
    private fun onTouch(view: View, event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            touchX = event.x
            touchY = event.y
        }
        if (event.action != MotionEvent.ACTION_UP) return true
        val dx = event.x - touchX
        val dy = event.y - touchY
        val key = when {
            maxOf(abs(dx), abs(dy)) < 32 * resources.displayMetrics.density -> null
            abs(dx) > abs(dy) -> if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            else -> if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        }
        if (key != null) {
            DiscLogic.menuKey(key)?.let { menu.key(it) }
            return true
        }
        val size = pictureSize ?: run {
            // No menu yet: a tap skips the intro
            DiscLogic.menuKey(KeyEvent.KEYCODE_DPAD_CENTER)?.let { menu.key(it) }
            return true
        }
        menu.click(
            (event.x / view.width * size.width).toInt().coerceIn(0, size.width - 1),
            (event.y / view.height * size.height).toInt().coerceIn(0, size.height - 1)
        )
        return true
    }

    // ==================== Life of the screen ====================

    override fun onStart() {
        super.onStart()
        isOnScreen = true
        updatePlaying()
    }

    // Not in onStart: the last one added is asked first, and the player below adds its own there
    override fun onResume() {
        super.onResume()
        requireActivity().onBackPressedDispatcher.addCallback(backCallback)
    }

    override fun onPause() {
        super.onPause()
        backCallback.remove()
    }

    override fun onStop() {
        super.onStop()
        isOnScreen = false
        updatePlaying()
    }

    override fun onDestroyView() {
        javaDialog?.dismiss()
        player.release()
        menu.close()
        super.onDestroyView()
    }

    companion object {
        private const val TAG = "DiscMenu"

        private const val ARG_PLAYER_INTENT = "player_intent"
        private const val ARG_DISC = "disc"
        private const val BUFFER_MS = 1500
        private const val EXIT_CONFIRM_WINDOW_MS = 2000L
        private const val TS_FLAGS = DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM

        /** @param playerIntent what opens the film of this disc without the menu */
        fun newInstance(disc: Uri, playerIntent: Intent) = DiscMenuFragment().apply {
            arguments = bundleOf(ARG_DISC to disc, ARG_PLAYER_INTENT to playerIntent)
        }
    }
}
