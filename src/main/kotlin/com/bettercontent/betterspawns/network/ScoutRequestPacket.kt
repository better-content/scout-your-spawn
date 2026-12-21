package com.bettercontent.betterspawns.network

import com.bettercontent.betterspawns.respawn.DeathScoutIntegration
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

/** A request, never client permission to change spawn or handle items. */
data class ScoutRequestPacket(val episode: UUID, val action: Action = Action.RELOCATE) {
    // RELOCATE retains the death-screen Scout flow. SET_HERE is watch-only.
    enum class Action { WATCH, RETURN, RELOCATE, SET_HERE }
    companion object {
        fun encode(packet: ScoutRequestPacket, buf: FriendlyByteBuf) { buf.writeUUID(packet.episode); buf.writeEnum(packet.action) }
        fun decode(buf: FriendlyByteBuf) = ScoutRequestPacket(buf.readUUID(), buf.readEnum(Action::class.java))
        fun handle(packet: ScoutRequestPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { ctx.sender?.let { DeathScoutIntegration.request(it, packet.episode, packet.action) } }
            ctx.packetHandled = true
        }
    }
}
