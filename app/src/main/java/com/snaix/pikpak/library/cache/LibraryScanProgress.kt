package com.snaix.pikpak.library.cache

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.SeslProgressBar
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*

internal enum class LibraryScanPhase(val title: Int) {
    Files(R.string.library_scan_files), Metadata(R.string.library_scan_metadata), Details(R.string.library_scan_details),
    Portraits(R.string.library_scan_portraits);

    val isMetadata get() = this != Files
}

internal data class LibraryScanProgress(
    val filesProcessed: Int,
    val totalFiles: Int? = null,
    val resultsFound: Int = 0,
    val phase: LibraryScanPhase = LibraryScanPhase.Files,
) {
    val knownTotal: Int? get() = totalFiles?.takeIf { it >= filesProcessed }

    fun details(resources: Resources): String {
        val metadata = phase.isMetadata
        val checked = when (phase) {
            LibraryScanPhase.Portraits -> return resources.getString(R.string.library_scan_portrait_count,
                filesProcessed, totalFiles ?: filesProcessed, resultsFound)
            LibraryScanPhase.Files -> count(resources, R.plurals.library_scan_files_checked, R.plurals.library_scan_files_total)
            LibraryScanPhase.Metadata -> count(resources, R.plurals.library_scan_metadata_files_checked,
                R.plurals.library_scan_metadata_files_total)
            LibraryScanPhase.Details -> count(resources, R.plurals.library_scan_details_checked, R.plurals.library_scan_details_total)
        }
        val result = resources.getQuantityString(
            if (metadata) R.plurals.library_scan_titles_matched else R.plurals.library_scan_videos_found,
            resultsFound, resultsFound,
        )
        return resources.getString(R.string.library_scan_detail, checked, result)
    }

    private fun count(resources: Resources, withoutTotal: Int, withTotal: Int): String {
        val total = knownTotal ?: return resources.getQuantityString(withoutTotal, filesProcessed, filesProcessed)
        return resources.getQuantityString(withTotal, total, filesProcessed, total)
    }
}

internal fun SeslProgressBar.bindLibraryScan(scan: LibraryScanProgress) {
    val total = scan.knownTotal
    isIndeterminate = total == null
    if (total != null) {
        max = total.coerceAtLeast(1)
        progress = if (total == 0) 1 else scan.filesProcessed.coerceIn(0, total)
    }
}

internal data class LibraryCacheStatus(
    val running: Boolean = false,
    val clearing: Boolean = false,
    val progress: LibraryScanProgress? = null,
    val message: String? = null,
) {
    val blocksAutomaticWork get() = running || clearing
}

/** Compact entry point for the active cache run. */
internal class LibraryScanStatusView(context: Context, onOpen: () -> Unit) : LinearLayout(context) {
    private val title = context.label(size = 14f).apply {
        setTypeface(null, Typeface.BOLD)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val count = context.label(size = 12f, secondary = true).apply {
        isSingleLine = true
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        id = R.id.library_cache_details_bar
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.controlTouchSize
        setPaddingRelative(context.dp(14), context.dp(5), context.dp(12), context.dp(5))
        val ink = context.themeColor(android.R.attr.textColorPrimary)
        val surface = GradientDrawable().apply {
            cornerRadius = context.dp(24).toFloat()
            setColor(ColorUtils.blendARGB(context.raisedSurfaceColor(), context.accentColor(), 0.06f))
        }
        background = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ink, 32)), surface, null)
        addView(AppCompatImageView(context).apply {
            setImageDrawable(context.icon(Symbol.OfflineLibrary, context.accentColor()))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(context.dp(18), context.dp(18)).apply { marginEnd = context.dp(9) })
        addView(title, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        addView(count, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            marginStart = context.dp(8)
        })
        addView(AppCompatImageView(context).apply {
            setImageDrawable(context.icon(Symbol.ChevronEnd, ink)?.apply { isAutoMirrored = true })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LayoutParams(context.dp(18), context.dp(18)).apply { marginStart = context.dp(8) })
        isFocusable = true
        setOnClickListener { onOpen() }
        visibility = View.INVISIBLE
    }

    fun bind(progress: LibraryScanProgress?) {
        visibility = if (progress == null) View.INVISIBLE else View.VISIBLE
        if (progress == null) return
        val heading = context.getString(progress.phase.title)
        if (title.text != heading) title.text = heading
        val numbers = progress.knownTotal?.let {
            context.getString(R.string.library_cache_details_count, progress.filesProcessed, it)
        }.orEmpty()
        if (count.text != numbers) count.text = numbers
        count.showWhen(numbers.isNotEmpty())
        val description = context.getString(R.string.library_cache_details_open, heading)
        if (contentDescription != description) contentDescription = description
        val state = progress.details(resources)
        if (ViewCompat.getStateDescription(this) != state) ViewCompat.setStateDescription(this, state)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = Button::class.java.name
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec).coerceAtMost(context.dp(352))
        super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightMeasureSpec)
    }
}
