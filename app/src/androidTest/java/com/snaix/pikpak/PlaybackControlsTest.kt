package com.snaix.pikpak

import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.ui.controlTouchSize
import com.snaix.pikpak.ui.dp
import org.junit.Assert.*
import org.junit.Test

class PlaybackControlsTest {
    @Test fun largeSeekIntervalsFitBesideTheIconOnNarrowAndWideScreens() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync {
            result = runCatching {
                val config = Configuration().apply { fontScale = 2f }
                val context = ContextThemeWrapper(instrumentation.targetContext.createConfigurationContext(config), R.style.AppTheme)
                val view = LayoutInflater.from(context).inflate(R.layout.playback_transport, FrameLayout(context), false)
                val primary = view.findViewById<LinearLayout>(R.id.playback_primary_controls)
                val secondary = view.findViewById<LinearLayout>(R.id.playback_secondary_controls)
                val intervals = listOf(androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_ffwd_with_amount)
                    .map { view.findViewById<TextView>(it).apply { text = "10" } }
                view.findViewById<View>(androidx.media3.ui.R.id.exo_fullscreen).visibility = View.VISIBLE
                for (width in listOf(284, 680, 284)) {
                    view.measure(View.MeasureSpec.makeMeasureSpec(context.dp(width), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    view.layout(0, 0, view.measuredWidth, view.measuredHeight)
                    intervals.forEach {
                        assertEquals(1, it.lineCount)
                        assertTrue(it.width >= context.controlTouchSize)
                        assertTrue(it.width - it.compoundPaddingLeft - it.compoundPaddingRight >= it.paint.measureText("10"))
                    }
                    assertTrue(primary.right <= secondary.left || primary.bottom <= secondary.top)
                    assertTrue(secondary.right <= view.width)
                }
            }
        }
        checkNotNull(result).getOrThrow()
    }
}
