package com.snaix.pikpak

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.appcompat.widget.AppCompatImageButton
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView

internal val libraryDetailSafeInsets = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

internal class LibraryDetailLayout(context: Context, back: () -> Unit, more: (View) -> Unit) : FrameLayout(context) {
    private val scrim = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0xb0000000.toInt(), 0x54000000, Color.TRANSPARENT))
    private val loading = LoadingIndicator(context).apply {
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val loadingBadge = FrameLayout(context).apply {
        visibility = GONE
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x9005080c.toInt())
        }
        addView(loading, LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
    }
    private val header = FrameLayout(context).apply {
        id = R.id.library_detail_header
        background = scrim
        addAction(R.id.library_detail_back, Symbol.Back, R.string.drawer_back, Gravity.START) { back() }
        addAction(R.id.library_detail_more, Symbol.More, androidx.appcompat.R.string.abc_action_menu_overflow_description, Gravity.END, more)
        addView(loadingBadge, LayoutParams(context.dp(32), context.dp(32), Gravity.END or Gravity.TOP).apply {
            marginEnd = context.controlTouchSize + context.dp(8)
            topMargin = (context.controlTouchSize - context.dp(32)) / 2
        })
    }
    private var solid = false
    private var body: View? = null
    private var bottomInset = 0
    private var ordinaryTop = 0
    private var ordinaryBottom = 0
    private var artworkBehindHeader = false

    init {
        id = R.id.library_detail_screen
        setBackgroundColor(context.themeColor(android.R.attr.colorBackground))
        addView(header, LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))
        header.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) applyBodyInsets()
        }
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, windowInsets ->
            val safe = windowInsets.getInsets(libraryDetailSafeInsets)
            header.setPadding(safe.left + context.dp(14), safe.top + context.dp(6), safe.right + context.dp(14), context.dp(8))
            bottomInset = safe.bottom
            applyBodyInsets()
            windowInsets
        }
    }

    fun show(content: View) {
        body = content
        ordinaryTop = content.paddingTop
        ordinaryBottom = content.paddingBottom
        artworkBehindHeader = false
        addView(content, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        applyBodyInsets()
    }

    fun setPageTitle(title: CharSequence) {
        ViewCompat.setAccessibilityPaneTitle(this, title)
    }

    fun showLoading(message: CharSequence?) {
        if (loading.contentDescription != message) loading.contentDescription = message
        loadingBadge.showWhen(message != null)
    }

    fun detachBody() {
        val content = body ?: return
        content.setPadding(content.paddingLeft, ordinaryTop, content.paddingRight, ordinaryBottom)
        removeView(content)
        body = null
        showLoading(null)
    }

    fun showArtworkBehindHeader(show: Boolean) {
        if (artworkBehindHeader == show) return
        artworkBehindHeader = show
        applyBodyInsets()
    }

    private fun applyBodyInsets() {
        val content = body ?: return
        val top = ordinaryTop + if (artworkBehindHeader) 0 else header.height
        val bottom = ordinaryBottom + bottomInset
        if (content.paddingTop != top || content.paddingBottom != bottom) {
            content.setPadding(content.paddingLeft, top, content.paddingRight, bottom)
        }
    }

    fun updateHeader(list: RecyclerView) {
        val row = list.findViewHolderForAdapterPosition(0)?.itemView
        val artwork = row?.findViewById<View>(R.id.library_detail_artwork)
        val scrolled = if (artwork == null) list.canScrollVertically(-1) else checkNotNull(row).top + artwork.bottom <= header.height
        if (solid == scrolled) return
        solid = scrolled
        if (solid) header.setBackgroundColor(0xff14171a.toInt()) else header.background = scrim
    }

    private fun FrameLayout.addAction(id: Int, symbol: Symbol, label: Int, edge: Int, action: (View) -> Unit) {
        val button = AppCompatImageButton(context).apply {
            this.id = id
            contentDescription = context.getString(label)
            tooltipText = contentDescription
            setImageDrawable(context.icon(symbol, Color.WHITE))
            val hitPadding = (context.controlTouchSize - context.dp(24)) / 2
            setPadding(hitPadding, hitPadding, hitPadding, hitPadding)
            background = RippleDrawable(ColorStateList.valueOf(0x39ffffff), GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x6005080c)
            }, null)
            setOnClickListener { it.confirmHapticFeedback(); action(it) }
        }
        addView(button, LayoutParams(context.controlTouchSize, context.controlTouchSize, edge or Gravity.TOP))
    }
}
