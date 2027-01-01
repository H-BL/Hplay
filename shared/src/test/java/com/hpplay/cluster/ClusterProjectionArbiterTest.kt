package com.hpplay.cluster

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ClusterProjectionArbiterTest {
    private var now = 10_000L
    private val arbiter = ClusterSourceLeaseArbiter { now }

    @Test fun noLeaseIsNativeWithoutAnOwner() {
        assertEquals(ClusterArbitration(), arbiter.poll())
        assertEquals(ClusterProjectionMode.NATIVE, arbiter.poll().mode)
        assertNull(arbiter.poll().sourceId)
    }

    @Test fun ultraPreemptsNavigationAndReleaseFallsBackToStillLiveNavigation() {
        assertEquals(ClusterArbitration(ClusterProjectionMode.NAVCAST, "AMAP", 1), arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP"))
        assertEquals(ClusterArbitration(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 2), arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA"))
        assertEquals(ClusterArbitration(ClusterProjectionMode.NAVCAST, "AMAP", 3), arbiter.release("CARPLAY_ULTRA"))
        assertEquals(ClusterArbitration(ClusterProjectionMode.NATIVE, null, 4), arbiter.release("AMAP"))
    }

    @Test fun renewingTheSelectedSourceKeepsGenerationStable() {
        val first = arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 2_000)
        now += 1_000
        val renewed = arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 2_000)
        assertEquals(first, renewed)
        now += 1_999
        assertEquals(ClusterProjectionMode.ULTRA, arbiter.poll().mode)
    }

    @Test fun expiryHappensAtTheLeaseBoundary() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 1_000)
        now += 999
        assertEquals(ClusterProjectionMode.NAVCAST, arbiter.poll().mode)
        now += 1
        assertEquals(ClusterArbitration(ClusterProjectionMode.NATIVE, null, 2), arbiter.poll())
    }

    @Test fun expiredUltraRevealsNavigationThatRenewedItsLease() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 5_000)
        arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 1_000)
        now += 1_000
        assertEquals(ClusterArbitration(ClusterProjectionMode.NAVCAST, "AMAP", 3), arbiter.poll())
    }

    @Test fun newerLeaseOfSameModeReplacesOldOwnerAndOldExpiryCannotEndIt() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "OLD_NAV", 1_000)
        now += 100
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "NEW_NAV", 1_200)
        now += 1_000 // old lease would have expired; replacement expires at 11_300
        val current = arbiter.poll()
        assertEquals(ClusterProjectionMode.NAVCAST, current.mode)
        assertEquals("NEW_NAV", current.sourceId)
        now += 200
        assertEquals(ClusterProjectionMode.NATIVE, arbiter.poll().mode)
    }

    @Test fun sameModeRequestRenewsInsteadOfReplacingItsOwnLease() {
        val original = arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 5_000)
        now += 4_000
        assertEquals(original, arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 1_000))
        assertEquals(ClusterProjectionMode.NAVCAST, arbiter.poll().mode)
    }

    @Test fun timeoutAndReleaseOfAnInactiveLowerLeaseDoNotChangeSelection() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 1_000)
        val ultra = arbiter.acquire(ClusterProjectionMode.ULTRA, "CARPLAY_ULTRA", 5_000)
        now += 1_000
        assertEquals(ultra, arbiter.poll())
        assertEquals(ultra, arbiter.release("AMAP"))
        assertEquals(ClusterProjectionMode.ULTRA, arbiter.poll().mode)
    }

    @Test fun aSourceCanReplaceItsOwnModeAndReleaseRestoresNative() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "SAME", 5_000)
        val changed = arbiter.acquire(ClusterProjectionMode.ULTRA, "SAME", 5_000)
        assertEquals(ClusterProjectionMode.ULTRA, changed.mode)
        assertEquals("SAME", changed.sourceId)
        assertEquals(ClusterProjectionMode.NATIVE, arbiter.release("SAME").mode)
    }

    @Test fun outputStatesAndInvalidSourcesCannotBeAcquired() {
        arbiter.acquire(ClusterProjectionMode.NAVCAST, "AMAP", 5_000)
        val before = arbiter.poll()
        for (mode in listOf(ClusterProjectionMode.NATIVE, ClusterProjectionMode.FALLBACK)) {
            assertThrows(IllegalArgumentException::class.java) { arbiter.acquire(mode, "X") }
        }
        for (source in listOf("", "   ", "x".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) { arbiter.acquire(ClusterProjectionMode.ULTRA, source) }
        }
        assertThrows(IllegalArgumentException::class.java) { arbiter.acquire(ClusterProjectionMode.ULTRA, "X", 999) }
        assertEquals(before, arbiter.poll())
    }
}
