package com.bettercontent.betterspawns.network

import com.bettercontent.betterspawns.client.ClassSelectionState
import net.minecraft.network.FriendlyByteBuf
import net.minecraftforge.network.NetworkEvent
import java.util.function.Supplier

class SelectionNoticePacket(private val message: String, private val retrySelection: Boolean,
                            private val spawnAssigned: Boolean = false) {
    companion object {
        fun encode(packet: SelectionNoticePacket, buf: FriendlyByteBuf) {
            buf.writeUtf(packet.message.take(256), 256)
            buf.writeBoolean(packet.retrySelection)
            if (packet.spawnAssigned) buf.writeBoolean(true)
        }

        fun decode(buf: FriendlyByteBuf): SelectionNoticePacket =
            SelectionNoticePacket(buf.readUtf(256), buf.readBoolean(), buf.isReadable && buf.readBoolean())

        fun handle(packet: SelectionNoticePacket, context: Supplier<NetworkEvent.Context>) {
            val ctx = context.get()
            ctx.enqueueWork {
                // An operator can complete reselection without a local submit action.
                if (packet.spawnAssigned) {
                    ClassSelectionState.selectionRequired = false
                    ClassSelectionState.reselectingSpawn = false
                    ClassSelectionState.promptOpen = false
                    ClassSelectionState.clearPendingLocks()
                } else if (packet.retrySelection) {
                    ClassSelectionState.selectionRequired = true
                }
                ClassSelectionState.showNotice(packet.message)
            }
            ctx.packetHandled = true
        }
    }
}
