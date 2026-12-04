package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.RadioButton
import android.widget.TextView
import androidx.core.view.allViews
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.ExternalResource
import java.io.File

class IsolatedQualitySettings : ExternalResource() {
    private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext.appearancePreferences()
    private fun isVideo(key: String) = key.startsWith("video_output.") || key == "video_processing_mode"
    private var saved = emptyMap<String, String>()

    override fun before() {
        saved = prefs.all.filterKeys(::isVideo).mapValues { it.value as String }
        prefs.edit().apply { saved.keys.forEach(::remove) }.apply()
    }

    override fun after() {
        prefs.edit().apply {
            prefs.all.keys.filter(::isVideo).forEach(::remove)
            saved.forEach(::putString)
        }.apply()
    }
}

class QualityRoutingTest {
    @Test fun customTargetSurvivesReopenAndNoneDisconnectsOnlyThatSource() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = "qa-routing-" + java.util.UUID.randomUUID()
        val prefs = context.getSharedPreferences(preferences, Context.MODE_PRIVATE)
        val settings = VideoQualitySettings(prefs)
        val inputs = listOf(720, 1080, 1440).map { h ->
            val source = PlaybackSource("${h}p", Uri.parse("https://example.invalid/$h"))
            QualityInput(source, "${h}p", h, h.toString(), true)
        }
        try {
            launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                var applied: Pair<QualityInput, VideoTarget?>? = null
                fun open() = screen.onActivity { host ->
                    showQualityRouting(host, inputs, inputs[0].source, settings) { input, out -> applied = input to out }
                }
                fun dialog() = WindowInspector.getGlobalWindowViews().last { root ->
                    root.allViews.any { it is RadioButton || it is EditText && it.isShown }
                }
                fun row(label: String): View = dialog().allViews.filterIsInstance<TextView>().first { it.text.toString() == label }
                fun accept() { check(dialog().findViewById<View>(android.R.id.button1).performClick()) }
                open()
                screen.onActivity {
                    row(it.getString(R.string.video_custom_size)).performClick()
                    dialog().allViews.filterIsInstance<EditText>().first().setText("1234")
                    accept()
                    assertTrue((row("1234p") as RadioButton).isChecked)
                    accept()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals("720", applied?.first?.key)
                assertEquals(VideoTarget(1234), VideoQualitySettings(prefs).target("720"))
                open()
                SystemClock.sleep(350)
                screen.onActivity {
                    assertTrue((row("1234p") as RadioButton).isChecked)
                    val root = dialog().findViewById<View>(android.R.id.content)
                    val bmp = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
                    try {
                        root.draw(Canvas(bmp))
                        File(context.cacheDir, "qa-quality-routing.png").outputStream().use { out ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                        }
                    } finally { bmp.recycle() }
                    row(it.getString(R.string.video_none)).performClick()
                    accept()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals(VideoTarget.None, settings.target("720"))
                assertNull(settings.target("1080"))
                settings.mode = VideoPreset.PowerSave
                assertTrue(VideoTarget(720) in settings.targets(1440, null, true))
                assertFalse(VideoTarget.Source in settings.targets(1440, null, true))
                settings.mode = VideoPreset.Animation
                assertTrue(VideoTarget.Source in settings.targets(1440, null, true))
                assertEquals(listOf(VideoTarget.None), settings.targets(720, null, false))
            }
        } finally { context.deleteSharedPreferences(preferences) }
    }
}
