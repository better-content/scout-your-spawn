package com.bettercontent.betterspawns.network

import com.bettercontent.betterspawns.client.ClassSelectionState
import com.bettercontent.betterspawns.client.ClientForgeEvents
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.function.Supplier

class RequestOpenMenuPacket(private val spawnOnly: Boolean = false, private val arrival: Boolean = false) {
    companion object {
        fun encode(packet: RequestOpenMenuPacket, buf: FriendlyByteBuf) {
            buf.writeBoolean(packet.spawnOnly)
            buf.writeBoolean(packet.arrival)
        }
        fun decode(buf: FriendlyByteBuf) = RequestOpenMenuPacket(buf.readBoolean(), buf.readBoolean())
        fun handle(packet: RequestOpenMenuPacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                if (!ClassSelectionState.activeInCurrentWorld) {
                    return@enqueueWork
                }
                ClassSelectionState.selectionRequired = true
                ClassSelectionState.reselectingSpawn = packet.spawnOnly
                if (packet.spawnOnly) {
                    ClassSelectionState.selectionMode = com.bettercontent.betterspawns.embark.SelectionMode.NONE
                    ClassSelectionState.clearPendingLocks()
                }
                ClassSelectionState.promptOpen = !packet.spawnOnly
                ClientForgeEvents.onScoutOpened(packet.arrival)
            }
            ctx.packetHandled = true
        }
    }
}
