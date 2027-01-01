package top.rootu.dddplayer.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isInvisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.rootu.dddplayer.R
import top.rootu.dddplayer.player.CastClient
import top.rootu.dddplayer.player.CastDevice
import top.rootu.dddplayer.player.CastService
import java.io.IOException
import java.util.Formatter
import java.util.Locale

/** The remote control of the video that plays on another device. */
@OptIn(UnstableApi::class)
class CastControlActivity : AppCompatActivity() {

    private lateinit var device: CastDevice
    private lateinit var seekBar: SeekBar
    private lateinit var time: TextView
    private lateinit var status: TextView
    private lateinit var video: TextView
    private lateinit var playButton: ImageButton
    private var state: CastClient.State? = null
    private var isDragging = false
    private val timeText = StringBuilder()
    private val formatter = Formatter(timeText, Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_cast_control)
        seekBar = findViewById(R.id.cast_seek)
        time = findViewById(R.id.cast_time)
        status = findViewById(R.id.cast_status)
        video = findViewById(R.id.cast_video)
        playButton = findViewById(R.id.cast_play)
        readIntent(intent)

        playButton.setOnClickListener { send(if (state?.isPlaying == true) "pause" else "play") }
        findViewById<ImageButton>(R.id.cast_back).setOnClickListener { jump(-STEP_MS) }
        findViewById<ImageButton>(R.id.cast_forward).setOnClickListener { jump(STEP_MS) }
        findViewById<ImageButton>(R.id.cast_previous).setOnClickListener { send("previous") }
        findViewById<ImageButton>(R.id.cast_next).setOnClickListener { send("next") }
        findViewById<Button>(R.id.cast_stop).setOnClickListener {
            lifecycleScope.launch {
                // The TV first: without the phone it would show an error
                withContext(Dispatchers.IO) { runCatching { CastClient.control(device, "stop") } }
                CastService.stopProxy(this@CastControlActivity)
                finish()
            }
        }
        seekBar.keyProgressIncrement = (STEP_MS / 1000).toInt()
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                showTime(progress * 1000L, state?.durationMs ?: 0)
                if (!isDragging) send("seek", progress * 1000L) // from the keys
            }
            override fun onStartTrackingTouch(bar: SeekBar) {
                isDragging = true
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                isDragging = false
                send("seek", bar.progress * 1000L)
            }
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    refresh()
                    delay(1000)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readIntent(intent)
    }

    private fun readIntent(intent: Intent) {
        device = CastDevice(
            intent.getStringExtra(EXTRA_NAME).orEmpty(), intent.getStringExtra(EXTRA_HOST).orEmpty(), intent.getIntExtra(EXTRA_PORT, 0)
        )
        video.text = intent.getStringExtra(EXTRA_TITLE)
        status.text = statusText()
    }

    private fun statusText() = getString(
        if (intent.getBooleanExtra(EXTRA_VIA_PHONE, false)) R.string.cast_status_via_phone else R.string.cast_status_whole, device.name
    )

    private suspend fun refresh() {
        try {
            show(withContext(Dispatchers.IO) { CastClient.state(device) })
        } catch (e: IOException) {
            status.text = getString(R.string.cast_no_connection, device.name)
        } catch (e: org.json.JSONException) {
            status.text = getString(R.string.cast_no_connection, device.name)
        }
    }

    private fun show(new: CastClient.State?) {
        state = new
        status.text = if (new == null) getString(R.string.cast_nothing_plays, device.name) else statusText()
        new?.title?.let { video.text = it }
        playButton.setImageResource(if (new?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play_arrow)
        playButton.contentDescription = getString(if (new?.isPlaying == true) R.string.pip_action_pause else R.string.pip_action_play)
        findViewById<ImageButton>(R.id.cast_previous).isInvisible = new?.hasPrevious != true
        findViewById<ImageButton>(R.id.cast_next).isInvisible = new?.hasNext != true
        seekBar.isEnabled = (new?.durationMs ?: 0) > 0
        if (isDragging || new == null) return
        seekBar.max = (new.durationMs / 1000).toInt()
        seekBar.progress = (new.positionMs / 1000).toInt()
        showTime(new.positionMs, new.durationMs)
    }

    private fun showTime(positionMs: Long, durationMs: Long) {
        val position = Util.getStringForTime(timeText, formatter, positionMs)
        time.text = if (durationMs > 0) "$position / ${Util.getStringForTime(timeText, formatter, durationMs)}" else position
    }

    private fun jump(deltaMs: Long) {
        val current = state ?: return
        send("seek", current.positionMs + deltaMs)
    }

    private fun send(command: String, positionMs: Long = 0) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { runCatching { CastClient.control(device, command, positionMs) } }
            refresh()
        }
    }

    companion object {
        private const val STEP_MS = 15_000L
        private const val EXTRA_NAME = "name"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_VIA_PHONE = "via_phone"

        fun intent(context: Context, device: CastDevice, title: String, viaPhone: Boolean): Intent =
            Intent(context, CastControlActivity::class.java)
                .putExtra(EXTRA_NAME, device.name).putExtra(EXTRA_HOST, device.host).putExtra(EXTRA_PORT, device.port)
                .putExtra(EXTRA_TITLE, title).putExtra(EXTRA_VIA_PHONE, viaPhone)
    }
}
