package com.bettercontent.betterspawns.client

import com.bettercontent.betterdeathsdoor.client.DeathRecapOverlay
import com.bettercontent.betterdeathsdoor.client.DeathSpectatorHud
import net.minecraft.client.gui.screens.Screen
import net.minecraftforge.event.TickEvent
import com.bettercontent.betterdeathsdoor.client.ScoutDeathAction
import com.bettercontent.betterspawns.network.ClassSelectorNetwork
import com.bettercontent.betterspawns.network.ScoutRequestPacket
import com.bettercontent.betterspawns.network.ScoutStatusPacket
import com.bettercontent.betterspawns.respawn.restoreWatchFlight
import net.minecraft.world.level.GameType
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.DeathScreen
import net.minecraft.network.chat.Component
import net.minecraftforge.client.event.ClientPlayerNetworkEvent
import net.minecraftforge.client.event.InputEvent
import net.minecraftforge.client.event.ScreenEvent
import org.lwjgl.glfw.GLFW
import net.minecraftforge.common.MinecraftForge
import net.minecraftforge.eventbus.api.EventPriority
import java.util.UUID

/** An eligibility broadcast isn't a response to the player's click. */
internal class ScoutRequestState(private val nanoTime: () -> Long = System::nanoTime) {
    private var requestedAt = 0L
    private var watchCloneAt: Long? = null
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

    fun canWatch(): Boolean = status?.let {
        it.available && !it.pending && it.error.isEmpty() && it.location.isEmpty()
    } == true

    fun watchTimedOut(): Boolean = status?.pending == true && nanoTime() - requestedAt >= 5_000_000_000L

    fun watchCloned() { watchCloneAt = nanoTime() }

    // The WATCH reply follows the death-site teleport. Never hold the view for the
    // full request timeout if the server stalls after the native respawn.
    fun awaitingWatchPosition(entering: UUID?): Boolean {
        val cloned = watchCloneAt ?: return false
        return entering != null && status?.episode == entering && status?.pending == true &&
            nanoTime() - cloned < 250_000_000L
    }

    fun begin(): UUID? {
        val current = status ?: return null
        if (!current.available || current.pending) return null
        watchCloneAt = null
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
    private var entering: UUID? = null
    private var watch: ScoutStatusPacket? = null
    private var releaseKey = false
    private var awaitingChoice = false
    private var heldDeath: DeathScreen? = null
    private var holdingFrame = false
    private var offerGrace = 0
    private var restoring = false
    private var shiftAtPress: Boolean? = null

    fun register() {
        if (registered) return
        DeathRecapOverlay.registerScoutAction(this)
        // The death screen can be temporarily replaced (e.g. the quit confirmation).
        // Retire the episode on actual player replacement, not on a screen change.
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.Clone::class.java) {
            if (entering != null && it.oldPlayer.level() === it.newPlayer.level()) {
                requestState.watchCloned()
            } else if (entering == null && watch == null) {
                heldDeath = null
                retireEpisode()
            }
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, ClientPlayerNetworkEvent.LoggingOut::class.java) {
            disconnected()
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.HIGHEST, false, ScreenEvent.Opening::class.java, ::opening)
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, InputEvent.Key::class.java) { event ->
            if (watch != null && event.action == GLFW.GLFW_PRESS &&
                ClientModEvents.openClassMenuKey.matches(event.key, event.scanCode)) {
                shiftAtPress = event.modifiers and GLFW.GLFW_MOD_SHIFT != 0
            }
        }
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent::class.java, ::tick)
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOWEST, false, TickEvent.RenderTickEvent::class.java, ::renderTick)
        registered = true
    }

    // In 1.20.1 Forge brackets GameRenderer.render with these events. Skip only
    // that draw: Minecraft still presents the previous target and processes packets.
    private fun renderTick(event: TickEvent.RenderTickEvent) {
        if (event.phase == TickEvent.Phase.END) {
            if (holdingFrame) {
                Minecraft.getInstance().noRender = false
                holdingFrame = false
            }
            return
        }
        if (!requestState.awaitingWatchPosition(entering)) return
        val mc = Minecraft.getInstance()
        if (!mc.noRender && mc.player != null && mc.screen == null && mc.overlay == null) {
            mc.noRender = true
            holdingFrame = true
        }
    }

    // Cancel before init/render, not after a round trip with the modal already visible.
    private fun opening(event: ScreenEvent.Opening) {
        val screen = event.newScreen as? DeathScreen ?: return
        val mc = Minecraft.getInstance()
        if (restoring || mc.level?.levelData?.isHardcore != false || mc.player == null) return
        if (watch != null) {
            event.isCanceled = true
            return
        }
        if (entering == null && (ClientModEvents.openClassMenuKey.isUnbound ||
            (mc.gameMode?.playerMode != GameType.SURVIVAL && !requestState.canWatch()) ||
            (requestState.status != null && !requestState.canWatch()))) return
        if (heldDeath == null) {
            heldDeath = screen
            // Vanilla death and the custom offer can be processed on adjacent client ticks.
            offerGrace = 3
            if (entering != null) DeathSpectatorHud.prepare(screen)
        }
        event.isCanceled = true
    }

    private fun restoreDeath(mc: Minecraft) {
        val screen = heldDeath
        heldDeath = null
        if (mc.screen is DeathScreen || mc.player?.isDeadOrDying != true) return
        restoring = true
        try { mc.setScreen(screen ?: DeathScreen(null, false)) } finally { restoring = false }
    }

    fun receive(packet: ScoutStatusPacket, requested: Boolean) {
        val mc = Minecraft.getInstance()
        // FinalDeath can send the offer before vanilla sends the death screen and health.
        if (mc.player == null || mc.level == null ||
            mc.level!!.levelData.isHardcore || packet.episode in closed) return
        if (packet.watching) {
            if (watch != null && watch?.episode != packet.episode) return
            if (watch == null) {
                DeathSpectatorHud.start(ClientModEvents.openClassMenuKey.translatedKeyMessage.string, packet.impulse)
            }
            watch = packet
            heldDeath = null
            entering = null
            awaitingChoice = false
            releaseKey = true
            return
        }
        if (watch?.episode == packet.episode) {
            watch = null
            DeathSpectatorHud.stop()
            retireEpisode()
            return
        }
        requestState.receive(packet)
        if (requested && requestState.status?.episode == packet.episode && requestState.canWatch()) {
            beginWatch(mc, alreadySent = true)
        }
        if (entering == packet.episode && (!packet.available || packet.error.isNotEmpty())) {
            entering = null
            DeathSpectatorHud.stop()
            if (!packet.available && packet.error.isEmpty()) retireEpisode()
            restoreDeath(mc)
        }
    }

    private fun beginWatch(mc: Minecraft, alreadySent: Boolean) {
        val id = requestState.begin() ?: return
        entering = id
        (heldDeath ?: mc.screen as? DeathScreen)?.let(DeathSpectatorHud::prepare)
        if (!alreadySent) ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(id, ScoutRequestPacket.Action.WATCH))
    }

    private fun tick(event: TickEvent.ClientTickEvent) {
        if (event.phase != TickEvent.Phase.END) return
        val mc = Minecraft.getInstance()
        val player = mc.player
        val active = watch
        // Overlap the round trip with rendering only during ordinary, bound survival play.
        // Keep the original main-thread request for startup, menus, reconnect and late offers.
        val ready = player != null && player.isAlive && active == null && entering == null &&
            requestState.status == null && heldDeath == null && mc.screen == null &&
            mc.gameMode?.playerMode == GameType.SURVIVAL && mc.level?.levelData?.isHardcore == false &&
            !ClientModEvents.openClassMenuKey.isUnbound
        ScoutStatusPacket.watchReply.publish(if (ready) mc.connection?.connection else null)
        if (player == null) return
        if (active == null) {
            if (entering != null) {
                if (requestState.watchTimedOut() || requestState.status?.pending != true) {
                    entering = null
                    DeathSpectatorHud.stop()
                    requestState = ScoutRequestState()
                    restoreDeath(mc)
                }
                return
            }
            if (!requestState.canWatch() || ClientModEvents.openClassMenuKey.isUnbound) {
                if (heldDeath != null && (requestState.status != null || --offerGrace <= 0)) restoreDeath(mc)
                return
            }
            if (!player.isDeadOrDying && heldDeath == null) return
            beginWatch(mc, alreadySent = false)
            return
        }
        val key = ClientModEvents.openClassMenuKey
        var clicked = false
        while (key.consumeClick()) clicked = true
        val relocate = shiftAtPress ?: Screen.hasShiftDown()
        shiftAtPress = null
        // The watch ack, replacement player, game mode and health can settle on different
        // ticks. Don't retire a live server episode or close a real death screen early.
        if (!player.isAlive || !player.isSpectator || mc.gameMode?.playerMode != GameType.SPECTATOR) {
            releaseKey = true
            return
        }
        if (mc.screen is DeathScreen) mc.setScreen(null)
        if (mc.cameraEntity !== player) mc.cameraEntity = player
        restoreWatchFlight(player)
        DeathSpectatorHud.tick(active.available, if (awaitingChoice) "Waiting for server…" else active.error)
        if (releaseKey || mc.screen != null || awaitingChoice) {
            releaseKey = key.isDown
            return
        }
        if (!clicked) return
        if (relocate && !active.available) return
        awaitingChoice = true
        val action = if (relocate) ScoutRequestPacket.Action.RELOCATE else ScoutRequestPacket.Action.RETURN
        ClassSelectorNetwork.CHANNEL.sendToServer(ScoutRequestPacket(active.episode, action))
    }

    fun disconnected() {
        ScoutStatusPacket.watchReply.publish(null)
        heldDeath = null
        shiftAtPress = null
        entering = null
        watch = null
        DeathSpectatorHud.stop()
        requestState = ScoutRequestState()
        closed.clear()
    }

    override fun state(screen: DeathScreen): ScoutDeathAction.State {
        val mc = Minecraft.getInstance()
        if (mc.screen !== screen || mc.player == null || mc.level?.levelData?.isHardcore != false) {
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
        if (entering == null && watch == null && Minecraft.getInstance().player?.isDeadOrDying != true) retireEpisode()
    }

    private fun retireEpisode() {
        requestState.status?.episode?.let {
            closed += it
            if (closed.size > 64) closed.remove(closed.first())
        }
        requestState = ScoutRequestState()
    }
}
