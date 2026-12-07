package top.rootu.dddplayer.ui.adapter

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckedTextView
import androidx.recyclerview.widget.RecyclerView
import top.rootu.dddplayer.R
import top.rootu.dddplayer.logic.ControlsRowLogic

/**
 * Перестановка пунктов. OK (нажатие) берет пункт; пока он взят, стрелки вверх/вниз двигают его,
 * а нажатие на другой пункт ставит взятый на его место. Повторное OK отпускает.
 */
class ReorderAdapter(
    private var items: List<String>,
    private val labels: Map<String, String>,
    private val onChanged: (List<String>) -> Unit
) : RecyclerView.Adapter<ReorderAdapter.ViewHolder>() {

    private var picked = -1
    var recycler: RecyclerView? = null

    inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val textView: CheckedTextView = view.findViewById(R.id.text1)
        init {
            view.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                when {
                    picked == -1 -> pick(pos)
                    picked == pos -> pick(-1)
                    else -> { move(picked, pos); pick(-1) }
                }
            }
            view.setOnKeyListener { _, keyCode, event ->
                val pos = bindingAdapterPosition
                if (picked == -1 || picked != pos || event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val to = when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> pos - 1
                    KeyEvent.KEYCODE_DPAD_DOWN -> pos + 1
                    else -> return@setOnKeyListener false
                }
                if (to in items.indices) move(pos, to)
                true
            }
        }
    }

    private fun pick(pos: Int) {
        val old = picked
        picked = pos
        if (old >= 0) notifyItemChanged(old)
        if (pos >= 0) notifyItemChanged(pos)
    }

    private fun move(from: Int, to: Int) {
        items = ControlsRowLogic.moved(items, from, to)
        if (picked == from) picked = to
        notifyItemMoved(from, to)
        // Номера меняются у всех строк между старым и новым местом
        notifyItemRangeChanged(minOf(from, to), kotlin.math.abs(from - to) + 1)
        recycler?.post { recycler?.findViewHolderForAdapterPosition(to)?.itemView?.requestFocus() }
        onChanged(items)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_dialog_multi_choice, parent, false))

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val key = items[position]
        holder.textView.checkMarkDrawable = null
        holder.textView.text = if (position == picked) "⇅  ${labels[key] ?: key}" else "${position + 1}.  ${labels[key] ?: key}"
        holder.textView.isChecked = position == picked
        holder.itemView.isActivated = position == picked
    }

    override fun getItemCount() = items.size
}
