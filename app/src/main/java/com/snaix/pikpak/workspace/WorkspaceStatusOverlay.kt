package com.snaix.pikpak.workspace

import android.content.Context
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import com.snaix.pikpak.R
import com.snaix.pikpak.library.ui.CornerStatusBadge
import com.snaix.pikpak.library.ui.libraryDetailSafeInsets
import com.snaix.pikpak.ui.*

internal enum class WorkspaceStatus(val label: Int, val blocksContent: Boolean = false) {
    Restoring(R.string.session_restoring, true),
    Checking(R.string.session_checking),
    Index(R.string.library_index_checking),
    Opening(R.string.ui_loading_link),
}

/** Recovery owns the whole surface. Routine checks and link resolution never intercept taps. */
internal class WorkspaceStatusOverlay(context: Context) : FrameLayout(context) {
    private val badge = CornerStatusBadge(context)
    private val restoring = context.row().apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        background = context.themedCardBackground()
        setPadding(context.dp(18), context.dp(12), context.dp(18), context.dp(12))
        addView(LoadingIndicator(context), LinearLayout.LayoutParams(context.dp(20), context.dp(20)))
        addView(context.label(context.getString(R.string.session_restoring), 15f),
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = context.dp(12) })
    }
    private var current: WorkspaceStatus? = null
    private val scrim = ColorUtils.setAlphaComponent(context.themeColor(android.R.attr.colorBackground), 205)

    init {
        visibility = GONE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        addView(badge, LayoutParams(context.dp(32), context.dp(32), Gravity.END or Gravity.TOP))
        addView(restoring, LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
            bottomMargin = context.dp(48)
        })
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val safe = insets.getInsets(libraryDetailSafeInsets)
            setPadding(safe.left + context.dp(16), safe.top + context.dp(12), safe.right + context.dp(16), safe.bottom + context.dp(12))
            insets
        }
    }

    fun bind(page: View, status: WorkspaceStatus?) {
        val blocked = status?.blocksContent == true
        page.importantForAccessibility =
            if (blocked) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (status == current) return
        current = status
        isClickable = blocked
        setBackgroundColor(if (blocked) scrim else android.graphics.Color.TRANSPARENT)
        badge.showWhen(!blocked)
        badge.contentDescription = status?.let { context.getString(it.label) }
        restoring.showWhen(status == WorkspaceStatus.Restoring)
        showWhen(status != null)
        if (status != null) requestApplyInsets()
    }
}
