package top.rootu.dddplayer.ui.controller

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.text.format.DateFormat
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import top.rootu.dddplayer.R
import kotlin.math.roundToInt
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Контроллер таймеров плеера на Coroutines.
 */
class PlayerTimerController(
    private val scope: CoroutineScope,
    private val onHideControls: () -> Unit,
    private val onHideSettings: () -> Unit,
    private val clockViews: List<TextView>
) {
    private var controlsTimerJob: Job? = null
    private var settingsTimerJob: Job? = null
    private var clockJob: Job? = null

    private var lastTimeStr: String = ""

    // Текст буфера, который добавляется к часам (например "95%")
    var bufferText: String = ""
        set(value) {
            if (field == value) return
            field = value
            updateClockViews()
        }

    var showBattery: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            updateClockViews()
        }

    fun startClock() {
        clockJob?.cancel()
        clockJob = scope.launch {
            while (isActive) {
                // Формат 12/24 ч берем из системных настроек, как это делал TextClock
                val context = clockViews.firstOrNull()?.context
                lastTimeStr = if (context != null) {
                    DateFormat.getTimeFormat(context).format(Date())
                } else {
                    val calendar = Calendar.getInstance()
                    String.format(
                        Locale.getDefault(), "%02d:%02d",
                        calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE)
                    )
                }
                updateClockViews()
                delay(10000) // Обновляем каждые 10 секунд
            }
        }
    }

    private fun updateClockViews() {
        if (lastTimeStr.isEmpty()) return
        val content = if (bufferText.isNotEmpty()) "$bufferText • $lastTimeStr" else lastTimeStr
        val battery = if (showBattery) clockViews.firstOrNull()?.context?.let(::readBattery) else null
        clockViews.forEach { view ->
            view.text = if (battery != null) "$content • ${battery.first}%" else content
            // An icon tells the battery percent from the buffer percent before the time
            val icon = battery?.let { (_, onPower) ->
                val res = if (onPower) R.drawable.ic_battery_charging else R.drawable.ic_battery
                AppCompatResources.getDrawable(view.context, res)?.apply {
                    val size = view.textSize.roundToInt()
                    setBounds(0, 0, size, size)
                }
            }
            view.compoundDrawablePadding = (2 * view.resources.displayMetrics.density).roundToInt()
            view.setCompoundDrawablesRelative(null, null, icon, null)
        }
    }

    // Percent and "charging or full on power"; null when there is no battery
    private fun readBattery(context: Context): Pair<Int, Boolean>? {
        // A sticky broadcast: no receiver is registered, the last state is returned at once
        val state = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = state.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (!state.getBooleanExtra(BatteryManager.EXTRA_PRESENT, false) || level < 0 || scale <= 0) return null
        val status = state.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val onPower = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            (status == BatteryManager.BATTERY_STATUS_FULL && state.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        return level * 100 / scale to onPower
    }

    fun resetControlsTimer() {
        controlsTimerJob?.cancel()
        controlsTimerJob = scope.launch {
            delay(5000) // 5 sec auto-hide
            onHideControls()
        }
    }

    fun stopControlsTimer() {
        controlsTimerJob?.cancel()
    }

    fun resetSettingsTimer() {
        settingsTimerJob?.cancel()
        settingsTimerJob = scope.launch {
            delay(60000) // 60 sec auto-hide
            onHideSettings()
        }
    }

    fun stopSettingsTimer() {
        settingsTimerJob?.cancel()
    }

    fun cleanup() {
        controlsTimerJob?.cancel()
        settingsTimerJob?.cancel()
        clockJob?.cancel()
    }
}