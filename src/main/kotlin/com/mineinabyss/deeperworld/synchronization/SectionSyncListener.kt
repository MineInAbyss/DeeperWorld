package com.mineinabyss.deeperworld.synchronization

import com.github.shynixn.mccoroutine.bukkit.launch
import com.mineinabyss.deeperworld.deeperWorld
import com.mineinabyss.deeperworld.event.BlockSyncEvent
import com.mineinabyss.deeperworld.event.SyncType
import com.mineinabyss.deeperworld.movement.transition.TransitionKind
import com.mineinabyss.deeperworld.movement.transition.TransitionKind.ASCEND
import com.mineinabyss.deeperworld.sections.SectionRepository
import com.mineinabyss.deeperworld.sections.correspondingLocation
import com.mineinabyss.deeperworld.sections.inSectionOverlap
import com.mineinabyss.idofront.events.call
import com.mineinabyss.idofront.time.ticks
import io.papermc.paper.event.block.BlockBreakBlockEvent
import io.papermc.paper.event.block.CompostItemEvent
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import net.kyori.adventure.text.Component
import net.minecraft.world.level.block.ComposterBlock
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.DecoratedPot
import org.bukkit.block.ShulkerBox
import org.bukkit.block.Sign
import org.bukkit.block.TileState
import org.bukkit.block.data.Ageable
import org.bukkit.block.data.Bisected
import org.bukkit.block.data.Directional
import org.bukkit.block.data.FaceAttachable
import org.bukkit.block.data.Levelled
import org.bukkit.block.data.Waterlogged
import org.bukkit.block.data.type.Bed
import org.bukkit.block.data.type.Sapling
import org.bukkit.block.data.type.Stairs
import org.bukkit.block.data.type.TrapDoor
import org.bukkit.block.sign.Side
import org.bukkit.craftbukkit.inventory.CraftInventory
import org.bukkit.entity.EntityType
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.*
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntitySpawnEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.world.StructureGrowEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory

/**
 * Synchronizes the overlap between sections
 */
class SectionSyncListener(
    private val blockLocker: BlockLockerHelpers?,
    private val sections: SectionRepository,
) : Listener {
    private val attachedBlocks = ObjectOpenHashSet(Tag.REPLACEABLE.values.plus(setOf(Material.TORCH, Material.WALL_TORCH, Material.SPORE_BLOSSOM)))
    private val attachedFaces = ObjectOpenHashSet(BlockFace.entries.take(6))

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun BlockBreakEvent.syncBlockBreak() {
        sections.whenLinked(block.location) { linkedLocation, transition ->
            val linked = linkedLocation.block
            BlockSyncEvent(block, SyncType.BREAK).call {
                // Redirected views skip vanilla's reach check and would otherwise stay open on the removed block
                closeViewers(block)
                closeViewers(linked)

                val lowerCopy = if (transition == ASCEND) block else linked
                discardLowerPotCopy(lowerCopy)
                // Shulker boxes drop nothing when set to air, and the lower copy's own drop is suppressed below
                (lowerCopy.getState(false) as? ShulkerBox)?.inventory?.let {
                    it.toList().dropItems(lowerCopy.location, false)
                    it.clear()
                }

                val state = linked.state

                //if breaking from bottom container, drop items stored in top container here
                if (state is BlockInventoryHolder && transition == ASCEND) {
                    val corrInv = state.inventory
                    if (state is ShulkerBox) {
                        isDropItems = false
                        //TODO maybe create our own event that gets called from here
                        linked.drops.dropItems(block.location, noVelocity = false)
                    } else {
                        corrInv.toList().dropItems(block.location, false)
                    }
                    corrInv.clear()
                }

                //sync any changes to BlockLocker's signs`

                if (blockLocker != null && state is Sign &&
                    (state.getSide(Side.FRONT).lines().first() == Component.text("[Private]")
                            || state.getSide(Side.BACK).lines().first() == Component.text("[Private]"))
                ) {
                    blockLocker.syncBlockLocker(linked)
                }

                // Breaking a block triggering attached block to break
                attachedFaces.filter { block.getRelative(it).type in attachedBlocks }.forEach {
                    if (linked.getRelative(it).type == block.getRelative(it).type) {
                        linked.getRelative(it).type = Material.AIR
                    }
                }

                when (val blockData = block.blockData) {
                    is Bed -> {
                        linked.setType(Material.STONE, false)
                        when (blockData.part) {
                            Bed.Part.FOOT -> linked.location.add(blockData.facing.direction)
                            Bed.Part.HEAD -> linked.location.subtract(blockData.facing.direction)
                        }.block.type = Material.AIR
                    }

                    is Bisected if blockData !is TrapDoor && blockData !is Stairs -> {
                        linked.setType(Material.STONE, false)
                        when (blockData.half) {
                            Bisected.Half.BOTTOM -> linked.location.add(0.0, 1.0, 0.0)
                            Bisected.Half.TOP -> linked.location.subtract(0.0, 1.0, 0.0)
                        }.block.type = Material.AIR
                    }
                }

                linked.type = Material.AIR
            }
        }
    }

    private fun closeViewers(block: Block) {
        ownInventory(block)?.viewers?.toList()?.forEach { it.closeInventory() }
    }

    /** A double chest's combined inventory is rebuilt on every call, only the halves track viewers */
    private fun ownInventory(block: Block): Inventory? {
        val state = block.getState(false)
        return (state as? Chest)?.blockInventory ?: (state as? BlockInventoryHolder)?.inventory
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun BlockPlaceEvent.syncBlockPlace() {
        sections.whenLinked(block) { linked ->
            BlockSyncEvent(block, SyncType.PLACE).call {
                copySupport(block, linked, SUPPORT_DEPTH)
                linked.blockData = block.blockData
                if (block.type == Material.DECORATED_POT) deeperWorld.launch {
                    delay(1.ticks)
                    copySherds(block, linked)
                }
            }
        }
    }

    private fun copySherds(block: Block, linked: Block) {
        val pot = block.getState(false) as? DecoratedPot ?: return
        val linkedPot = linked.state as? DecoratedPot ?: return

        pot.sherds.forEach(linkedPot::setSherd)
        linkedPot.update(true, false)
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun BlockGrowEvent.syncBlockGrow() {
        sections.whenLinked(block) { linked -> syncLaterLoadingAsync(block, linked) }
    }

    // Writing into an unloaded chunk through Bukkit loads it on the main thread, so it is loaded async first
    private fun syncLaterLoadingAsync(block: Block, linked: Block) {
        deeperWorld.launch {
            delay(1.ticks)
            if (!linked.world.isChunkLoaded(linked.x shr 4, linked.z shr 4))
                linked.world.getChunkAtAsync(linked.x shr 4, linked.z shr 4).await()
            if (!block.world.isChunkLoaded(block.x shr 4, block.z shr 4)) return@launch
            linked.blockData = block.blockData
        }
    }

    // Since [BlockGrowEvent] doesn't get called for bonemeal-growth
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun PlayerInteractEvent.syncBlockGrowFromBoneMeal() {
        val block = clickedBlock ?: return

        // Ensure clicked block is growable
        if (action != Action.RIGHT_CLICK_BLOCK || hand != EquipmentSlot.HAND) return
        if (player.inventory.getItem(EquipmentSlot.HAND).type != Material.BONE_MEAL) return
        if (block.blockData !is Ageable || block.blockData is Sapling) return

        sections.whenLinked(block) { linked ->
            if (linked.type == block.type) deeperWorld.launch {
                delay(1.ticks)
                linked.blockData = block.blockData
            }
        }
    }

    // Copies structure onto another section
    @EventHandler
    fun StructureGrowEvent.syncStructureGrowth() {
        //TODO verify this actually works
        if (!location.inSectionOverlap) return
        if (blocks.all { (it.block.type == it.block.location.correspondingLocation?.block?.type) })
            sections.forEachLinked(blocks.map { it.block }) { block, linked ->
                linked.blockData = block.blockData
            }
        else isCancelled = true
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun BlockMultiPlaceEvent.syncMultiBlockPlace() {
        if (!block.location.inSectionOverlap) return
        val data = block.blockData
        if ((data is Bisected || data is Bed) && data !is TrapDoor && data !is Stairs)
            sections.forEachLinked(replacedBlockStates.map { it.block }) { block, linked ->
                linked.blockData = block.blockData
            }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun PlayerBucketEmptyEvent.syncWaterEmpty() {
        if (!block.location.inSectionOverlap) return
        sections.whenLinked(block) { linked ->
            val data = linked.blockData
            val material = if (bucket === Material.LAVA_BUCKET) Material.LAVA else Material.WATER
            if (data is Waterlogged) {
                data.isWaterlogged = true
                // Trigger block update for water
                if (linked.state !is Container) linked.type = material
                linked.type = block.type
                linked.blockData = data
            } else
                linked.type = material
        }
    }


    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun PlayerBucketFillEvent.syncWaterFill() {
        sections.whenLinked(block) { linked ->
            val data = linked.blockData
            if (data is Waterlogged) {
                data.isWaterlogged = false
                linked.blockData = data
            } else linked.type = Material.AIR
            //TODO verify setting to air is correct and that just copying blockdata always doesnt work?
        }
    }


    /** Synchronize explosions */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun EntityExplodeEvent.syncExplosions() = syncDestroyed(blockList())

    /** Synchronize explosions */
    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun BlockExplodeEvent.syncExplosions() = syncDestroyed(blockList())

    private fun syncDestroyed(blocks: List<Block>) = blocks.forEach { block ->
        sections.whenLinked(block.location) { linkedLocation, transition ->
            val linked = linkedLocation.block
            prepareDestroy(block, linked, transition)
            linked.type = Material.AIR
        }
    }

    /** Leaves all contents in [block], whose own destruction then drops them, so setting [linked] to air drops nothing */
    private fun prepareDestroy(block: Block, linked: Block, transition: TransitionKind) {
        closeViewers(block)
        closeViewers(linked)
        discardLowerPotCopy(if (transition == ASCEND) block else linked)
        val (from, to) = (ownInventory(linked) ?: return) to (ownInventory(block) ?: return)

        from.filterNotNull().flatMap { to.addItem(it.clone()).values }.dropItems(block.location, false)
        from.clear()
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun SignChangeEvent.syncSignText() {
        if (!block.location.inSectionOverlap) return
        sections.whenLinked(block) { linked ->
            updateSign(linked, block, lines())
        }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun EntityChangeBlockEvent.syncBlockChange() {
        sections.whenLinked(block.location) { linkedLocation, transition ->
            val linked = linkedLocation.block
            // Projectiles shatter pots through this event
            if (block.type == Material.DECORATED_POT) prepareDestroy(block, linked, transition)
            // A block starting to fall sets its mirror to air rather than dropping a second falling block, so only one ever lands
            linked.blockData = this.blockData
        }
    }

    /**
     * Gives the mirror of [block] the support [block] stands or hangs on, when the sections drifted apart there.
     * Otherwise the mirror falls or pops off and that change syncs back, deleting [block].
     * Only fills replaceable space, and breaking either copy of the support syncs as air, so nothing drops twice
     */
    private fun copySupport(block: Block, linked: Block, depth: Int) {
        if (depth == 0) return
        val face = supportFace(block, linked) ?: return
        val support = block.getRelative(face)
        val linkedSupport = linked.getRelative(face)
        if (support.isReplaceable || !linkedSupport.isReplaceable || linkedSupport.blockData == support.blockData) return
        // A container mirror would start out empty and unprotected
        if (support.getState(false) is TileState) return
        copySupport(support, linkedSupport, depth - 1)
        linkedSupport.setBlockData(support.blockData, false)
    }

    /** The side [block] needs support from, null when [linked] already holds it up */
    private fun supportFace(block: Block, linked: Block): BlockFace? {
        val data = block.blockData
        if (block.type.hasGravity()) return BlockFace.DOWN.takeIf { linked.getRelative(it).isReplaceable }
        if (data.isSupported(linked)) return null
        return when (data) {
            is FaceAttachable -> when (data.attachedFace) {
                FaceAttachable.AttachedFace.CEILING -> BlockFace.UP
                FaceAttachable.AttachedFace.WALL -> (data as? Directional)?.facing?.oppositeFace ?: BlockFace.DOWN
                FaceAttachable.AttachedFace.FLOOR -> BlockFace.DOWN
            }
            is Directional if data.facing.modY == 0 -> data.facing.oppositeFace
            else -> BlockFace.DOWN
        }
    }

    @EventHandler
    fun InventoryBlockStartEvent.onFurnaceStart() {
        sections.whenLinked(block) { linked -> syncLaterLoadingAsync(block, linked) }
    }

    @EventHandler(ignoreCancelled = true, priority = EventPriority.HIGHEST)
    fun PlayerInteractEvent.syncComposterUse() {
        val block = clickedBlock ?: return
        if (action != Action.RIGHT_CLICK_BLOCK || block.type != Material.COMPOSTER) return
        val holdsItem = !player.inventory.itemInMainHand.isEmpty || !player.inventory.itemInOffHand.isEmpty
        if (player.isSneaking && holdsItem) return

        sections.whenLinked(block.location) { linkedLocation, transition ->
            val linked = linkedLocation.block
            if (linked.type != Material.COMPOSTER) return@whenLinked

            // Hoppers only use the upper copy, a lower one that lags behind would hand out the same bone meal again
            if (transition == ASCEND && block.blockData != linked.blockData) {
                block.blockData = linked.blockData
                isCancelled = true
                return@whenLinked
            }

            // Players emptying a composter fire no EntityChangeBlockEvent
            val data = linked.blockData as Levelled
            if (data.level == data.maximumLevel) linked.blockData = data.apply { level = 0 }
        }
    }

    @EventHandler
    fun CompostItemEvent.syncComposterFill() = syncComposterNextTick(block)

    @EventHandler(ignoreCancelled = true, priority = EventPriority.MONITOR)
    fun InventoryMoveItemEvent.syncComposterEmpty() {
        if ((source as? CraftInventory)?.inventory !is ComposterBlock.OutputContainer) return

        syncComposterNextTick(source.location?.block ?: return)
    }

    private fun syncComposterNextTick(block: Block) {
        sections.whenLinked(block) { linked ->
            deeperWorld.launch {
                delay(1.ticks)
                if (block.type == Material.COMPOSTER && linked.type == Material.COMPOSTER) linked.blockData = block.blockData
            }
        }
    }

    /** Removes Iron Golem and Wither summons in corresponding section location due to duping **/
    @EventHandler
    fun EntitySpawnEvent.onEntitySummon() {
        if (entityType != EntityType.WITHER && entityType != EntityType.IRON_GOLEM) return

        sections.whenLinked(entity.location) { linked, _ ->
            linked.getNearbyEntitiesByType(entityType.entityClass, 1.0).firstOrNull()?.remove()
        }
    }

    //TODO sync items removed by the void to the corresponding section, see git history for a draft
}

// Stacked gravity blocks like a sand pillar, deeper gaps are left alone
private const val SUPPORT_DEPTH = 4
