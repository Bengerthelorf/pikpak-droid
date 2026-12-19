package com.snaix.pikpak.drive

import android.content.Context
import android.text.TextUtils
import androidx.appcompat.widget.AppCompatTextView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*

/** Use the first line normally and middle-ellipsize only the overflowing last line.
 * Android's multiline END truncation hides the extension, often the only difference between files. */
internal class FileNameLabel(context: Context) : AppCompatTextView(context) {
    private var original = ""
    private var preserveEnd = false
    private var measuredFor = -1
    private val favorite by lazy {
        context.icon(Symbol.Star, context.accentColor())?.apply {
            val size = context.dp(16)
            setBounds(0, 0, size, size)
        }
    }

    init {
        context.contentTextColors()?.let(::setTextColor)
        compoundDrawablePadding = context.dp(4)
        ellipsize = TextUtils.TruncateAt.END
    }

    fun bindName(value: String, fileName: Boolean, starred: Boolean = false) {
        setCompoundDrawablesRelative(if (starred) favorite else null, null, null, null)
        original = value
        preserveEnd = fileName && value.lastIndexOf('.').let { it > 0 && value.length - it in 2..12 }
        measuredFor = -1
        text = value
        contentDescription = if (starred) context.getString(R.string.ui_favorite_name, value)
            else value.takeIf { preserveEnd }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec) - compoundPaddingStart - compoundPaddingEnd
        val check = preserveEnd && width > 0 && width != measuredFor
        if (check && text != original) text = original
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (!check) return
        measuredFor = width
        val lines = layout ?: return
        if (lines.lineCount != 2 || lines.getEllipsisCount(1) == 0) return
        val split = lines.getLineStart(1)
        val tail = original.substring(split).replace('\n', ' ')
        val shortened = TextUtils.ellipsize(tail, paint, (width - 1).toFloat(), TextUtils.TruncateAt.MIDDLE)
        text = TextUtils.concat(original.substring(0, split).trimEnd(), "\n", shortened)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
