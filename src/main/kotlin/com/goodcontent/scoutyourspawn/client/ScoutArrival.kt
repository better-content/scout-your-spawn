package com.goodcontent.scoutyourspawn.client

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.ReceivingLevelScreen
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.phys.Vec3
import kotlin.math.cos
import kotlin.math.sin

/** Private arrival cue. Only the effect waits for terrain, never the controls or teleport. */
internal object ScoutArrival {
    private const val DURATION = 20
    private var age = DURATION
    private var origin: Vec3? = null

    fun reset(arriving: Boolean = false) {
        age = if (arriving) 0 else DURATION
        origin = null
    }

    fun tick(mc: Minecraft) {
        if (age >= DURATION) return
        if (!ClassSelectionState.selectionRequired) return reset()
        val player = mc.player ?: return
        val level = mc.level ?: return
        if (age == 0) {
            if (!player.isSpectator || mc.screen is ReceivingLevelScreen || !level.hasChunkAt(player.blockPosition())) return
            origin = player.position()
            level.playLocalSound(player.x, player.y, player.z, SoundEvents.SOUL_ESCAPE, SoundSource.PLAYERS, 0.65f, 1.35f, false)
            level.playLocalSound(player.x, player.y, player.z, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.8f, 1.55f, false)
        }
        val base = origin ?: return
        // Two blue strands lift past eye height and narrow into the marker's white trail.
        val radius = 0.85 - age * 0.036
        val y = base.y + 0.25 + age * 0.14
        val dx = cos(age * 0.45) * radius
        val dz = sin(age * 0.45) * radius
        for (side in -1..1 step 2) {
            val x = base.x + dx * side
            val z = base.z + dz * side
            if (age < 10) level.addParticle(ParticleTypes.SOUL_FIRE_FLAME, x, y, z, 0.0, 0.10, 0.0)
            if (age in 2..11) level.addParticle(ParticleTypes.SCULK_SOUL, x, y, z, 0.0, 0.12, 0.0)
            if (age >= 9) level.addParticle(ParticleTypes.END_ROD, x, y, z, 0.0, 0.075, 0.0)
        }
        age++
    }
}
