package com.snaix.pikpak

import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatImageButton

internal class FolderPathBar(context: Context, onUp: () -> Unit) : LinearLayout(context) {
    private val breadcrumb = context.label(size = 14f, secondary = true).apply {
        setSingleLine()
        ellipsize = TextUtils.TruncateAt.START
    }
    private val up = AppCompatImageButton(context).apply {
        setImageDrawable(context.icon(Symbol.Back, breadcrumb.currentTextColor)?.apply { isAutoMirrored = true })
        contentDescription = context.getString(R.string.ui_up_one_level)
        tooltipText = contentDescription
        selectableBackground(borderless = true)
        setOnClickListener { onUp() }
    }

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(up, LayoutParams(context.controlTouchSize, context.controlTouchSize))
        addView(breadcrumb, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }

    fun display(path: List<String>, showRoot: Boolean = true) {
        breadcrumb.text = path.joinToString(" / ")
        up.showWhen(path.size > 1)
        showWhen(showRoot || path.size > 1)
    }
}

internal class LoadingMessage(context: Context) : LinearLayout(context) {
    private val indicator = LoadingIndicator(context)
    private val label = context.label(size = 14f).apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }

    init {
        gravity = Gravity.CENTER_VERTICAL
        addView(indicator, LayoutParams(context.dp(22), context.dp(22)).apply { marginEnd = context.dp(8) })
        addView(label, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
    }

    fun display(message: CharSequence?, loading: Boolean = false) {
        label.text = message
        indicator.showWhen(loading)
        showWhen(message != null)
    }

}
