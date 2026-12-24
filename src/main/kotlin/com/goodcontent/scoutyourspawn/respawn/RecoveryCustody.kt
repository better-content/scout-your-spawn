package com.goodcontent.scoutyourspawn.respawn

import com.goodcontent.scoutyourspawn.ClassSelectorScope
import com.mojang.logging.LogUtils
import com.goodcontent.scoutyourspawn.integration.OnboardingIntegration
import net.minecraft.core.BlockPos
import net.minecraft.core.NonNullList
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.item.ItemStack
import net.minecraftforge.fml.ModList
import top.theillusivec4.curios.api.CuriosApi
import java.util.UUID

/** Scout-only transfer of items still held *after* native final-death/drop callbacks. */
object RecoveryCustody {
    const val EPISODE = "scout_your_spawn:scout_episode"
    const val RECOVERY = "scout_your_spawn:scout_recovery"
    const val REQUESTED = "scout_your_spawn:scout_requested"
    const val READY = "scout_your_spawn:scout_custody_ready"
    const val LOCATION = "scout_your_spawn:recovery_location"
    const val DEATH_DIM = "scout_your_spawn:death_dimension"
    const val DEATH_X = "scout_your_spawn:death_x"
    const val DEATH_Y = "scout_your_spawn:death_y"
    const val DEATH_Z = "scout_your_spawn:death_z"
    const val FINAL_TICK = "scout_your_spawn:final_tick"
    const val FAILED = "scout_your_spawn:scout_custody_failed"
    const val SCOUT_ORIGIN = "scout_your_spawn:scout_origin"

    private val log = LogUtils.getLogger()
    private data class Source(val label: String, val stack: ItemStack, val read: () -> ItemStack,
                              val clear: () -> Unit)
    data class Result(val record: RecoveryRecordData.Record?)

    // Only the server's native respawn handoff sets this, never ordinary spectators.
    const val WATCH = com.goodcontent.deathsdoor.DeathSpectator.WATCH
    fun watching(player: ServerPlayer): Boolean = player.persistentData.getBoolean(WATCH)

    fun copyWatchEpisode(old: ServerPlayer, next: ServerPlayer) {
        for (key in listOf(WATCH, EPISODE, DEATH_DIM, DEATH_X, DEATH_Y, DEATH_Z, FINAL_TICK, SCOUT_ORIGIN))
            old.persistentData.get(key)?.let { next.persistentData.put(key, it.copy()) }
    }

    fun eligible(player: ServerPlayer): Boolean =
        ClassSelectorScope.isActiveIn(player.server) && OnboardingIntegration.hasCompletedOnboarding(player) &&
            PersonalRespawnService.hasRespawnPoint(player) && !player.server.isHardcore &&
            (!player.isSpectator || watching(player)) && !player.isCreative

    /** FinalDeath notification only: no item/block/custody changes before native drops complete. */
    fun beginEpisode(player: ServerPlayer) {
        if (!eligible(player)) return
        val tag = player.persistentData
        tag.putUUID(EPISODE, UUID.randomUUID())
        tag.putString(DEATH_DIM, player.serverLevel().dimension().location().toString())
        tag.putInt(DEATH_X, player.blockX)
        tag.putInt(DEATH_Y, player.blockY)
        tag.putInt(DEATH_Z, player.blockZ)
        tag.putLong(FINAL_TICK, player.server.overworld().gameTime)
        val previous = PersonalRespawnService.getRespawnPoint(player) ?: return
        tag.put(SCOUT_ORIGIN, CompoundTag().apply {
            putString("dimension", previous.dim)
            putInt("x", previous.x); putInt("y", previous.y); putInt("z", previous.z)
        })
        tag.remove(RECOVERY); tag.remove(LOCATION); tag.remove(REQUESTED); tag.remove(READY)
        tag.remove(FAILED)
    }

    fun previousSpawn(player: ServerPlayer): PersonalRespawnPoint? {
        val tag = player.persistentData.getCompound(SCOUT_ORIGIN)
        if (!tag.contains("dimension", 8) || !tag.contains("x", 3) ||
            !tag.contains("y", 3) || !tag.contains("z", 3)) return null
        return PersonalRespawnPoint(tag.getString("dimension"), tag.getInt("x"), tag.getInt("y"), tag.getInt("z"))
    }

    /** A failed site leaves the ordinary dead player and native Respawn path untouched. */
    fun secureForScout(player: ServerPlayer): Result? {
        val tag = player.persistentData
        val spectator = watching(player) && player.isSpectator && player.isAlive
        if (!eligible(player) || !tag.hasUUID(EPISODE) || tag.getBoolean(FAILED)) return null
        if (!spectator && (!player.isDeadOrDying ||
            tag.getString(DEATH_DIM) != player.serverLevel().dimension().location().toString())) return null
        val previous = previousSpawn(player) ?: return null
        val dim = ResourceLocation.tryParse(previous.dim) ?: return null
        val level = player.server.getLevel(ResourceKey.create(Registries.DIMENSION, dim)) ?: return null
        val origin = BlockPos(previous.x, previous.y, previous.z)
        val data = RecoveryRecordData.get(player.server)
        if (tag.getBoolean(READY)) {
            val record = if (tag.hasUUID(RECOVERY)) data.records[tag.getUUID(RECOVERY)] else null
            if (tag.hasUUID(RECOVERY) && record == null && tag.getUUID(RECOVERY) !in data.emptied) return null
            return Result(record) // idempotent retry; never collect player slots again
        }
        // Forge invalidates capabilities when the dead entity is removed, before the
        // death-screen click. Keep them available through the final slot readback only.
        val revive = player.isRemoved && ModList.get().isLoaded("curios")
        if (revive) player.reviveCaps()
        return try {
            transferRetainedItems(player, level, origin, data)
        } finally {
            if (revive) player.invalidateCaps()
        }
    }

    private fun transferRetainedItems(player: ServerPlayer, level: ServerLevel, origin: BlockPos,
                                      data: RecoveryRecordData): Result? {
        val tag = player.persistentData
        val allSlots = gatherInventorySlots(player)
        val sourceIndices = allSlots.indices.filter { !allSlots[it].stack.isEmpty }
        val sources = sourceIndices.map(allSlots::get)
        if (sources.isEmpty()) { tag.putBoolean(READY, true); return Result(null) }
        // Every page shares the saved feet position directly on the old marker.
        val places = List((sources.size + 53) / 54) { origin }
        val id = UUID.randomUUID()
        // Pages begin empty: never put still-held player items in authoritative SavedData.
        val inventoryPages = List(places.size) { NonNullList.withSize(54, ItemStack.EMPTY) }
        val record = RecoveryRecordData.Record(id, player.uuid, level.dimension().location().toString(), places, inventoryPages)
        // The marker permits ordinary obstructions, but never overwrite another inventory.
        val existing = level.getBlockState(origin)
        if (existing.hasBlockEntity() && !existing.`is`(RecoveryCache.BLOCK.get())) return null
        level.setBlockAndUpdate(origin, RecoveryCache.BLOCK.get().defaultBlockState())
        // Never debit items without a shell. A shared marker may already serve another record.
        val cache = level.getBlockEntity(origin) as? RecoveryCache.CacheEntity ?: return null
        data.keep(record)
        if (cache.recoveryId == null) cache.identify(id, 0)

        // Persist non-extractable original-slot evidence before any debit. Minecraft's player
        // and SavedData files are not saved atomically; this does not promise crash safety.
        record.beginAudit(sources.map { RecoveryRecordData.AuditSlot(it.label, it.stack) },
            player.server.overworld().gameTime)
        data.touch()
        // This flag is set before the first debit; any uncertain mutation fails Scout closed.
        tag.putBoolean(FAILED, true)
        tag.putUUID(RECOVERY, id)
        tag.putString(LOCATION, "${record.dimension} ${origin.x} ${origin.y} ${origin.z}")
        val attempted = mutableSetOf<Int>()
        var complete = true
        for ((index, source) in sources.withIndex()) {
            try {
                if (!ItemStack.matches(source.read(), source.stack)) { complete = false; break }
                attempted += index
                // A setter can throw *after* changing a slot. Observe it regardless of its result.
                val cleared = runCatching { source.clear() }.isSuccess
                val remaining = source.read()
                val debit = removedFrom(source.stack, remaining)
                if (debit == null) { complete = false; break }
                record.inventories[index / 54][index % 54] = debit
                data.touch()
                if (!cleared || !remaining.isEmpty) { complete = false; break }
            } catch (failure: Exception) {
                complete = false
                break
            }
        }
        // Include initially empty slots: a Curios callback can move a cleared item into
        // another slot. Cap each item's stored debit by the observed global net deficit.
        val observed = runCatching { allSlots.map { it.read().copy() } }.getOrNull()
        if (observed == null) {
            complete = false
            sources.indices.forEach { index -> record.inventories[index / 54][index % 54] = ItemStack.EMPTY }
            data.touch()
            log.error("Cannot read back all scout slots for episode {}; manual recovery may be needed", tag.getUUID(EPISODE))
        } else {
            for (slot in allSlots.indices) {
                if (slot !in sourceIndices && !ItemStack.matches(allSlots[slot].stack, observed[slot]))
                    complete = false
            }
            val grouped = BooleanArray(sources.size)
            for (index in sources.indices) {
                if (grouped[index]) continue
                val original = sources[index].stack
                val members = sources.indices.filter {
                    !grouped[it] && ItemStack.isSameItemSameTags(original, sources[it].stack)
                }
                members.forEach { grouped[it] = true }
                val before = allSlots.sumOf {
                    if (!it.stack.isEmpty && ItemStack.isSameItemSameTags(original, it.stack)) it.stack.count else 0
                }
                val after = observed.sumOf {
                    if (!it.isEmpty && ItemStack.isSameItemSameTags(original, it)) it.count else 0
                }
                var allowance = (before - after).coerceAtLeast(0)
                if (after > before) complete = false
                for (member in members) {
                    val local = removedFrom(sources[member].stack, observed[sourceIndices[member]])
                    val amount = minOf(local?.count ?: 0, allowance)
                    record.inventories[member / 54][member % 54] = sources[member].stack.copy().also { it.count = amount }
                    data.touch()
                    allowance -= amount
                    if (local == null || member !in attempted || amount != sources[member].stack.count)
                        complete = false
                    if (local == null) log.error("Unverifiable scout custody slot {} for episode {}; manual recovery may be needed", member, tag.getUUID(EPISODE))
                }
            }
        }
        if (!complete) {
            // Never restore a debited slot or expose the audit. Retain only readback-confirmed
            // net losses publicly; preserve the original slot snapshot even if pages are empty.
            record.failAudit(if (observed == null) "unverifiable inventory readback"
                else "partial or unverifiable source transfer", player.server.overworld().gameTime)
            data.touch()
            tag.remove(READY)
            if (record.empty() && cache.recoveryId == id) level.removeBlock(origin, false)
            log.error("Scout custody FAILED CLOSED: episode {}, player {}, record {}, location {}; opaque audit retained for manual reconciliation; native Respawn remains available",
                tag.getUUID(EPISODE), player.uuid, id, tag.getString(LOCATION))
            return null
        }
        record.clearAudit()
        data.touch()
        tag.putBoolean(READY, true)
        tag.remove(FAILED)
        return Result(record)
    }

    /** Only unchanged item identity and observed count reduction can be credited. */
    private fun removedFrom(original: ItemStack, remaining: ItemStack): ItemStack? {
        if (remaining.isEmpty) return original.copy()
        if (!ItemStack.isSameItemSameTags(original, remaining) || remaining.count > original.count) return null
        return original.copy().also { it.count = original.count - remaining.count }
    }

    private fun gatherInventorySlots(player: ServerPlayer): List<Source> {
        val sources = mutableListOf<Source>()
        val inventory = player.inventory
        for (slot in 0 until inventory.containerSize) {
            val original = inventory.getItem(slot)
            val copy = original.copy()
            sources += Source("inventory:$slot", copy,
                { inventory.getItem(slot) },
                { inventory.setItem(slot, ItemStack.EMPTY) })
        }
        if (ModList.get().isLoaded("curios")) {
            val curios = CuriosApi.getCuriosInventory(player).resolve().orElse(null)
                ?: error("Curios inventory unavailable; Scout cannot verify retained items")
            curios.curios.forEach { (identifier, handler) ->
                listOf("equipped" to handler.stacks, "cosmetic" to handler.cosmeticStacks).forEach { (kind, slots) ->
                    for (slot in 0 until slots.slots) {
                        val original = slots.getStackInSlot(slot)
                        val copy = original.copy()
                        sources += Source("curios:$identifier:$kind:$slot", copy,
                            { slots.getStackInSlot(slot) },
                            { slots.setStackInSlot(slot, ItemStack.EMPTY) })
                    }
                }
            }
        }
        return sources
    }
}
