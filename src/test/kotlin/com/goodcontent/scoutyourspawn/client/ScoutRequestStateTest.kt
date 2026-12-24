package com.goodcontent.scoutyourspawn.client

import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket
import com.goodcontent.scoutyourspawn.network.WatchReplyGate
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ScoutRequestStateTest {
    private val offer = ScoutStatusPacket(UUID.randomUUID(), available = true, pending = false)

    @Test
    fun `immediate reply is connection bound and cannot repeat before the client handles the offer`() {
        val gate = WatchReplyGate<Any>()
        val connection = Any()
        assertFalse(gate.claim(connection, offer))
        gate.publish(connection)
        assertFalse(gate.claim(Any(), offer))
        for (other in listOf(offer.copy(available = false), offer.copy(pending = true), offer.copy(watching = true),
            offer.copy(error = "Retry"), offer.copy(location = "Cache"))) assertFalse(gate.claim(connection, other))
        assertTrue(gate.claim(connection, offer))
        gate.publish(connection)
        assertFalse(gate.claim(connection, offer))
        gate.publish(null)
        gate.publish(connection)
        assertTrue(gate.claim(connection, offer.copy(episode = UUID.randomUUID())))
        gate.publish(null)
        gate.publish(connection)
        gate.publish(null)
        assertFalse(gate.claim(connection, offer))
    }

    @Test
    fun `only a fresh offer starts watch and a missing response has a bounded wait`() {
        var now = 0L
        val state = ScoutRequestState { now }
        kotlin.test.assertFalse(state.canWatch())
        state.receive(offer)
        kotlin.test.assertTrue(state.canWatch())
        assertEquals(offer.episode, state.begin())
        kotlin.test.assertFalse(state.canWatch())
        now = 4_999_999_999L
        kotlin.test.assertFalse(state.watchTimedOut())
        now++
        kotlin.test.assertTrue(state.watchTimedOut())
        state.receive(offer.copy(available = false, error = "Use Respawn"))
        kotlin.test.assertFalse(state.canWatch())
        kotlin.test.assertFalse(state.watchTimedOut())
    }

    @Test
    fun `only the matching watch holds frames between clone and the teleport reply`() {
        val state = ScoutRequestState { 0L }
        state.receive(offer)
        val entering = state.begin()
        assertFalse(state.awaitingWatchPosition(entering)) // still looking at the death site
        state.watchCloned()
        assertTrue(state.awaitingWatchPosition(entering))
        assertFalse(state.awaitingWatchPosition(UUID.randomUUID()))
        assertFalse(state.awaitingWatchPosition(null)) // watch acknowledged, or ordinary respawn
        state.receive(offer.copy(error = "Use Respawn"))
        assertFalse(state.awaitingWatchPosition(entering))
        assertFalse(state.awaitingWatchPosition(state.begin())) // retry needs its own clone
    }

    @Test
    fun `render hold is bounded from clone independently of the request timeout`() {
        var now = 0L
        val state = ScoutRequestState { now }
        state.receive(offer)
        val entering = state.begin()
        now += 500_000_000L
        state.watchCloned()
        now += 249_999_999L
        assertTrue(state.awaitingWatchPosition(entering))
        now++
        assertFalse(state.awaitingWatchPosition(entering))
        assertFalse(state.watchTimedOut())
        assertNull(state.begin())
    }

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
