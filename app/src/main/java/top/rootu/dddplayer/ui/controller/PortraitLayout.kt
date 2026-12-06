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
class PortraitLayout(private val ui: PlayerUiController) {
    private val saved = HashMap<View, ViewGroup.LayoutParams>()
    private var portrait = false
    /** Кнопки, перенесенные в ряд воспроизведения: вид, его прежний родитель и место в нем. */
    private val moved = ArrayList<Triple<View, ViewGroup, Int>>()
    private val hidden = HashMap<View, Int>()

    fun apply(portrait: Boolean) {
        if (portrait == this.portrait) return
        this.portrait = portrait
        if (portrait) {
            applyTopPanel()
            applyControls()
        } else {
            // Сначала вернуть кнопки на место, потом старые параметры (они сохранены и для перенесенных)
            moved.reversed().forEach { (v, parent, index) ->
                (v.parent as? ViewGroup)?.removeView(v)
                parent.addView(v, index)
            }
            moved.clear()
            hidden.forEach { (v, vis) -> v.visibility = vis }
            hidden.clear()
            ui.controlsView.findViewById<View>(R.id.right_controls).visibility = View.VISIBLE
            ui.controlsView.findViewById<View>(R.id.left_controls).visibility = View.VISIBLE
            saved.forEach { (v, lp) -> v.layoutParams = lp }
            saved.clear()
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

    /**
     * Как у VLC на телефоне: сверху только [назад] и название в одну строку. Постер, бейджи дорожек и часы
     * в узкой панели только мешают, дорожки видны в меню шестеренки.
     */
    private fun applyTopPanel() {
        listOf(R.id.poster_card, R.id.time_container, R.id.info_badges_container).forEach { id ->
            val v = ui.topInfoPanel.findViewById<View>(id)
            hidden[v] = v.visibility
            v.visibility = View.GONE
        }
        constraints(ui.videoTitleTextView) {
            clearVertical()
            topToTop = ConstraintLayout.LayoutParams.PARENT_ID
            bottomToBottom = ConstraintLayout.LayoutParams.PARENT_ID
        }
    }

    /**
     * Ряд 1: время - полоса - остаток. Ряд 2: поворот | главы, перемотка, пауза | шестеренка.
     * Остальные кнопки (скорость, масштаб, PiP, субтитры...) в вертикали только в меню шестеренки: два места
     * для одного и того же путают, а ряд из десяти иконок не помещается.
     */
    private fun applyControls() {
        val controls = ui.controlsView
        val center = controls.findViewById<LinearLayout>(R.id.center_controls)
        controls.findViewById<View>(R.id.right_controls).visibility = View.GONE
        controls.findViewById<View>(R.id.left_controls).visibility = View.GONE

        constraints(center) { width = 0 }
        for (i in 0 until center.childCount) linear(center.getChildAt(i)) { width = 0; weight = 1f; marginStart = 0; marginEnd = 0 }
        moveInto(center, ui.buttonRotate, 0)
        moveInto(center, ui.buttonSettings, center.childCount)
    }

    private fun moveInto(center: LinearLayout, v: View, index: Int) {
        val parent = v.parent as ViewGroup
        val lp = v.layoutParams as LinearLayout.LayoutParams
        saved[v] = LinearLayout.LayoutParams(lp)
        moved.add(Triple(v, parent, parent.indexOfChild(v)))
        parent.removeView(v)
        center.addView(v, index, LinearLayout.LayoutParams(lp).apply { width = 0; weight = 1f })
    }
}
