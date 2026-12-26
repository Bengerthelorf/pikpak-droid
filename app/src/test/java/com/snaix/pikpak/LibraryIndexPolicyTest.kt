package com.snaix.pikpak

import com.snaix.pikpak.workspace.shouldCheckLibraryIndex
import org.junit.Assert.*
import org.junit.Test

class LibraryIndexPolicyTest {
    @Test fun coldHomeChecksOnceAndHonoursBackoffAndRefresh() {
        fun check(home: Boolean = true, roots: Boolean = true, supported: Boolean = true,
            auto: Boolean = true, manual: Boolean = false, success: Long? = null, failure: Long? = null) =
            shouldCheckLibraryIndex(home, roots, supported, auto, manual, 100_000L, success, failure)
        assertTrue(check())
        assertFalse(check(home = false))
        assertFalse(check(roots = false))
        assertFalse(check(supported = false, manual = true))
        assertFalse(check(auto = false))
        assertFalse(check(success = 40_001))
        assertFalse(check(failure = 99_000))
        assertTrue(check(success = 40_000))
        assertTrue(check(auto = false, manual = true, success = 99_000))
    }
}
