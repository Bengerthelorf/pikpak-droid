package com.snaix.pikpak

import android.app.KeyguardManager
import android.app.Notification
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.view.View
import android.view.View.MeasureSpec
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import androidx.core.view.allViews
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class AppPrivacyEntryTest {
    @Test fun lockScreenSeparatesItsHeadingAndActionAndFitsLargeText() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        instrument.runOnMainSync {
            val base = instrument.targetContext
            for ((width, height, fontScale) in listOf(Triple(360, 720, 1f), Triple(280, 240, 2f))) {
                val config = Configuration(base.resources.configuration).apply {
                    setLocale(Locale.forLanguageTag("zh-Hans"))
                    this.fontScale = fontScale
                }
                val context = ContextThemeWrapper(base.createConfigurationContext(config), R.style.AppTheme)
                var clicked = false
                val screen = context.appLockScreen { clicked = true }
                screen.measure(MeasureSpec.makeMeasureSpec(context.dp(width), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(context.dp(height), MeasureSpec.EXACTLY))
                screen.layout(0, 0, screen.measuredWidth, screen.measuredHeight)
                val heading = screen.allViews.filterIsInstance<TextView>().first { it.text == context.getString(R.string.privacy_locked) }
                val action = screen.allViews.filterIsInstance<Button>().single()
                val titleBounds = Rect(0, 0, heading.width, heading.height)
                val actionBounds = Rect(0, 0, action.width, action.height)
                screen.offsetDescendantRectToMyCoords(heading, titleBounds)
                screen.offsetDescendantRectToMyCoords(action, actionBounds)
                assertTrue(ViewCompat.isAccessibilityHeading(heading))
                assertTrue(heading.textSize > action.textSize)
                assertTrue(actionBounds.top - titleBounds.bottom >= context.dp(36))
                assertTrue(action.height >= context.dp(56))
                assertTrue(action.width <= screen.width - 2 * context.dp(24))
                assertEquals(heading.text.length, heading.layout.getLineEnd(heading.lineCount - 1))
                assertEquals(action.text.length, action.layout.getLineEnd(action.lineCount - 1))
                screen.scrollTo(0, actionBounds.bottom)
                assertTrue(actionBounds.top >= screen.scrollY && actionBounds.bottom <= screen.scrollY + screen.height)
                assertTrue(action.performClick())
                assertTrue(clicked)
            }
        }
    }

    @Test fun coldShareLeavesTheCloudSessionUninitializedUntilUnlock() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as DroidApplication
        assumeTrue(InstrumentationRegistry.getArguments().getString("appLockFixture") == "true")
        assumeTrue(app.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        val privacy = app.appPrivacy
        assertFalse(privacy.state.value.enabled)
        assertNull(app.activeCloudModel)
        val shared = Intent(Intent.ACTION_SEND).setClass(app, MainActivity::class.java)
            .setType("text/plain").putExtra(Intent.EXTRA_TEXT, "https://mypikpak.com/s/fixture-share")
        instrument.runOnMainSync { assertTrue(privacy.configure(true)); privacy.lock() }
        launchFixtureActivity(MainActivity::class.java, shared, windowReady = {
            it.window.decorView.isShown && it.findViewById<View>(android.R.id.content).visibility == View.INVISIBLE
        }).use { screen ->
            try {
                screen.onActivity { activity ->
                    assertTrue(activity.appLocked)
                    assertNull(app.activeCloudModel)
                    fixtureUnlock(privacy)
                }
                instrument.waitForIdleSync()
                screen.onActivity { activity ->
                    assertFalse(activity.appLocked)
                    assertNotNull(app.activeCloudModel)
                }
            } finally {
                screen.onActivity { fixtureUnlock(privacy); assertTrue(privacy.configure(false)) }
            }
        }
    }

    @Test fun lockedSettingsDefersItsDestinationAndNotificationsHideDetail() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val app = instrument.targetContext.applicationContext as DroidApplication
        assumeTrue(InstrumentationRegistry.getArguments().getString("appLockFixture") == "true")
        assumeTrue(app.getSystemService(KeyguardManager::class.java).isDeviceSecure)
        val privacy = app.appPrivacy
        assertFalse(privacy.state.value.enabled)
        val intent = settingsIntent(app, SettingsSection.Cache).setAction(Intent.ACTION_APPLICATION_PREFERENCES)
        instrument.runOnMainSync { assertTrue(privacy.configure(true)); privacy.lock() }
        launchFixtureActivity(SettingsActivity::class.java, intent, windowReady = {
            it.window.decorView.isShown && it.findViewById<View>(android.R.id.content).visibility == View.INVISIBLE
        }).use { screen ->
            try {
                screen.onActivity { activity ->
                    assertTrue(activity.appLocked)
                    assertTrue(activity.window.attributes.flags and FLAG_SECURE != 0)
                    assertNull(activity.supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences))
                    val redacted = TransferRef(TaskTab.Download, "task", "fixture").notification(
                        activity, TransferNotice("private-file", "private-progress", 25),
                    )
                    assertEquals(activity.getString(R.string.privacy_notification),
                        redacted.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                    val cache = CacheWarmupNotification.build(activity, CacheWarmupState(true, "private-folder"))
                    assertTrue(cache.actions.isNullOrEmpty())
                    assertEquals(activity.getString(R.string.privacy_notification),
                        cache.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
                    fixtureUnlock(privacy)
                }
                instrument.waitForIdleSync()
                screen.onActivity { activity ->
                    assertFalse(activity.appLocked)
                    assertEquals(View.VISIBLE, activity.findViewById<View>(android.R.id.content).visibility)
                    assertTrue(activity.supportFragmentManager.findFragmentById(R.id.workspace_settings_preferences) is CacheSettingsFragment)
                }
            } finally {
                screen.onActivity { fixtureUnlock(privacy); assertTrue(privacy.configure(false)) }
            }
        }
    }

    private fun fixtureUnlock(privacy: AppPrivacy) {
        if (privacy.state.value.locked) {
            privacy.completeChallenge(checkNotNull(privacy.beginChallenge()), verified = true)
        }
    }
}
