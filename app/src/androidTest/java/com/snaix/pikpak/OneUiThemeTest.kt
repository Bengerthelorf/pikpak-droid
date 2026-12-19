package com.snaix.pikpak

import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import androidx.test.platform.app.InstrumentationRegistry
import com.snaix.pikpak.ui.accentColor
import com.snaix.pikpak.ui.controlTouchSize
import com.snaix.pikpak.ui.primaryAction
import com.snaix.pikpak.ui.themeColor
import org.junit.Assert.*
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

class OneUiThemeTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext

    @Test fun manifestNamesTheInstalledPackagesTheme() {
        @Suppress("DEPRECATION")
        val info = app.packageManager.getApplicationInfo(app.packageName, PackageManager.GET_META_DATA)
        val name = info.metaData.getString("theming-meta")
        assertEquals("oneui_theme_meta", name)
        assertEquals(name, app.resources.getResourceEntryName(R.xml.oneui_theme_meta))
        var target: String? = null
        var includesSesl = false
        app.resources.getXml(R.xml.oneui_theme_meta).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                when (xml.name) {
                    "AppMetaData" -> target = xml.getAttributeValue(null, "TargetPackageName")
                    "Include" -> if (xml.getAttributeValue(null, "RefName") == "SESL") includesSesl = true
                }
            }
        }
        assertEquals(app.packageName, target)
        assertTrue(includesSesl)
    }

    @Test fun systemColorsFollowDayAndNight() = checkColors(R.style.AppTheme)

    @Test fun fallbackBlueAlsoAppliesToPrimaryActions() = checkColors(R.style.AppTheme_Blue)

    private fun checkColors(style: Int) {
        var result: Result<Unit>? = null
        instrumentation.runOnMainSync {
            result = runCatching {
                for (mode in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
                    val configuration = Configuration(app.resources.configuration).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                    }
                    val ctx = ContextThemeWrapper(app.createConfigurationContext(configuration), style)
                    val expected = ctx.getColor(when {
                        style == R.style.AppTheme_Blue -> R.color.app_blue
                        Build.VERSION.SDK_INT < 31 -> R.color.app_accent
                        mode == Configuration.UI_MODE_NIGHT_YES -> android.R.color.system_accent1_200
                        else -> android.R.color.system_accent1_600
                    })
                    assertEquals(expected, ctx.accentColor())
                    assertEquals(expected, ctx.themeColor(android.R.attr.colorAccent))
                    assertEquals(expected, ctx.themeColor(androidx.appcompat.R.attr.colorPrimary))
                    assertEquals(expected, ctx.themeColor(androidx.appcompat.R.attr.colorControlActivated))
                    val button = FrameLayout(ctx).primaryAction()
                    val fill = checkNotNull(button.backgroundTintList).defaultColor
                    assertEquals(expected, fill)
                    assertTrue(ColorUtils.calculateContrast(button.currentTextColor, fill) >= 4.5)
                    assertTrue(button.minHeight >= ctx.controlTouchSize)
                }
            }
        }
        checkNotNull(result).getOrThrow()
    }
}
