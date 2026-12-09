package com.snaix.pikpak

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Shader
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
    private val loadingBadge = CornerStatusBadge(context).apply { visibility = GONE }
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
    private var artworkKey: LibraryHeroArtworkKey? = null
    private var artworkColors: LibraryDetailColors? = null
    private val shadeLength = context.dp(410)
    private var shadeStart = 0
    private val shade = Paint()
    private val shadeMatrix = Matrix()

    init {
        id = R.id.library_detail_screen
        setWillNotDraw(false)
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
        solid = false
        updateHeaderColor()
        addView(content, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        applyBodyInsets()
    }

    fun setPageTitle(title: CharSequence) {
        ViewCompat.setAccessibilityPaneTitle(this, title)
    }

    fun showLoading(message: CharSequence?) {
        loadingBadge.contentDescription = message
        loadingBadge.showWhen(message != null)
    }

    fun detachBody() {
        expectArtwork(null)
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

    fun expectArtwork(key: LibraryHeroArtworkKey?) {
        if (artworkKey == key) return
        artworkKey = key
        shadeStart = 0
        applyColors(null)
    }

    fun setArtworkColors(key: LibraryHeroArtworkKey, colors: LibraryDetailColors?) {
        if (artworkKey == key) applyColors(colors)
    }

    private fun applyColors(colors: LibraryDetailColors?) {
        if (artworkColors == colors) return
        artworkColors = colors
        shade.shader = colors?.let {
            LinearGradient(0f, 0f, 0f, shadeLength.toFloat(), it.surface, it.bottom, Shader.TileMode.CLAMP)
        }
        updateShadePosition()
        updateHeaderColor()
    }

    private fun updateShadePosition() {
        shadeMatrix.setTranslate(0f, shadeStart.toFloat())
        shade.shader?.setLocalMatrix(shadeMatrix)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (shade.shader != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), shade)
    }

    private fun applyBodyInsets() {
        val content = body ?: return
        val top = ordinaryTop + if (artworkBehindHeader) 0 else header.height
        val bottom = ordinaryBottom + bottomInset
        if (content.paddingTop != top || content.paddingBottom != bottom) {
            content.setPadding(content.paddingLeft, top, content.paddingRight, bottom)
        }
    }

    fun updateHeader(list: RecyclerView, dy: Int = 0) {
        val row = list.findViewHolderForAdapterPosition(0)?.itemView
        val artwork = row?.findViewById<View>(R.id.library_detail_artwork)
        val offset = if (artwork != null && row != null) row.top + artwork.bottom
            else if (list.canScrollVertically(-1)) (shadeStart - dy).coerceAtLeast(-shadeLength) else 0
        if (shadeStart != offset) {
            shadeStart = offset
            if (shade.shader != null) updateShadePosition()
        }
        val scrolled = if (artwork == null) list.canScrollVertically(-1) else offset <= header.height
        if (solid == scrolled) return
        solid = scrolled
        updateHeaderColor()
    }

    private fun updateHeaderColor() {
        if (solid) header.setBackgroundColor(artworkColors?.header ?: 0xff14171a.toInt())
        else header.background = scrim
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
            setOnClickListener { action(it) }
        }
        addView(button, LayoutParams(context.controlTouchSize, context.controlTouchSize, edge or Gravity.TOP))
    }
}

/** Same size, contrast and SESL indicator for playback and account recovery. */
internal class CornerStatusBadge(context: Context) : FrameLayout(context) {
    private val spinner = LoadingIndicator(context).apply {
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
    }
    private val warning = android.widget.ImageView(context).apply {
        setImageResource(R.drawable.ic_session_warning)
        visibility = GONE
    }

    init {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x9005080c.toInt())
        }
        addView(spinner, LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
        addView(warning, LayoutParams(context.dp(24), context.dp(24), Gravity.CENTER))
    }

    fun failed(value: Boolean) {
        spinner.showWhen(!value)
        warning.showWhen(value)
    }
}
