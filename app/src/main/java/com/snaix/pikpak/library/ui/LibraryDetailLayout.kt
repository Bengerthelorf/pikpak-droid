package com.snaix.pikpak.library.ui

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
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.appcompat.widget.AppCompatImageButton
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.R
import com.snaix.pikpak.ui.*
import dev.oneuiproject.oneui.layout.ToolbarLayout

internal val libraryDetailSafeInsets = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()

internal class LibraryDetailLayout(
    context: Context, private val back: () -> Unit, private val more: (View) -> Unit,
) : FrameLayout(context) {
    private val scrim = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
        intArrayOf(0x66000000, 0x23000000, Color.TRANSPARENT))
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
    private var standard: ToolbarLayout? = null
    private var standardLoading: LoadingIndicator? = null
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
        addView(content, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
        applyBodyInsets()
    }

    fun setPageTitle(title: CharSequence) {
        ViewCompat.setAccessibilityPaneTitle(this, title)
    }

    fun showLoading(message: CharSequence?) {
        loadingBadge.contentDescription = message
        loadingBadge.showWhen(message != null)
        standardLoading?.let {
            it.contentDescription = message
            it.showWhen(message != null)
        }
    }

    private fun standardToolbar() = ToolbarLayout(context).apply {
        showBackButton(back)
        isExpandable = true
        val config = resources.configuration
        setExpanded(config.screenHeightDp >= 600 && config.fontScale <= 1.3f, false)
        val size = context.controlTouchSize
        val options = context.borderlessIconButton(Symbol.More).apply {
            contentDescription = context.getString(androidx.appcompat.R.string.abc_action_menu_overflow_description)
            tooltipText = contentDescription
            setImageDrawable(context.toolbarIcon(Symbol.More))
            setOnClickListener(more)
        }
        toolbar.addView(options, Toolbar.LayoutParams(size, size, Gravity.END or Gravity.CENTER_VERTICAL))
        standardLoading = LoadingIndicator(context).apply {
            visibility = GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            val side = context.dp(24)
            toolbar.addView(this, Toolbar.LayoutParams(side, side, Gravity.END or Gravity.CENTER_VERTICAL))
        }
    }

    /** A text-only work uses the same collapsible One UI toolbar as the rest of the library. */
    fun bindHeader(hero: LibraryHero?) {
        val content = body ?: return
        val plain = hero != null && !hero.hasArtwork
        header.showWhen(!plain)
        artworkBehindHeader = hero?.hasArtwork == true
        if (plain) {
            val layout = standard ?: standardToolbar().also {
                standard = it
                addView(it, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            layout.setTitle(checkNotNull(hero).title)
            layout.setSubtitle(hero.subtitle.takeIf(String::isNotBlank))
            layout.showWhen(true)
            if (content.parent === this) {
                removeView(content)
                content.setPadding(content.paddingLeft, ordinaryTop, content.paddingRight, ordinaryBottom)
                layout.addView(content, ToolbarLayout.ToolbarLayoutParams(MATCH_PARENT, MATCH_PARENT))
                ViewCompat.requestApplyInsets(layout)
            }
        } else {
            standard?.showWhen(false)
            if (content.parent !== this) {
                (content.parent as? ViewGroup)?.removeView(content)
                addView(content, 0, LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
            applyBodyInsets()
        }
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
        if (content.parent !== this) return
        val top = ordinaryTop + if (artworkBehindHeader) 0 else header.height
        val bottom = ordinaryBottom + bottomInset
        if (content.paddingTop != top || content.paddingBottom != bottom) {
            content.setPadding(content.paddingLeft, top, content.paddingRight, bottom)
        }
    }

    fun updateHeader(list: RecyclerView, dy: Int = 0) {
        val row = list.findViewHolderForAdapterPosition(0)?.itemView
        val artwork = row?.findViewById<View>(R.id.library_detail_artwork)
        val offset = if (artwork != null) row.top + artwork.bottom
            else if (list.canScrollVertically(-1)) (shadeStart - dy).coerceAtLeast(-shadeLength) else 0
        if (shadeStart != offset) {
            shadeStart = offset
            if (shade.shader != null) updateShadePosition()
        }
    }

    private fun FrameLayout.addAction(id: Int, symbol: Symbol, label: Int, edge: Int, action: (View) -> Unit) {
        val button = context.artworkButton(symbol, label, action).apply { this.id = id }
        addView(button, LayoutParams(context.controlTouchSize, context.controlTouchSize, edge or Gravity.TOP))
    }
}

internal fun Context.artworkButton(symbol: Symbol, label: Int, action: (View) -> Unit) = AppCompatImageButton(this).apply {
    contentDescription = context.getString(label)
    tooltipText = contentDescription
    setImageDrawable(context.icon(symbol, Color.WHITE))
    val hitPadding = (context.controlTouchSize - context.dp(24)) / 2
    setPadding(hitPadding, hitPadding, hitPadding, hitPadding)
    background = RippleDrawable(ColorStateList.valueOf(0x39ffffff), GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(0x8805080c.toInt())
    }, null)
    setOnClickListener { action(it) }
}

/** A compact SESL indicator for non-blocking work. */
internal class CornerStatusBadge(context: Context) : FrameLayout(context) {
    private val spinner = LoadingIndicator(context).apply {
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
    }
    init {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0x9005080c.toInt())
        }
        addView(spinner, LayoutParams(context.dp(20), context.dp(20), Gravity.CENTER))
    }
}
