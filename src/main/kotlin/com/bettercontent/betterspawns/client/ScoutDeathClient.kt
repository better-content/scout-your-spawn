package com.bettercontent.betterspawns.client

import com.bettercontent.betterdeathsdoor.client.DeathRecapOverlay
import com.bettercontent.betterdeathsdoor.client.ScoutDeathAction
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.ScoutRequestPacket
import com.bettercontent.betterspawns.network.ScoutStatusPacket
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.DeathScreen
import net.minecraft.network.chat.Component
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.eventbus.api.EventPriority
import java.util.UUID

/** An eligibility broadcast isn't a response to the player's click. */
internal class ScoutRequestState(private val nanoTime: () -> Long = System::nanoTime) {
    private var requestedAt = 0L
    var status: ScoutStatusPacket? = null
        private set

    fun receive(packet: ScoutStatusPacket) {
        val current = status
        if (current != null) {
            if (current.episode != packet.episode) return
            if (packet.available && !packet.pending && packet.error.isEmpty()) {
                if (current.error.isNotEmpty()) return // keep the rejection until retry
                if (current.pending) {
                    // A queued offer can cross the click. Only a continuing server offer,
                    // never a local timeout alone, can release an unanswered request.
                    if (nanoTime() - requestedAt < 5_000_000_000L) return
                    status = packet.copy(error = "Scout didn't finish. Retry or use Respawn.")
                    return
                }
            }
        }
        status = packet
    }

    fun begin(): UUID? {
        val current = status ?: return null
        if (!current.available || current.pending) return null
        requestedAt = nanoTime()
        status = current.copy(pending = true, error = "")
        return current.episode
    }
}

/** Optional Door UI provider. Its server status is the only source of availability. */
object ScoutDeathClient : ScoutDeathAction {
    private var registered = false
    private var requestState = ScoutRequestState()
    private val closed = LinkedHashSet<UUID>()

    fun register() {
        if (registered) return
        DeathRecapOverlay.registerScoutAction(this)
        // The death screen can be temporarily replaced (e.g. the quit confirmation).
        // Retire the episode on actual player replacement, not on a screen change.
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.Clone::class.java) {
            retireEpisode()
        }
        registered = true
    }

    fun receive(packet: ScoutStatusPacket) {
        val mc = Minecraft.getInstance()
        if (mc.player == null || !mc.player!!.isDeadOrDying || mc.level == null ||
            mc.level!!.levelData.isHardcore || packet.episode in closed) return
        requestState.receive(packet)
    }

    fun disconnected() {
        requestState = ScoutRequestState()
        closed.clear()
    }

    override fun state(screen: DeathScreen): ScoutDeathAction.State {
        val mc = Minecraft.getInstance()
        if (mc.screen !== screen || mc.player?.isDeadOrDying != true || mc.level?.levelData?.isHardcore != false) {
            return ScoutDeathAction.State.hidden()
        }
        val status = requestState.status ?: return ScoutDeathAction.State.hidden()
        val error = when {
            status.error.isNotBlank() -> Component.literal(status.error)
            status.location.isNotBlank() -> Component.literal("Your recovery cache: ${status.location}")
            else -> null
        }
        return ScoutDeathAction.State(status.available, status.pending, error)
    }

    override fun request(screen: DeathScreen) {
        if (!state(screen).available()) return
        val current = requestState.begin() ?: return
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(current))
    }

    override fun close(screen: DeathScreen) {
        if (Minecraft.getInstance().player?.isDeadOrDying != true) retireEpisode()
    }

    private fun retireEpisode() {
        requestState.status?.episode?.let {
            closed += it
            if (closed.size > 64) closed.remove(closed.first())
        }
        requestState = ScoutRequestState()
    }
}
