package com.snaix.pikpak

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.inspector.WindowInspector
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import androidx.core.view.allViews
import androidx.core.view.doOnLayout
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.rules.ExternalResource
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class IsolatedQualitySettings : ExternalResource() {
    private val prefs get() = InstrumentationRegistry.getInstrumentation().targetContext.appearancePreferences()
    private fun isVideo(key: String) = key.startsWith("video_output.") || key == "video_processing_mode"
    private var saved = emptyMap<String, String>()
    private var frameMultiplier: Int? = null
    private var sharpen: Boolean? = null

    override fun before() {
        saved = prefs.all.filterKeys(::isVideo).mapValues { it.value as String }
        frameMultiplier = prefs.all["video_frame_multiplier"] as? Int
        sharpen = prefs.all["video_sharpen"] as? Boolean
        val cleared = prefs.edit().apply {
            saved.keys.forEach(::remove)
            remove("video_frame_multiplier")
            remove("video_sharpen")
        }.commit()
        check(cleared) { "Could not isolate video preferences" }
    }

    override fun after() {
        val restored = prefs.edit().apply {
            prefs.all.keys.filter(::isVideo).forEach(::remove)
            saved.forEach(::putString)
            frameMultiplier?.let { putInt("video_frame_multiplier", it) } ?: remove("video_frame_multiplier")
            sharpen?.let { putBoolean("video_sharpen", it) } ?: remove("video_sharpen")
        }.commit()
        check(restored) { "Could not restore video preferences before instrumentation exits" }
    }
}

class QualityRoutingTest {
    @Test fun frameChoicesStayReadableWhenTheDialogIsNarrow() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "qa-frame-layout-${java.util.UUID.randomUUID()}"
        val settings = VideoQualitySettings(context.getSharedPreferences(name, Context.MODE_PRIVATE))
        try {
            launchFixtureActivity(SettingsActivity::class.java, Intent(context, SettingsActivity::class.java)).use { screen ->
                screen.onActivity { showVideoProcessingDefaults(it, settings) {} }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                screen.onActivity { activity ->
                    val choices = WindowInspector.getGlobalWindowViews().asSequence()
                        .flatMap { it.allViews }.filterIsInstance<RadioGroup>().single()
                    val checked = choices.checkedRadioButtonId
                    fun measure(dp: Int) = choices.measure(View.MeasureSpec.makeMeasureSpec(activity.dp(dp), View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                    measure(150)
                    assertEquals(RadioGroup.VERTICAL, choices.orientation)
                    for (index in 0 until choices.childCount) {
                        val choice = choices.getChildAt(index)
                        assertEquals(activity.dp(150), choice.measuredWidth)
                        assertTrue(choice.measuredHeight >= activity.controlTouchSize)
                    }
                    measure(400)
                    assertEquals(RadioGroup.HORIZONTAL, choices.orientation)
                    assertEquals(checked, choices.checkedRadioButtonId)
                }
            }
        } finally {
            context.deleteSharedPreferences(name)
        }
    }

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
                    showQualityRouting(host, inputs, inputs[0].source, settings, { "" }, { _, _ -> "" }) { input, out ->
                        applied = input to out
                    }
                }
                fun dialog() = WindowInspector.getGlobalWindowViews().last { root ->
                    root.allViews.any { it is RadioButton || it is EditText && it.isShown }
                }
                fun row(label: String): View = dialog().allViews.filterIsInstance<TextView>().first { it.text.toString() == label }
                fun accept() { check(dialog().findViewById<View>(android.R.id.button1).performClick()) }
                open()
                val expanded = CountDownLatch(1)
                screen.onActivity {
                    val initial = dialog().allViews.filterIsInstance<RadioButton>().map { button -> button.text.toString() }.toList()
                    assertTrue(it.getString(R.string.video_suggested_size, "1080p") in initial)
                    assertFalse("2160p" in initial)
                    row(it.getString(R.string.video_more_resolutions)).performClick()
                    assertTrue(row("2160p").isShown)
                    row(it.getString(R.string.video_custom_size)).doOnLayout { expanded.countDown() }
                }
                assertTrue("Expanded resolution buttons were laid out", expanded.await(5, TimeUnit.SECONDS))
                screen.onActivity {
                    val collapse = row(it.getString(R.string.video_fewer_resolutions))
                    val custom = row(it.getString(R.string.video_custom_size))
                    assertEquals(it.dp(8), custom.top - collapse.bottom)
                    val frameChoices = dialog().allViews.filterIsInstance<RadioGroup>().single()
                    val centers = (0 until frameChoices.childCount).map { index ->
                        frameChoices.getChildAt(index).let { choice -> (choice.top + choice.bottom) / 2 }
                    }
                    assertTrue("Frame-rate choices line up vertically", centers.max() - centers.min() <= 1)
                    custom.performClick()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                screen.onActivity {
                    val field = dialog().allViews.filterIsInstance<EditText>().first()
                    val confirm = dialog().findViewById<View>(android.R.id.button1)
                    field.setText("2161")
                    assertFalse(confirm.isEnabled)
                    field.onEditorAction(EditorInfo.IME_ACTION_DONE)
                    assertTrue(field.isShown)
                    field.setText("1234")
                    assertTrue(confirm.isEnabled)
                    field.onEditorAction(EditorInfo.IME_ACTION_DONE)
                    assertTrue((row("1234p") as RadioButton).isChecked)
                    val doubleRate = dialog().allViews.filterIsInstance<RadioButton>()
                        .single { button -> button.contentDescription == it.frameInterpolationLabel(2) }
                    doubleRate.performClick()
                    assertTrue(doubleRate.isChecked)
                    assertEquals(1, settings.frameMultiplier)
                    accept()
                }
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                assertEquals("720", applied?.first?.key)
                assertEquals(VideoTarget(1234), VideoQualitySettings(prefs).target("720"))
                assertEquals(2, settings.frameMultiplier)
                open()
                SystemClock.sleep(350)
                screen.onActivity {
                    val target = row("1234p") as RadioButton
                    assertTrue(target.isChecked)
                    assertRoutingAccent(target)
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
                assertEquals(2, settings.frameMultiplier)
                assertNull(settings.target("1080"))
                assertTrue(VideoTarget(720) in VideoTarget.choices(1440, null, true))
                assertTrue(VideoTarget.Source in VideoTarget.choices(1440, null, true))
                assertEquals(listOf(VideoTarget.None), VideoTarget.choices(720, null, false))
                prefs.edit().putString("video_processing_mode", "Efficient").apply()
                assertEquals(VideoPreset.PowerSave, settings.mode)
                prefs.edit().putString("video_processing_mode", "Balanced").apply()
                assertEquals(VideoPreset.Auto, settings.mode)
            }
        } finally { context.deleteSharedPreferences(preferences) }
    }

}

internal fun assertRoutingAccent(target: RadioButton) {
    val expected = assertUsesOneUiAccent(target.context)
    assertEquals(expected, target.buttonTintList?.getColorForState(target.drawableState, 0))
    val columns = (target.parent as View).parent as View
    val bitmap = Bitmap.createBitmap(columns.width, columns.height, Bitmap.Config.ARGB_8888)
    try {
        columns.draw(Canvas(bitmap))
        val center = columns.width / 2
        assertTrue("The routing curve uses the selected control's One UI accent",
            (0 until columns.height).any { y -> bitmap.getPixel(center, y) == expected })
    } finally { bitmap.recycle() }
}
