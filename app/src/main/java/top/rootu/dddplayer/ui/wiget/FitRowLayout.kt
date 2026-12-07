package top.rootu.dddplayer.ui.wiget

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.widget.LinearLayout
import top.rootu.dddplayer.logic.ControlsRowLogic

/**
 * Ряд с gravity=end, где кнопки, не влезшие слева, не показываются, а не наезжают на соседей.
 * Видимость кнопок не трогаем (ее задают настройки и доступность функции): лишние просто получают нулевой размер.
 */
class FitRowLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Кнопки меряем по их собственной ширине: иначе LinearLayout сжимает последнюю влезающую
        // (текст скорости «1.00x» переносится на две строки) вместо того, чтобы ее спрятать
        super.onMeasure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), heightMeasureSpec)
        setMeasuredDimension(View.resolveSize(measuredWidth, widthMeasureSpec), measuredHeight)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        val shown = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
        val widths = shown.map { c -> (c.layoutParams as MarginLayoutParams).let { c.measuredWidth + it.leftMargin + it.rightMargin } }
        val kept = ControlsRowLogic.keptFromEnd(widths, r - l - paddingLeft - paddingRight)
        // Оставшиеся справа уже стоят на своих местах (gravity=end), прячем только лишние слева
        shown.take(shown.size - kept).forEach { it.layout(0, 0, 0, 0) }
    }
}
