package com.snaix.pikpak

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test

class RegressionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun metadata() = metadataRegression(context)

    @Test fun settingsSync() = syncRegression(context)

    @Test fun paletteSyncKeepsLocalChangesAndNightMode() = paletteSettingsRegression(context)
}
