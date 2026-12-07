package top.rootu.dddplayer.ui

import android.app.Dialog
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup

/**
 * Диалоги сверстаны под ТВ фиксированной шириной (400-480dp), а телефон в вертикали уже (320-411dp):
 * без этого окно обрезалось справа. Ширину ограничиваем экраном и пересчитываем при повороте,
 * потому что плеер поворачивается без пересоздания (layout-port там не срабатывает), а окно
 * диалога с wrap_content само при повороте не перекладывается.
 */
object DialogFit {
    fun fit(dialog: Dialog) {
        val content = dialog.findViewById<ViewGroup>(android.R.id.content) ?: return
        val root = content.getChildAt(0) ?: return
        val designed = root.layoutParams.width
        if (designed <= 0) return // match_parent / wrap_content окно и так держит в экране
        val apply = {
            val dm = dialog.context.resources.displayMetrics
            val width = minOf(designed, dm.widthPixels - (32 * dm.density).toInt())
            if (root.layoutParams.width != width) root.layoutParams = root.layoutParams.apply { this.width = width }
        }
        apply()
        val app = dialog.context.applicationContext
        val callbacks = object : ComponentCallbacks {
            // post: ресурсы активности обновляются после рассылки приложению
            override fun onConfigurationChanged(newConfig: Configuration) { root.post { apply() } }
            override fun onLowMemory() {}
        }
        app.registerComponentCallbacks(callbacks)
        dialog.window?.decorView?.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {}
            override fun onViewDetachedFromWindow(v: View) { app.unregisterComponentCallbacks(callbacks) }
        })
    }
}
