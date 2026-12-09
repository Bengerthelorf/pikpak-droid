package com.snaix.pikpak

import android.content.Intent
import android.os.SystemClock
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicit two-process QA check. The interrupt phase deliberately terminates only this QA test process. */
class LiveLibraryResumeTest {
    @Test fun resumeOnDrive() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("liveResume")
        assumeTrue(phase == "interrupt" || phase == "verify")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as DroidApplication
        require(app.packageName.endsWith(".qa") && args.getString("displayId")!!.toInt() > 0)
        launchFixtureActivity(MainActivity::class.java, Intent(app, MainActivity::class.java)) {
            it.model.signedIn && !it.model.starting && it.window.decorView.isShown
        }.use { screen ->
            val owner = screen.onActivity {
                check(it.fixtureCloudModel == null && !app.appPrivacy.state.value.locked && it.model.page == Page.Files)
                checkNotNull(it.model.playbackAccess()).owner
            }
            val journal = LibraryCheckpoint(LibraryDatabase.get(app), owner)
            if (phase == "interrupt") {
                check(journal.pending() == null)
                screen.onActivity { it.model.updateLibraryCache() }
            }
            val end = SystemClock.elapsedRealtime() + 180_000
            var signalled = false
            while (SystemClock.elapsedRealtime() < end) {
                val run = journal.pending()
                if (phase == "verify" && run == null) {
                    Log.i("LibraryResume", "checkpoint cleared on drive")
                    return
                }
                if (!signalled && run != null) {
                    val count = journal.completed(run).size
                    if (count > 0) {
                        Log.i("LibraryResume", "phase=$phase receipts=$count")
                        if (phase == "interrupt") {
                            // Hold off the final commit so even a hot, fully cached library is interrupted.
                            LibraryDatabase.get(app).transaction {
                                check(journal.pending() == run)
                                android.os.Process.killProcess(android.os.Process.myPid())
                            }
                        }
                        signalled = true
                    }
                }
                SystemClock.sleep(if (phase == "interrupt") 5L else 100L)
            }
            error("Expected QA interruption or completed recovery")
        }
    }
}
