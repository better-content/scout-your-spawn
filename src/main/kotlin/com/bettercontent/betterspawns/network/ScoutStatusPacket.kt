package com.bettercontent.betterspawns.network

import com.bettercontent.betterspawns.integration.DoorBridgeAvailability
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.phys.Vec3
import net.minecraftforge.network.NetworkEvent
import java.util.UUID
import java.util.function.Supplier

/** Server decides when this exact death episode may offer a re-scout. */
data class ScoutStatusPacket(val episode: UUID, val available: Boolean, val pending: Boolean,
                             val error: String = "", val location: String = "",
                             val watching: Boolean = false, val impulse: Vec3 = Vec3.ZERO) {
    companion object {
        fun encode(packet: ScoutStatusPacket, buf: FriendlyByteBuf) {
            buf.writeUUID(packet.episode)
            buf.writeBoolean(packet.available)
            buf.writeBoolean(packet.pending)
            buf.writeUtf(packet.error, 256)
            buf.writeUtf(packet.location, 160)
            buf.writeBoolean(packet.watching)
            if (packet.watching) buf.writeDouble(packet.impulse.x).writeDouble(packet.impulse.y).writeDouble(packet.impulse.z)
        }
        fun decode(buf: FriendlyByteBuf): ScoutStatusPacket {
            val status = ScoutStatusPacket(buf.readUUID(), buf.readBoolean(), buf.readBoolean(), buf.readUtf(256), buf.readUtf(160))
            return if (!buf.readBoolean()) status else status.copy(watching = true,
                impulse = Vec3(buf.readDouble(), buf.readDouble(), buf.readDouble()))
        }
        fun handle(packet: ScoutStatusPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork { DoorBridgeAvailability.receiveClient(packet) }
            ctx.packetHandled = true
        }
    }
}
