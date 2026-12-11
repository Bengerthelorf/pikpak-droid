package com.snaix.pikpak.library.ui

import com.snaix.pikpak.library.metadata.ActorPortraits
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.core.graphics.ColorUtils
import com.snaix.pikpak.ui.*
import kotlinx.coroutines.*

internal class ActorAdapter(
    private val context: Context,
    private val counts: Map<String, Int>,
    private val selected: String?,
    private val portraits: ActorPortraits?,
    private val scope: CoroutineScope,
) : BaseAdapter() {
    private val index = NameIndex.current()
    private var names = emptyList<String>()

    fun submit(items: List<String>) {
        names = items
        notifyDataSetChanged()
    }

    override fun getCount() = names.size
    override fun getItem(position: Int) = names[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val row = convertView as? Person ?: Person()
        val name = names[position]
        val section = index.label(name)
        row.bind(name, section.takeIf { position == 0 || index.label(names[position - 1]) != section })
        return row
    }

    private inner class Person : LinearLayout(this@ActorAdapter.context) {
        private val heading = context.label(size = 13f, secondary = true)
        private val initial = context.label(size = 17f).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private val photo = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        private val title = context.label()
        private val total = context.label(size = 14f, secondary = true)
        private var request: Job? = null
        private var name = ""

        init {
            orientation = VERTICAL
            val gap = context.dp(12)
            setPaddingRelative(gap, 0, gap, 0)
            heading.gravity = Gravity.CENTER_VERTICAL
            androidx.core.view.ViewCompat.setAccessibilityHeading(heading, true)
            addView(heading, -1, context.dp(32))
            addView(context.row().apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(56)
                addView(FrameLayout(context).apply {
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
                    clipToOutline = true
                    addView(initial)
                    addView(photo)
                }, context.dp(38), context.dp(38))
                title.setPaddingRelative(gap, 0, gap, 0)
                addView(title, LayoutParams(0, -2, 1f))
                addView(total)
            })
        }

        fun bind(value: String, section: String?) {
            heading.visibility = if (section == null) GONE else VISIBLE
            heading.text = section
            if (name == value) return
            name = value
            title.text = value
            isSelected = value.equals(selected, true)
            title.setTextColor(if (isSelected) context.accentColor() else initial.currentTextColor)
            title.paint.isFakeBoldText = isSelected
            total.text = counts.getValue(value).toString()
            initial.text = value.substring(0, value.offsetByCodePoints(0, 1))
            val hue = (value.hashCode() and Int.MAX_VALUE) % 360
            val color = Color.HSVToColor(floatArrayOf(hue.toFloat(), .55f, .86f))
            initial.setBackgroundColor(ColorUtils.blendARGB(context.raisedSurfaceColor(), color, .36f))
            photo.setImageDrawable(null)
            request?.cancel()
            request = null
            if (isAttachedToWindow) load()
        }

        private fun load() {
            val source = portraits ?: return
            if (request?.isActive == true) return
            val target = name
            request = scope.launch {
                suspend fun display() {
                    val image = source.load(target)
                    if (name == target && isAttachedToWindow) photo.setImageBitmap(image)
                }
                launch { display() }
                source.updates(target).collect { display() }
            }
        }

        override fun onAttachedToWindow() { super.onAttachedToWindow(); load() }
        override fun onDetachedFromWindow() {
            request?.cancel()
            request = null
            super.onDetachedFromWindow()
        }
    }
}
