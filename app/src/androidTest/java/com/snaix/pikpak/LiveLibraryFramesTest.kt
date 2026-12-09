package com.snaix.pikpak

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import dev.oneuiproject.oneui.layout.NavDrawerLayout
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** Opt in on an unlocked, signed-in QA profile. Uses production views, account and services.
 * Measure from the actual item click handler to submission of a frame containing an enabled target.
 * No sleeps or host round trips are included between the click and the frame callback.
 */
class LiveLibraryFramesTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }
    private fun View.visible() = isShown && isEnabled && getGlobalVisibleRect(Rect())
    private fun waitFor(label: String, check: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < end) {
            var ready = false
            instrument.runOnMainSync { ready = check() }
            if (ready) return
            SystemClock.sleep(30)
        }
        error("Timed out waiting for $label")
    }

    @Test fun measure() {
        assumeTrue(args.getString("liveFrames") == "yes" && android.os.Build.VERSION.SDK_INT >= 29)
        val app = instrument.targetContext.applicationContext as DroidApplication
        require(app.packageName.endsWith(".qa") && args.getString("displayId")!!.toInt() > 0)
        val title = requireNotNull(args.getString("card"))
        var detail: LibraryDetailActivity? = null
        val detailFrame = AtomicLong()
        val homeFrame = AtomicLong()
        val fullFrame = AtomicLong()
        fun View.card() = tree().firstOrNull {
            it.isClickable && it.contentDescription?.startsWith(title) == true && it.visible()
        }
        fun View.mark(counter: AtomicLong) {
            if (counter.compareAndSet(0, -1)) viewTreeObserver.registerFrameCommitCallback {
                counter.set(SystemClock.elapsedRealtimeNanos())
            }
        }
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, state: Bundle?) {
                val root = activity.window.decorView
                if (activity is LibraryDetailActivity) {
                    detail = activity
                    root.viewTreeObserver.addOnPreDrawListener {
                        if (detailFrame.get() == 0L && root.tree().any { it is Button && it.isClickable &&
                                it.visible() && it.text.isNotBlank() }) root.mark(detailFrame)
                        true
                    }
                }
            }
            override fun onActivityStarted(activity: Activity) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        }
        app.registerActivityLifecycleCallbacks(callbacks)
        try {
            launchFixtureActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)) {
                it.model.signedIn && !it.model.starting && it.window.decorView.isShown
            }.use { screen ->
                val main = screen.onActivity { it }
                check(main.fixtureCloudModel == null && !app.appPrivacy.state.value.locked)
                val root = main.window.decorView
                instrument.runOnMainSync {
                    root.viewTreeObserver.addOnPreDrawListener {
                        if (main.model.page == Page.Library && root.card() != null) {
                            root.mark(homeFrame)
                            if (main.model.library != null) root.mark(fullFrame)
                        }
                        true
                    }
                }
                repeat(args.getString("runs")?.toInt() ?: 3) { index ->
                    instrument.runOnMainSync { main.model.open(Page.Files) }
                    waitFor("drive") { main.model.page == Page.Files && !main.model.loading }
                    instrument.runOnMainSync { root.tree().filterIsInstance<NavDrawerLayout>().first().setDrawerOpen(true) }
                    SystemClock.sleep(450)
                    var start = 0L
                    waitFor("library drawer item") {
                        val label = main.getString(Page.Library.titleRes)
                        val item = root.tree().firstOrNull { it is TextView && it.text.toString() == label && it.visible() }
                            ?: return@waitFor false
                        val target = generateSequence(item) { it.parent as? View }.first { it.isClickable }
                        homeFrame.set(0)
                        fullFrame.set(0)
                        start = SystemClock.elapsedRealtimeNanos()
                        target.performClick()
                    }
                    val immediate = args.getString("immediate") == "yes" && index == 0
                    waitFor("visible card and hydrated library") {
                        homeFrame.get() > 0 && (immediate || fullFrame.get() > 0)
                    }
                    val ready = fullFrame.get().takeIf { it > 0 }?.let { (it-start)/1e6 }
                    Log.i("LibraryFrames", "run=$index cardMs=${(homeFrame.get()-start)/1e6} readyMs=$ready")
                    if (!immediate) SystemClock.sleep(500)
                    instrument.runOnMainSync {
                        detailFrame.set(0)
                        val card = checkNotNull(root.card())
                        start = SystemClock.elapsedRealtimeNanos()
                        check(card.performClick())
                    }
                    waitFor("detail play button") { detailFrame.get() > 0 }
                    Log.i("LibraryFrames", "run=$index detailMs=${(detailFrame.get()-start)/1e6}")
                    SystemClock.sleep(450)
                    instrument.runOnMainSync { checkNotNull(detail).onBackPressedDispatcher.onBackPressed() }
                    waitFor("return") { main.hasWindowFocus() && main.model.location.libraryFileId == null }
                }
                // Appearance only. This does not expire the account or substitute a login response.
                if (args.getString("badgePreview") == "yes") {
                    for (failed in listOf(false, true)) {
                        instrument.runOnMainSync { main.showRecovery(failed) }
                        SystemClock.sleep(600)
                        val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
                        val done = java.util.concurrent.CountDownLatch(1)
                        android.view.PixelCopy.request(main.window, bitmap, { result ->
                            if (result == android.view.PixelCopy.SUCCESS) done.countDown()
                        }, android.os.Handler(android.os.Looper.getMainLooper()))
                        check(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
                        java.io.File(app.cacheDir, "badge-$failed.png").outputStream().use {
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        bitmap.recycle()
                    }
                }
            }
        } finally { app.unregisterActivityLifecycleCallbacks(callbacks) }
    }
}
