package com.snaix.pikpak

import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RecoveryDestinationTest {
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val context = instrument.targetContext

    @Test fun onlyRealLibraryCardsCountEvenWhenArtworkIsPending() {
        fun shelf(loading: Boolean) = WorkspaceRow("Films", libraryShelf = LibraryEpisodeShelf(
            "films", listOf(LibraryEpisodeCard("id", "Film", "", null, null, null, null, loading = loading)), {},
        ))
        assertFalse(shelf(true).isRecoveryContent)
        assertTrue(shelf(false).isRecoveryContent)
        assertFalse(WorkspaceRow("Loading", libraryPlaceholder = true).isRecoveryContent)
        assertFalse(WorkspaceRow("Genres", libraryGenre = LibraryGenreCard("", "", emptyList(), loading = true)).isRecoveryContent)
    }

    @Test fun emptyDriveGoesStraightToLogin() = checkFailure(false)
    @Test fun populatedDriveRetainsWarning() = checkFailure(true)

    private fun checkFailure(populated: Boolean) {
        WorkspaceFixtureApplication(context).use { app ->
            val gateway = object : Gateway {
                override fun call(operation: String, vararg args: Pair<String, Any?>): Any = when (operation) {
                    "init" -> true
                    "files" -> JSONArray().apply {
                        if (populated) put(JSONObject().put("id", "file").put("name", "Travel.mp4").put("kind", "drive#file"))
                    }
                    else -> error(operation)
                }
            }
            launchFixtureActivity(MainActivity::class.java, Intent(context, MainActivity::class.java)).use { screen ->
                val model = screen.onActivity { activity ->
                    val history = TransferHistory(app).apply { activate("recovery-test") }
                    ViewModelProvider(activity, viewModelFactory {
                        initializer { CloudModel(app, gateway, CloudPreviews { null }, history) }
                    })["recovery", CloudModel::class.java].also {
                        activity.fixtureCloudModel = it
                        activity.showFixture(it)
                    }
                }
                val deadline = SystemClock.elapsedRealtime() + 10000
                while (!screen.onActivity { activity ->
                    model.signedIn && !model.loading && activity.findViewById<ViewGroup>(R.id.workspace_list)?.childCount?.let { it > 0 } == true
                }) {
                    check(SystemClock.elapsedRealtime() < deadline)
                    SystemClock.sleep(40)
                }
                screen.onActivity { activity ->
                    activity.showRecovery(failed = true)
                    val views = activity.window.decorView.tree()
                    assertEquals(populated, views.any { it.contentDescription == context.getString(R.string.session_sign_in_action) })
                    assertEquals(!populated, views.any { it is TextView && it.text == context.getString(R.string.ui_sign_in) })
                }
                if (InstrumentationRegistry.getArguments().getString("captureRecovery") == "yes") {
                    SystemClock.sleep(500)
                    screen.onActivity { activity ->
                        val root = activity.window.decorView
                        val bitmap = android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
                        root.draw(android.graphics.Canvas(bitmap))
                        java.io.File(context.cacheDir, "recovery-$populated.png").outputStream().use {
                            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        bitmap.recycle()
                    }
                }
            }
        }
    }

    private fun View.tree(): Sequence<View> = sequence {
        yield(this@tree)
        if (this@tree is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).tree())
    }
}
