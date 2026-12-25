package com.goodcontent.scoutyourspawn.respawn

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeathWatchPositionTest {
    @Test fun onlyCorrectDistantImpactWhenWatcherIsBackAtNativeSpawn() {
        assertTrue(watchSnappedHome(0.0, 1024.0 * 1024.0))
        assertTrue(watchSnappedHome(1.0, 256.0))
        assertFalse(watchSnappedHome(0.0, 1.0))
        assertFalse(watchSnappedHome(256.0, 0.0))
        assertFalse(watchSnappedHome(64.0, 64.0))
    }
}
