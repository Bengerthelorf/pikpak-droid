package com.snaix.pikpak.workspace

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import com.snaix.pikpak.R
import com.snaix.pikpak.library.ui.CornerStatusBadge
import com.snaix.pikpak.library.ui.libraryDetailSafeInsets
import com.snaix.pikpak.ui.dp
import com.snaix.pikpak.ui.showWhen

internal enum class WorkspaceStatus(val label: Int, val blocksContent: Boolean = false) {
    SignIn(R.string.session_sign_in_action, true),
    Restoring(R.string.session_restoring, true),
    Checking(R.string.session_restoring),
    Opening(R.string.ui_loading_link),
}

/** Stays above the drawer, toolbar and scrolling content. Only recovery blocks interaction. */
internal class WorkspaceStatusOverlay(context: Context, signIn: () -> Unit) : FrameLayout(context) {
    private val badge = CornerStatusBadge(context)
    private val target = FrameLayout(context).apply {
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        addView(badge, LayoutParams(context.dp(32), context.dp(32), Gravity.CENTER))
        setOnClickListener { if (isClickable) signIn() }
    }

    init {
        visibility = GONE
        addView(target, LayoutParams(context.dp(48), context.dp(48), Gravity.END or Gravity.TOP))
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val safe = insets.getInsets(libraryDetailSafeInsets)
            setPadding(safe.left + context.dp(8), safe.top + context.dp(4), safe.right + context.dp(8), safe.bottom)
            insets
        }
    }

    fun bind(page: View, status: WorkspaceStatus?) {
        isClickable = status?.blocksContent == true
        page.importantForAccessibility =
            if (isClickable) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS else IMPORTANT_FOR_ACCESSIBILITY_AUTO
        val failed = status == WorkspaceStatus.SignIn
        target.contentDescription = status?.let { context.getString(it.label) }
        target.isClickable = failed
        target.isFocusable = failed
        target.tooltipText = target.contentDescription.takeIf { failed }
        badge.failed(failed)
        showWhen(status != null)
        if (status != null) requestApplyInsets()
    }
}
