package com.snaix.pikpak

import android.animation.ValueAnimator
import android.view.View
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback

internal abstract class PreviewBackCallback(private val previewView: () -> View) : OnBackPressedCallback(false) {
    final override fun handleOnBackStarted(backEvent: BackEventCompat) = handleOnBackProgressed(backEvent)

    final override fun handleOnBackProgressed(backEvent: BackEventCompat) {
        previewView().previewBackGesture(backEvent.progress, backEvent.swipeEdge == BackEventCompat.EDGE_RIGHT)
    }

    final override fun handleOnBackCancelled() = restorePreview()

    protected fun restorePreview(animate: Boolean = true) = previewView().restoreBackGesture(animate)
}

internal fun View.previewBackGesture(progress: Float, fromRight: Boolean) {
    if (!ValueAnimator.areAnimatorsEnabled()) return
    animate().cancel()
    val direction = if (fromRight) -1 else 1
    val fraction = progress.coerceIn(0f, 1f)
    translationX = direction * context.dp(12) * fraction
    scaleX = 1f - 0.05f * fraction
    scaleY = scaleX
}

internal fun View.restoreBackGesture(animate: Boolean = true) {
    if (animate) {
        animate().translationX(0f).scaleX(1f).scaleY(1f).setDuration(160).start()
    } else {
        animate().cancel()
        translationX = 0f
        scaleX = 1f
        scaleY = 1f
    }
}
