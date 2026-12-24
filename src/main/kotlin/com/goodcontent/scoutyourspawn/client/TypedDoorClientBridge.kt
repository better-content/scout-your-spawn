package com.goodcontent.scoutyourspawn.client

import com.goodcontent.deathsdoor.client.ScoutDeathAction
import com.goodcontent.scoutyourspawn.network.ScoutStatusPacket

/** Client-only optional Door API references; never load from a dedicated-server entry point. */
internal object TypedDoorClientBridge {
    fun compatible(): Boolean = ScoutDeathAction::class.java.isAssignableFrom(ScoutDeathClient::class.java)
    fun register() = ScoutDeathClient.register()
    fun disconnected() = ScoutDeathClient.disconnected()
    fun receive(packet: ScoutStatusPacket, requested: Boolean) = ScoutDeathClient.receive(packet, requested)
}
