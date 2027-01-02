package top.rootu.dddplayer.ui

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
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
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import top.rootu.dddplayer.R
import top.rootu.dddplayer.data.SettingsRepository
import top.rootu.dddplayer.disc.DiscFiles
import top.rootu.dddplayer.disc.DiscJava
import top.rootu.dddplayer.disc.DiscMenuEngine
import top.rootu.dddplayer.disc.DiscReader
import top.rootu.dddplayer.logic.DiscLogic
import top.rootu.dddplayer.player.BlurayTsExtractor
import top.rootu.dddplayer.player.DiscMenuDataSource
import top.rootu.dddplayer.player.SavedTables
import top.rootu.dddplayer.player.SmbConnections
import top.rootu.dddplayer.player.SmbRoutingDataSource
import top.rootu.dddplayer.player.openDisc
import top.rootu.dddplayer.utils.IntentUtils
import top.rootu.dddplayer.utils.LegacyTls.withLegacyTrust
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.math.abs

/**
 * The menu of a Blu-ray disc: its own picture and buttons over its own video. A chosen film opens in [PlayerActivity],
 * the menu comes back after it. Without a usable menu the film is opened at once.
 *
 * It has a process of its own, see [DiscMenuEngine].
 */
@UnstableApi
class DiscMenuActivity : AppCompatActivity(), DiscMenuEngine.Listener {

    private lateinit var frame: AspectRatioFrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var picture: ImageView
    private lateinit var loading: View
    private lateinit var loadingText: TextView

    private lateinit var playerIntent: Intent
    private lateinit var uri: Uri
    private lateinit var engine: DiscMenuEngine
    private lateinit var files: DiscFiles
    private lateinit var player: ExoPlayer

    private var bitmap: Bitmap? = null
    /** The newest part of the disc, and the last one in the list of the player. */
    private var newestPart = -1
    private var lastPart = -1
    private var isPartShown = false
    private var hasVideo = false
    private var isStill = false
    private var isOnScreen = false
    private var filmOpened = false
    private var leaving = false
    private var ownsProcess = false
    private var drainJob: Job? = null
    /** The playlist of the main film. It is found while the menu is on the screen: the tables are many. */
    private val mainPlaylist by lazy { DiscReader.readMainTitle(files)?.playlist }
    private var loadingJob: Job? = null
    private var lastBackMs = -EXIT_CONFIRM_WINDOW_MS
    private var touchX = 0f
    private var touchY = 0f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playerIntent = IntentCompat.getParcelableExtra(intent, EXTRA_PLAYER_INTENT, Intent::class.java) ?: return finish()
        uri = IntentCompat.getParcelableExtra(intent, EXTRA_DISC, Uri::class.java) ?: return finish()
        // The Java machine of the disc cannot be started twice, and the screen that has it ends the process
        if (isTaken) return finish()
        isTaken = true
        ownsProcess = true

        setContentView(R.layout.activity_disc_menu)
        frame = findViewById(R.id.disc_frame)
        surface = findViewById(R.id.disc_video)
        picture = findViewById(R.id.disc_picture)
        loading = findViewById(R.id.disc_loading)
        loadingText = findViewById(R.id.disc_loading_text)
        frame.setAspectRatio(16f / 9f)
        frame.setOnTouchListener(::onTouch)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }

        // The same as in the player: the first press only warns
        onBackPressedDispatcher.addCallback(this) {
            val now = SystemClock.elapsedRealtime()
            if (now - lastBackMs < EXIT_CONFIRM_WINDOW_MS || !SettingsRepository.getInstance(applicationContext).isConfirmExitEnabled()) {
                finish()
            } else {
                lastBackMs = now
                Toast.makeText(applicationContext, R.string.press_back_exit, Toast.LENGTH_SHORT).show()
            }
        }

        SmbConnections.init(this)
        createPlayer()
        lifecycleScope.launch {
            val opened = withContext(Dispatchers.IO) { runCatching { openWithMenu() }.onFailure { Log.w(TAG, "The disc is not opened", it) }.getOrNull() }
            if (opened == null || !DiscMenuEngine.isAvailable) return@launch openFilmAtOnce()
            files = opened
            engine = DiscMenuEngine(opened, this@DiscMenuActivity)
            startEngine()
        }
    }

    /** Null if there is nothing to show a menu from: a DVD, or a disc saved without it. */
    private fun openWithMenu(): DiscFiles? {
        val http = OkHttpDataSource.Factory(OkHttpClient.Builder().withLegacyTrust().build())
        val opened = openDisc(applicationContext, uri, SmbRoutingDataSource.Factory(DefaultDataSource.Factory(this, http)), getString(R.string.disc_no_ranges))
        val index = opened.open("BDMV/index.bdmv") ?: opened.open("index.bdmv")
        index?.close()
        if (index == null) opened.close()
        return opened.takeIf { index != null }
    }

    private suspend fun startEngine() {
        val locale = resources.configuration.locales()
        val language = runCatching { locale.isO3Language }.getOrDefault("").ifEmpty { "eng" }
        val country = locale.country.lowercase(Locale.ROOT).ifEmpty { "us" }
        // Dozens of libraries of the Java machine are loaded here
        withContext(Dispatchers.IO) {
            val java = DiscJava.installed(filesDir)?.also { DiscJava.prepare(it, File(applicationInfo.nativeLibraryDir, "libdiscjava.so")) }
            engine.start(
                java, filesDir.resolve("disc-menu").apply { mkdirs() },
                cacheDir.resolve("disc-menu").apply { mkdirs() }, language, country
            )
        }
    }

    private fun createPlayer() {
        val loadControl = DefaultLoadControl.Builder()
            // What the disc draws goes together with what it reads: a longer buffer shows buttons before their time
            .setBufferDurationsMs(BUFFER_MS, BUFFER_MS, 250, 500)
            .build()
        player = ExoPlayer.Builder(this, DefaultRenderersFactory(this).setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON))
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
                if (!hasVideo) lifecycleScope.launch(Dispatchers.IO) { runCatching { mainPlaylist } }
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
                engine.drained(failed)
                playFrom(failed + 1)
            }
        })
    }

    private fun currentPart(): Int? = player.currentMediaItem?.mediaId?.toIntOrNull()

    private fun source(part: Int) = ProgressiveMediaSource.Factory({ DiscMenuDataSource(engine, part) }, ExtractorsFactory {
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
        player.playWhenReady = isOnScreen && !isStill && !filmOpened
    }

    // ==================== News from the disc ====================

    private fun onMain(action: () -> Unit) = runOnUiThread { if (!leaving && !isDestroyed) action() }

    override fun onReady() = Unit

    override fun onPicture() = onMain(::drawPicture)

    private fun drawPicture() {
        val (width, height) = engine.pictureSize() ?: return
        var target = bitmap
        if (target == null || target.width != width || target.height != height) {
            target = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap = target
            picture.setImageBitmap(target)
        }
        if (engine.draw(target, withBackground = !hasVideo)) picture.invalidate()
        hideLoading()
    }

    private fun hideLoading() {
        loadingJob?.cancel()
        loading.isVisible = false
    }

    override fun onPart(part: Int, cut: Boolean) = onMain {
        // While the disc shows its logo: before that it would take the processor from the Java machine.
        // TorBox limits the number of requests
        if (lastPart < 0 && uri.scheme == "smb") (files as? SavedTables)?.saveAll()
        newestPart = part
        if (cut || lastPart < 0) {
            isStill = false
            hasVideo = false
            playFrom(part)
            // The disc may think for ten seconds after a jump, and the old picture stands still
            loadingJob?.cancel()
            loadingJob = lifecycleScope.launch {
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

    override fun onDrain(part: Int) = onMain {
        drainJob?.cancel()
        drainJob = lifecycleScope.launch {
            while (!isShown(part)) delay(40)
            engine.drained(part)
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

    override fun onStill(paused: Boolean) = onMain {
        isStill = paused
        updatePlaying()
    }

    override fun onFilm(playlist: Int, startMs: Long, audioPid: Int, subtitlePid: Int) {
        val main = runCatching { mainPlaylist }.getOrNull()
        onMain {
            filmOpened = true
            // The decoder is for the film
            player.stop()
            player.clearMediaItems()
            startActivity(filmIntent(if (playlist == main) uri else uri.buildUpon().fragment(DiscLogic.playlistFragment(playlist)).build(), startMs, audioPid, subtitlePid))
        }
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

    override fun onFailed(reason: Int) = onMain {
        Log.w(TAG, "No menu, reason $reason")
        if (reason == DiscMenuEngine.FAIL_JAVA && DiscJava.isSupported && DiscJava.installed(filesDir) == null) askForJava()
        else openFilmAtOnce()
    }

    private fun openFilmAtOnce() {
        leaving = true
        startActivity(playerIntent)
        finish()
    }

    // ==================== The Java machine ====================

    private fun askForJava() {
        val dialog = Dialog(this, R.style.Theme_App_Dialog)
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
        dialog.setOnCancelListener { finish() }
        dialog.show()
        download.requestFocus()
    }

    private fun downloadJava() {
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    var shown = -1
                    DiscJava.install(filesDir, cacheDir, OkHttpClient.Builder().withLegacyTrust().build()) { percent ->
                        if (percent != shown) {
                            shown = percent
                            onMain { loadingText.text = getString(R.string.disc_java_progress, percent) }
                        }
                    }
                }
                loadingText.setText(R.string.disc_menu_loading)
                startEngine()
            } catch (e: IOException) {
                Log.w(TAG, "Java is not installed", e)
                // Not a toast: it may go away together with the process
                loadingText.setText(R.string.disc_java_failed)
                delay(3000)
                openFilmAtOnce()
            }
        }
    }

    // ==================== Keys and touches ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (!::engine.isInitialized) return super.onKeyDown(keyCode, event)
        if (keyCode == KeyEvent.KEYCODE_MEDIA_TOP_MENU) {
            engine.topMenu()
            return true
        }
        engine.key(DiscLogic.menuKey(keyCode) ?: return super.onKeyDown(keyCode, event))
        return true
    }

    /** Few menus know a pointer, so a swipe moves between the buttons and a tap presses the one under it or the selected one. */
    @SuppressLint("ClickableViewAccessibility")
    private fun onTouch(view: View, event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_DOWN) {
            touchX = event.x
            touchY = event.y
        }
        if (event.action != MotionEvent.ACTION_UP || !::engine.isInitialized) return true
        val dx = event.x - touchX
        val dy = event.y - touchY
        val key = when {
            maxOf(abs(dx), abs(dy)) < 32 * resources.displayMetrics.density -> null
            abs(dx) > abs(dy) -> if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
            else -> if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
        }
        if (key != null) {
            DiscLogic.menuKey(key)?.let(engine::key)
            return true
        }
        val (width, height) = engine.pictureSize() ?: run {
            // No menu yet: a tap skips the intro
            DiscLogic.menuKey(KeyEvent.KEYCODE_DPAD_CENTER)?.let(engine::key)
            return true
        }
        engine.click(
            (event.x / view.width * width).toInt().coerceIn(0, width - 1),
            (event.y / view.height * height).toInt().coerceIn(0, height - 1)
        )
        return true
    }

    // ==================== Life of the screen ====================

    override fun onStart() {
        super.onStart()
        isOnScreen = true
        if (!::player.isInitialized) return
        updatePlaying()
    }

    // Not in onStart: a film closed at once has not stopped this screen
    override fun onResume() {
        super.onResume()
        if (!filmOpened) return
        filmOpened = false
        loading.isVisible = true
        engine.filmDone()
        updatePlaying()
    }

    override fun onStop() {
        super.onStop()
        isOnScreen = false
        if (::player.isInitialized) updatePlaying()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::player.isInitialized) player.release()
        // The next menu needs a new Java machine, that is a new process
        if (ownsProcess) Process.killProcess(Process.myPid())
    }

    companion object {
        private const val TAG = "DiscMenu"

        /** Whether a screen of this process already has the menu. */
        private var isTaken = false
        private const val EXTRA_PLAYER_INTENT = "player_intent"
        private const val EXTRA_DISC = "disc"
        private const val BUFFER_MS = 1500
        private const val EXIT_CONFIRM_WINDOW_MS = 2000L
        private const val TS_FLAGS = DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
            DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM

        /** @param playerIntent what opens the film of this disc without the menu */
        fun intent(context: Context, disc: Uri, playerIntent: Intent): Intent = Intent(context, DiscMenuActivity::class.java)
            .putExtra(EXTRA_DISC, disc)
            .putExtra(EXTRA_PLAYER_INTENT, playerIntent)

        private fun android.content.res.Configuration.locales(): Locale = androidx.core.os.ConfigurationCompat.getLocales(this)[0] ?: Locale.ENGLISH
    }
}
