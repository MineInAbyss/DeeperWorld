package com.mineinabyss.deeperworld.synchronization

import com.mineinabyss.deeperworld.deeperWorld
import com.mineinabyss.deeperworld.movement.transition.TransitionKind.ASCEND
import com.mineinabyss.deeperworld.movement.transition.TransitionKind.DESCEND
import com.mineinabyss.deeperworld.sections.SectionRepository
import com.mineinabyss.idofront.messaging.info
import net.minecraft.core.BlockPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.level.block.entity.CrafterBlockEntity
import net.minecraft.world.level.block.entity.DropperBlockEntity
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import nl.rutgerkok.blocklocker.BlockLockerAPIv2
import org.bukkit.GameEvent
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Particle
import org.bukkit.Sound
import org.bukkit.Statistic
import org.bukkit.SoundCategory
import org.bukkit.block.Block
import org.bukkit.block.Container
import org.bukkit.block.DecoratedPot
import org.bukkit.block.Lidded
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.inventory.CraftInventory
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.craftbukkit.util.CraftLocation
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.inventory.HopperInventorySearchEvent
import org.bukkit.event.inventory.HopperInventorySearchEvent.ContainerType
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import net.minecraft.world.Container as NMSContainer

class ContainerSyncListener(
    private val blockLocker: BlockLockerHelpers?,
    private val sections: SectionRepository,
) : Listener {
    private val chunkTickets = ChunkTickets(deeperWorld)

    /** Synchronize container interactions between sections */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun PlayerInteractEvent.onInteractWithContainer() {
        if (action != Action.RIGHT_CLICK_BLOCK || player.isSneaking) return
        val (block, container) = (clickedBlock ?: return) to (clickedBlock?.state as? Container ?: return)

        sections.whenLinked(block.location) { linked, transition ->
            val linkedBlock = linked.block
            blockLocker?.apply {
                updateProtection(linkedBlock)
                updateProtection(block)

                //allow chest protection signs to be placed
                if ("SIGN" in player.inventory.itemInMainHand.type.name
                    || !BlockLockerAPIv2.isAllowed(player, block, true)
                    || !BlockLockerAPIv2.isAllowed(player, linkedBlock, true)
                ) return
            }

            // Make sure both containers play an open animation
            if (container is Lidded) {
                (linkedBlock.state as? Lidded)?.open()
                if (transition == ASCEND) container.open()
            }

            // Top section accesses directly
            if (transition == DESCEND) return@whenLinked

            isCancelled = true
            val linkedInventory = ((linkedBlock.state as? Container) ?: return).inventory

            //execute only if inventory successfully opened (e.x. not prevented by WorldGuard)
            if (player.openInventory(linkedInventory) == null) return@whenLinked

            //synchronize chests and drop anything that doesn't fit
            val invItems: List<ItemStack> = container.inventory.toList().filterNotNull()
            if (invItems.isNotEmpty()) {
                //try adding items to the chest above, if something doesn't fit, drop it
                invItems.map { linkedInventory.addItem(it).values }.flatten().also {
                    if (it.isNotEmpty())
                        player.info("<gold>This container had items in it, which have been ejected to synchronize it with the upper section.")
                }.dropItems(block.location, true)
                container.inventory.clear()
            }

            chunkTickets.acquire(ChunkRef(linked), player)
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun PlayerInteractEvent.onDecoratedPotFill() {
        val block = clickedBlock ?: return
        if (action != Action.RIGHT_CLICK_BLOCK || player.isSneaking || block.type != Material.DECORATED_POT) return

        sections.whenLinked(block.location) { linked, transition ->
            if (transition == DESCEND) return@whenLinked

            isCancelled = true
            discardLowerPotCopy(block)
            val pot = block.getState(false) as? DecoratedPot ?: return@whenLinked
            val linkedPot = linked.block.getState(false) as? DecoratedPot ?: return@whenLinked

            // Vanilla only ever inserts from the main hand.
            // A failed main hand attempt still consumes the click
            if (hand != EquipmentSlot.HAND) return@whenLinked

            val held = player.inventory.itemInMainHand
            val stored = linkedPot.inventory.item
            val canInsert = !held.isEmpty && (stored == null || stored.isSimilar(held) && stored.amount < stored.maxStackSize)
            if (!canInsert) {
                pot.startWobble(DecoratedPot.WobbleStyle.NEGATIVE)
                block.world.playSound(block.location.toCenterLocation(), Sound.BLOCK_DECORATED_POT_INSERT_FAIL, SoundCategory.BLOCKS, 1f, 1f)
                block.world.sendGameEvent(player, GameEvent.BLOCK_CHANGE, block.location.toVector())
                return@whenLinked
            }

            val inserted = stored?.add() ?: held.asOne()
            linkedPot.inventory.item = inserted
            // Writing the live inventory skips setChanged, which comparators and chunk saving rely on
            linkedPot.update(true, false)
            player.incrementStatistic(Statistic.USE_ITEM, held.type)
            if (player.gameMode != GameMode.CREATIVE) held.subtract()

            pot.startWobble(DecoratedPot.WobbleStyle.POSITIVE)
            val pitch = 0.7f + 0.5f * inserted.amount / inserted.maxStackSize
            block.world.playSound(block.location.toCenterLocation(), Sound.BLOCK_DECORATED_POT_INSERT, SoundCategory.BLOCKS, 1f, pitch)
            block.world.sendGameEvent(player, GameEvent.BLOCK_CHANGE, block.location.toVector())
            block.world.spawnParticle(Particle.DUST_PLUME, block.location.add(0.5, 1.2, 0.5), 7, 0.0, 0.0, 0.0, 0.0)
        }
    }

    /**
     * Hoppers outside the overlap in the lower section reach into the upper copy,
     * hoppers on the upper copy's bottom edge push into the lower section,
     * and the lower copy's own hoppers only pass what they hold on to their mirror
     */
    @EventHandler
    fun HopperInventorySearchEvent.redirectToUpperCopy() {
        if ((inventory as? CraftInventory)?.inventory is Entity) return

        val hopper = sections[block.location]
        val hopperKind = hopper?.kind
        // Hopper minecarts report their own position as the hopper block and should still reach the upper copy
        if (hopperKind == ASCEND && block.type == Material.HOPPER) {
            inventory = when (containerType) {
                ContainerType.SOURCE -> null
                ContainerType.DESTINATION -> hopper.linkedLocation?.let { loadedContainerAt(it, requestedBy = ChunkRef(block.location)) }?.let(::CraftInventory)
            }
            return
        }

        val searched = sections[searchBlock.location]
        when {
            searched?.kind == ASCEND -> {
                if (inventory == null) return
                val upper = searched.linkedLocation ?: return

                inventory = loadedContainerAt(upper, requestedBy = ChunkRef(block.location))?.let(::CraftInventory)
            }

            hopperKind == DESCEND && searched?.inOverlap != true && searchBlock.y < block.y -> {
                val linkedHopper = hopper.linkedLocation ?: return

                val target = linkedHopper.add(
                    (searchBlock.x - block.x).toDouble(),
                    (searchBlock.y - block.y).toDouble(),
                    (searchBlock.z - block.z).toDouble(),
                )
                inventory = loadedContainerAt(target, requestedBy = null)?.let(::CraftInventory)
            }
        }
    }

    /**
     * Droppers and crafters look up their target directly and never fire [HopperInventorySearchEvent].
     * The insert fires no event of its own, so this runs after other plugins could cancel the move
     */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    fun InventoryMoveItemEvent.redirectIntoUpperCopy() {
        if ((destination as? CraftInventory)?.inventory is Entity) return
        val from = (source as? CraftInventory)?.inventory ?: return
        val (pos, facing) = when (from) {
            is DropperBlockEntity -> from.blockPos to from.blockState.getValue(DispenserBlock.FACING)
            is CrafterBlockEntity -> from.blockPos to from.blockState.getValue(BlockStateProperties.ORIENTATION).front()
            else -> return
        }

        val destinationLocation = CraftLocation.toBukkit(pos.relative(facing), source.location?.world ?: return)

        sections.whenLinked(destinationLocation) { linked, transition ->
            if (transition != ASCEND) return@whenLinked

            isCancelled = true
            val remaining = CraftItemStack.asNMSCopy(item)
            val target = loadedContainerAt(linked, requestedBy = ChunkRef(destinationLocation))
            // Crafters spread items over another crafter's grid by inserting one at a time
            while (target != null && !remaining.isEmpty && HopperBlockEntity.addItem(from, target, remaining.copyWithCount(1), facing.opposite).isEmpty)
                remaining.shrink(1)

            // A crafter's result is not in its inventory yet, and what the cancelled event still holds gets thrown out in front
            if (from is CrafterBlockEntity) item = CraftItemStack.asBukkitCopy(remaining)
            else if (remaining.isEmpty) source.removeItem(item.clone())
        }
    }

    /** Synchronize hopper pickups between sections */
    @EventHandler(ignoreCancelled = true)
    fun InventoryPickupItemEvent.hopperGrabEvent() {
        if (inventory.getHolder(false) !is BlockInventoryHolder) return
        val location = inventory.location ?: return

        sections.whenLinked(location) { linked, transition ->
            if (transition != ASCEND) return@whenLinked

            isCancelled = true
            val target = loadedContainerAt(linked, requestedBy = ChunkRef(location)) ?: return@whenLinked

            val leftover = HopperBlockEntity.addItem(null, target, CraftItemStack.asNMSCopy(item.itemStack), null)
            if (leftover.isEmpty) item.remove() else item.itemStack = CraftItemStack.asBukkitCopy(leftover)
        }
    }

    /**
     * Returns null while the chunk at [location] is unloaded rather than loading it on the spot.
     * [requestedBy] then keeps it loaded until that chunk unloads.
     * Only lower chunks request upper ones, tickets in both directions would keep a pair loaded forever
     */
    private fun loadedContainerAt(location: Location, requestedBy: ChunkRef?): NMSContainer? {
        val chunk = ChunkRef(location)
        if (!location.world.isChunkLoaded(chunk.x, chunk.z)) {
            if (requestedBy != null) chunkTickets.acquire(chunk, requestedBy)
            return null
        }

        return HopperBlockEntity.getContainerAt((location.world as CraftWorld).handle, BlockPos(location.blockX, location.blockY, location.blockZ))
    }

    @EventHandler
    fun ChunkUnloadEvent.releaseRequestedChunks() {
        chunkTickets.releaseAll(ChunkRef(world.uid, chunk.x, chunk.z))
    }

    @EventHandler
    fun InventoryCloseEvent.onCloseInventory() {
        val block = inventory.location?.block ?: return

        sections.whenLinked(block) { linked ->
            (block.state as? Lidded)?.close()
            // Reading state loads the chunk, which Paper forbids while a disconnecting player is removed
            if (linked.world.isChunkLoaded(linked.x shr 4, linked.z shr 4)) (linked.state as? Lidded)?.close()
        }
        chunkTickets.releaseAll(player)
    }

    /** Releases chunk tickets held for a player who disconnects without a close event */
    @EventHandler
    fun PlayerQuitEvent.onQuit() {
        chunkTickets.releaseAll(player)
    }
}

/**
 * Older versions mirrored pot contents into both copies, keeping them would drop the items twice when either copy breaks
 */
fun discardLowerPotCopy(block: Block) {
    val pot = (block.state as? DecoratedPot)?.takeIf { it.hasLootTable() || it.snapshotInventory.item?.isEmpty == false } ?: return

    pot.snapshotInventory.clear()
    pot.lootTable = null
    pot.update(true, false)
}
