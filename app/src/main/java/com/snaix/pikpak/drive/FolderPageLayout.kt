package com.snaix.pikpak.drive

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.core.view.doOnPreDraw
import androidx.recyclerview.widget.RecyclerView
import com.snaix.pikpak.workspace.Page
import com.snaix.pikpak.workspace.WorkspaceLocation
import kotlin.math.abs
import kotlin.math.roundToLong

/** The child moves across the full width, revealing its parent a short distance behind it. */
internal class FolderPageLayout(context: Context, attrs: AttributeSet) : FrameLayout(context, attrs) {
    private var outgoing: View? = null
    private var outgoingRoute: WorkspaceLocation? = null
    private var outgoingImportance = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var outgoingFocusability = FOCUS_AFTER_DESCENDANTS
    private var previewImportance = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    private var previewFocusability = FOCUS_AFTER_DESCENDANTS
    private var incoming: View? = null
    private var entering = false
    private var backHeader: DriveBackHeader? = null
    private var previewTarget: WorkspaceLocation? = null
    private var swipeDirection: Float? = null
    private var childOffset = 0f
    private var animator: ValueAnimator? = null
    private val easing = PathInterpolator(0.2f, 0f, 0.2f, 1f)
    var onPreviewInterrupted: () -> Unit = {}
    var retainOnDetach: (View) -> Boolean = { false }

    fun navigate(
        from: WorkspaceLocation?,
        to: WorkspaceLocation,
        animate: Boolean,
        replaceContent: Boolean,
        header: () -> DriveBackHeader? = { null },
        createPage: () -> View,
    ) {
        val fromPreview = previewTarget == to
        val destination = if (fromPreview) createPage() else null
        if (destination != null && destination === incoming) {
            stopAnimation()
            previewTarget = null
            destination.importantForAccessibility = previewImportance
            if (destination is RecyclerView) destination.descendantFocusability = previewFocusability
            outgoing?.let(::markOutgoing)
            if (animate && canAnimatePage()) animateTo(1f) else settle()
            return
        }
        val forward = when {
            from == null -> null
            fromPreview || from.parent == to || from.returnTo == to -> false
            from.page != Page.Tasks && to.parent == from &&
                (to.folder != null || to.page == Page.SharedFiles) -> true
            else -> null
        }
        // Back during a push (or tapping the same child during a pop) starts at the visible edge.
        val reversing = outgoingRoute == to && forward != null && forward != entering
        val start = if (fromPreview || reversing) childOffset
            else if (forward == true) 1f else 0f
        val direction = swipeDirection.takeIf { fromPreview || reversing }
        settle()
        val old = getChildAt(0)
        val target = if (forward == true) 0f else 1f
        if (forward == null || !animate || !canAnimatePage() || start == target) {
            if (replaceContent) {
                discard(old)
                addView(destination ?: createPage())
            }
            return
        }

        // Toolbar Up and devices that only send a commit use the same breadcrumb transition.
        val returningHeader = if (!forward && !reversing) header() else null
        val next = destination ?: createPage()
        if (next === old) return
        backHeader = returningHeader
        markOutgoing(old)
        addView(next, if (forward) 1 else 0)
        outgoing = old
        outgoingRoute = from
        incoming = next
        entering = forward
        swipeDirection = direction
        position(start)
        next.doOnPreDraw {
            if (outgoing === old && incoming === next && previewTarget == null) animateTo(target)
        }
    }

    private fun markOutgoing(view: View) {
        if (view is RecyclerView) {
            view.stopScroll()
            view.id = View.NO_ID
            outgoingFocusability = view.descendantFocusability
            view.descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        }
        view.clearFocus()
        outgoingImportance = view.importantForAccessibility
        view.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun canAnimatePage() = isShown && isLaidOut && width > 0 && ValueAnimator.areAnimatorsEnabled()

    fun startBack(
        target: WorkspaceLocation,
        direction: Float,
        header: () -> DriveBackHeader?,
        createPreview: () -> RecyclerView,
    ) {
        if (!canAnimatePage()) return
        settle()
        val current = getChildAt(0)
        (current as? RecyclerView)?.stopScroll()
        backHeader = header()
        val preview = createPreview()
        preview.id = View.NO_ID
        previewImportance = preview.importantForAccessibility
        previewFocusability = preview.descendantFocusability
        preview.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        preview.descendantFocusability = FOCUS_BLOCK_DESCENDANTS
        addView(preview, 0)
        outgoing = current
        incoming = preview
        entering = false
        previewTarget = target
        swipeDirection = direction
        position(0f)
    }

    fun progressBack(progress: Float) {
        if (previewTarget != null) position(predictiveBackOffset(progress))
    }

    fun cancelBack() {
        if (previewTarget != null) animateTo(0f)
    }

    private fun animateTo(target: Float) {
        stopAnimation()
        val transition = ValueAnimator.ofFloat(childOffset, target).apply {
            duration = (300 * abs(target - childOffset)).roundToLong()
            interpolator = easing
            addUpdateListener { position(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = settle()
            })
        }
        animator = transition
        transition.start()
    }

    private val endSign get() = swipeDirection ?: if (layoutDirection == LAYOUT_DIRECTION_RTL) -1f else 1f

    private fun position(offset: Float) {
        childOffset = offset
        backHeader?.moveTo(offset)
        val distance = width * endSign
        val child = if (entering) incoming else outgoing
        val parent = if (entering) outgoing else incoming
        child?.translationX = distance * offset
        parent?.translationX = -distance * 0.28f * (1f - offset)
        invalidate()
    }

    override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
        val parentPage = if (entering) outgoing else incoming
        if (child !== parentPage) return super.drawChild(canvas, child, drawingTime)
        // The One UI lists are transparent. Clip the parent to the exposed strip so rows
        // and thumbnails from the two directories can never show through each other.
        val save = canvas.save()
        val exposed = width * childOffset
        if (endSign < 0f) canvas.clipRect(width - exposed, 0f, width.toFloat(), height.toFloat())
        else canvas.clipRect(0f, 0f, exposed, height.toFloat())
        return try { super.drawChild(canvas, child, drawingTime) } finally { canvas.restoreToCount(save) }
    }

    fun interruptPreview() {
        if (previewTarget != null) settle()
        onPreviewInterrupted()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        // A new pointer stream cannot belong to the previous system Back gesture.
        // Restore the live list before hit testing so even the first drag reaches it.
        if (previewTarget != null && event.actionMasked == MotionEvent.ACTION_DOWN) interruptPreview()
        return super.dispatchTouchEvent(event)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        if (outgoing != null && event.actionMasked == MotionEvent.ACTION_DOWN) {
            val fromStart = if (endSign < 0f) width - event.x else event.x
            val touchesChild = fromStart >= width * childOffset
            if (touchesChild != entering) return true
        }
        return super.onInterceptTouchEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (outgoing != null) position(childOffset)
    }

    private fun stopAnimation() {
        animator?.apply { removeAllListeners(); cancel() }
        animator = null
    }

    private fun discard(view: View) {
        removeView(view)
        // A retained page can be reattached without another animation (drawer navigation).
        // Its final pop offset would otherwise leave the entire list outside the viewport.
        view.translationX = 0f
        if (view is RecyclerView && !retainOnDetach(view)) view.adapter = null
    }

    fun settle() {
        stopAnimation()
        val previewing = previewTarget != null
        val header = backHeader
        backHeader = null
        header?.finish(committed = !previewing)
        val live = if (previewing) outgoing else incoming
        val discard = if (previewing) incoming else outgoing
        live?.translationX = 0f
        if (!previewing) outgoing?.let {
            it.importantForAccessibility = outgoingImportance
            if (it is RecyclerView) it.descendantFocusability = outgoingFocusability
        }
        if (previewing) (incoming as? RecyclerView)?.let {
            it.importantForAccessibility = previewImportance
            it.descendantFocusability = previewFocusability
        }
        discard?.let(::discard)
        outgoing = null
        incoming = null
        outgoingRoute = null
        previewTarget = null
        swipeDirection = null
        childOffset = 0f
    }

    override fun onDetachedFromWindow() {
        settle()
        onPreviewInterrupted()
        super.onDetachedFromWindow()
    }
}

private val backProgressEasing = PathInterpolator(0f, 0f, 0f, 1f)

private fun predictiveBackOffset(progress: Float): Float =
    .72f * backProgressEasing.getInterpolation(progress.coerceIn(0f, 1f))
