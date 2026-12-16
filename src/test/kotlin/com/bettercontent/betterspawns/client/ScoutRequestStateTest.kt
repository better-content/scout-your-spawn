package com.bettercontent.betterspawns.client

import com.bettercontent.betterspawns.network.ScoutStatusPacket
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScoutRequestStateTest {
    private val offer = ScoutStatusPacket(UUID.randomUUID(), available = true, pending = false)

    @Test
    fun `eligibility tick cannot undo a click or erase the reason for retry`() {
        val state = ScoutRequestState()
        assertNull(state.begin())
        state.receive(offer)
        assertEquals(offer.episode, state.begin())
        state.receive(offer)
        assertNull(state.begin())
        val retry = offer.copy(error = "Recovery check failed")
        state.receive(retry)
        state.receive(offer)
        assertEquals(retry, state.status)
        assertEquals(offer.episode, state.begin())
        assertEquals(offer.copy(pending = true), state.status)
    }

    @Test
    fun `unanswered click needs a fresh server offer to unlock retry`() {
        var now = 0L
        val state = ScoutRequestState { now }
        state.receive(offer)
        state.begin()
        now = 4_999_999_999L
        state.receive(offer)
        now++
        assertNull(state.begin())
        state.receive(offer)
        assertEquals(offer.episode, state.begin())
    }

    @Test
    fun `only the matching death can release pending and a terminal refusal cannot be retried`() {
        val state = ScoutRequestState()
        state.receive(offer)
        state.begin()
        state.receive(offer.copy(episode = UUID.randomUUID(), error = "Stale rejection"))
        assertNull(state.begin())
        val denied = offer.copy(available = false, error = "Unverified transfer")
        state.receive(denied)
        state.receive(offer)
        assertEquals(denied, state.status)
        assertNull(state.begin())
    }
}
