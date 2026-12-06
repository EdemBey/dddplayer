package top.rootu.dddplayer.ui.controller

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.constraintlayout.widget.ConstraintLayout
import top.rootu.dddplayer.R

/**
 * Портретная раскладка инфопанели и нижней панели управления.
 * Activity не пересоздается при повороте (configChanges), поэтому layout-port не подходит: параметры
 * меняются кодом, а исходные (альбомные, они же ТВ) запоминаются и возвращаются как были.
 * ConstraintSet не используем: он заодно сбрасывает видимость кнопок.
 */
class PortraitLayout(private val ui: PlayerUiController, private val onInteract: () -> Unit) {
    private val saved = HashMap<View, ViewGroup.LayoutParams>()
    private val savedGravity = HashMap<LinearLayout, Int>()
    private var portrait = false
    private var handle: View? = null
    private var savedPaddingTop = 0

    /** Вертикаль: вторая и третья строки кнопок спрятаны, их достают свайпом вверх по панели (или касанием ручки). */
    private fun setExpanded(expanded: Boolean) {
        val c = ui.controlsView
        c.findViewById<View>(R.id.right_controls).visibility = if (expanded) View.VISIBLE else View.GONE
        c.findViewById<View>(R.id.left_controls).visibility = if (expanded) View.VISIBLE else View.GONE
    }

    private fun isExpanded() = ui.controlsView.findViewById<View>(R.id.right_controls).visibility == View.VISIBLE

    fun apply(portrait: Boolean) {
        if (portrait == this.portrait) return
        this.portrait = portrait
        if (portrait) {
            applyTopPanel()
            applyControls()
        } else {
            ui.onControlsHidden = null
            ui.controlsView.setOnTouchListener(null)
            handle?.let { (ui.controlsView as ViewGroup).removeView(it) }
            handle = null
            ui.controlsView.setPadding(ui.controlsView.paddingLeft, savedPaddingTop, ui.controlsView.paddingRight, ui.controlsView.paddingBottom)
            setExpanded(true)
            saved.forEach { (v, lp) -> v.layoutParams = lp }
            saved.clear()
            savedGravity.forEach { (v, g) -> v.gravity = g }
            savedGravity.clear()
            ui.badgeResolution.maxLines = Int.MAX_VALUE
            ui.buttonUpdate.isSingleLine = false
            ui.buttonUpdate.maxLines = Int.MAX_VALUE
            ui.textClock.textSize = 18f
            ui.textEndsAt.textSize = 12f
        }
    }

    private fun constraints(v: View, block: ConstraintLayout.LayoutParams.() -> Unit) {
        val lp = v.layoutParams as ConstraintLayout.LayoutParams
        saved.getOrPut(v) { ConstraintLayout.LayoutParams(lp) }
        v.layoutParams = ConstraintLayout.LayoutParams(lp).apply(block)
    }

    private fun linear(v: View, block: LinearLayout.LayoutParams.() -> Unit) {
        val lp = v.layoutParams as LinearLayout.LayoutParams
        saved.getOrPut(v) { LinearLayout.LayoutParams(lp) }
        v.layoutParams = LinearLayout.LayoutParams(lp).apply(block)
    }

    private fun ConstraintLayout.LayoutParams.clearVertical() {
        topToTop = ConstraintLayout.LayoutParams.UNSET; topToBottom = ConstraintLayout.LayoutParams.UNSET; bottomToTop = ConstraintLayout.LayoutParams.UNSET; bottomToBottom = ConstraintLayout.LayoutParams.UNSET
    }

    private fun ConstraintLayout.LayoutParams.clearHorizontal() {
        startToStart = ConstraintLayout.LayoutParams.UNSET; startToEnd = ConstraintLayout.LayoutParams.UNSET; endToStart = ConstraintLayout.LayoutParams.UNSET; endToEnd = ConstraintLayout.LayoutParams.UNSET
    }

    /** Ряд 1: [назад] постер, название (в одну строку), часы. Ряд 2: бейджи на всю ширину. */
    private fun applyTopPanel() {
        val poster = ui.topInfoPanel.findViewById<View>(R.id.poster_card)
        val time = ui.topInfoPanel.findViewById<View>(R.id.time_container)
        val badges = ui.topInfoPanel.findViewById<View>(R.id.info_badges_container)
        val dp = ui.topInfoPanel.resources.displayMetrics.density

        constraints(poster) { clearVertical(); topToTop = ConstraintLayout.LayoutParams.PARENT_ID }
        constraints(time) {
            clearVertical(); topToTop = R.id.poster_card; bottomToBottom = R.id.poster_card
        }
        constraints(ui.videoTitleTextView) {
            clearVertical(); topToTop = R.id.poster_card; bottomToBottom = R.id.poster_card
        }
        constraints(badges) {
            clearVertical(); clearHorizontal()
            width = 0
            topToBottom = R.id.poster_card
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topMargin = (8 * dp).toInt()
            marginStart = 0
            marginEnd = 0
        }
        // Бейджи: формат в одну строку, дорожки сжимаются с многоточием, чтобы все влезли в ширину
        ui.badgeResolution.maxLines = 1
        listOf(ui.badgeAudio, ui.badgeSubtitle).forEach { b ->
            linear(b) { width = 0; weight = 1f }
        }
        // Часы компактнее: в узкой панели им остается меньше места
        ui.textClock.textSize = 15f
        ui.textEndsAt.textSize = 11f
    }

    /** Ряд 1: время - полоса - остаток. Ряд 2: переход по главам и перемотка. Ряд 3: кнопки справа. Ряд 4: версия/обновление. */
    private fun applyControls() {
        val controls = ui.controlsView
        val left = controls.findViewById<LinearLayout>(R.id.left_controls)
        val right = controls.findViewById<LinearLayout>(R.id.right_controls)
        val dp = controls.resources.displayMetrics.density

        constraints(right) {
            clearVertical(); clearHorizontal()
            topToBottom = R.id.center_controls
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topMargin = (4 * dp).toInt()
        }
        savedGravity[right] = right.gravity
        right.gravity = Gravity.CENTER
        // Иконки делят свободную ширину поровну: все кнопки помещаются в 360dp, текстовые остаются по содержимому
        for (i in 0 until right.childCount) {
            val c = right.getChildAt(i)
            if (c is android.widget.ImageButton) linear(c) { width = 0; weight = 1f }
        }
        constraints(left) {
            clearVertical(); clearHorizontal()
            topToBottom = R.id.right_controls
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
        }
        savedGravity[left] = left.gravity
        left.gravity = Gravity.CENTER
        ui.buttonUpdate.maxLines = 1
        ui.buttonUpdate.isSingleLine = true
        addSwipeHandle(controls as ConstraintLayout, dp)
    }

    /** Ручка сверху панели, как у шторок Android: подсказывает, что панель вытягивается. */
    private fun addSwipeHandle(root: ConstraintLayout, dp: Float) {
        savedPaddingTop = root.paddingTop
        root.setPadding(root.paddingLeft, (24 * dp).toInt(), root.paddingRight, root.paddingBottom)
        val h = View(root.context).apply {
            id = View.generateViewId()
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = 2 * dp
                setColor(0x80FFFFFF.toInt())
            }
        }
        // Касание шире самой полоски: 4dp пальцем не попасть
        val hit = android.widget.FrameLayout(root.context).apply {
            id = View.generateViewId()
            addView(h, android.widget.FrameLayout.LayoutParams((36 * dp).toInt(), (4 * dp).toInt(), Gravity.CENTER))
            setOnClickListener { setExpanded(!isExpanded()); onInteract() }
        }
        root.addView(hit, ConstraintLayout.LayoutParams((96 * dp).toInt(), (24 * dp).toInt()).apply {
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            startToStart = ConstraintLayout.LayoutParams.PARENT_ID
            endToEnd = ConstraintLayout.LayoutParams.PARENT_ID
            topMargin = -(24 * dp).toInt()
        })
        handle = hit
        setExpanded(false)
        ui.onControlsHidden = { setExpanded(false) }
        val slop = android.view.ViewConfiguration.get(root.context).scaledTouchSlop * 2
        var downY = 0f
        root.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> downY = e.rawY
                android.view.MotionEvent.ACTION_UP -> {
                    val dy = e.rawY - downY
                    if (dy < -slop) { setExpanded(true); onInteract() }
                    else if (dy > slop) { setExpanded(false); onInteract() }
                }
            }
            true
        }
    }
}
