package ru.ruscrafting.ecojobs.industry

import com.willfp.ecojobs.api.event.PlayerJobLeaveEvent
import io.github.pylonmc.pylon.content.machines.generic.GenericMachine
import io.github.pylonmc.pylon.content.machines.simple.CrudeAlloyFurnace
import io.github.pylonmc.pylon.recipes.PipeBendingRecipe
import io.github.pylonmc.rebar.block.BlockStorage
import io.github.pylonmc.rebar.block.RebarBlock
import io.github.pylonmc.rebar.block.interfaces.RecipeProcessorRebarBlock
import io.github.pylonmc.rebar.block.interfaces.VirtualInventoryRebarBlock
import io.github.pylonmc.rebar.event.RebarBlockBreakEvent
import io.github.pylonmc.rebar.event.RebarBlockUnloadEvent
import io.github.pylonmc.rebar.util.MachineUpdateReason
import org.bukkit.OfflinePlayer
import org.bukkit.World
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import xyz.xenondevs.invui.inventory.VirtualInventory
import xyz.xenondevs.invui.inventory.event.ItemPostUpdateEvent
import xyz.xenondevs.invui.inventory.event.ItemPreUpdateEvent
import xyz.xenondevs.invui.inventory.event.PlayerUpdateReason
import java.util.IdentityHashMap
import java.util.function.Consumer

internal class MachineInputs(
    private val plugin: Plugin,
    private val accepts: (Player) -> Boolean,
    private val completed: (Player) -> Unit,
) : Listener, AutoCloseable {
    private val observed = IdentityHashMap<RebarBlock, Observation>()

    // Rebar may already have denied vanilla interaction to open its own GUI.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        val machine = BlockStorage.get(event.clickedBlock ?: return) ?: return
        if (machine !is GenericMachine<*> && machine !is CrudeAlloyFurnace) return
        if (machine in observed || !accepts(event.player)) return
        val inventories = (machine as VirtualInventoryRebarBlock).getVirtualInventories()
        observed[machine] = Observation(
            machine as RecipeProcessorRebarBlock<*>,
            machine.block.world,
            inventories["input"] ?: return,
            inventories["output"] ?: return,
        )
    }

    private fun forget(player: OfflinePlayer) {
        val id = player.uniqueId
        observed.values.forEach { it.cycle.forget(id) }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) = forget(event.player)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChange(event: PlayerChangedWorldEvent) = forget(event.player)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDeath(event: PlayerDeathEvent) = forget(event.entity)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLeave(event: PlayerJobLeaveEvent) {
        if (event.job.id == "machinist") forget(event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onBreak(event: RebarBlockBreakEvent) {
        observed.remove(event.rebarBlock)?.close()
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onUnload(event: RebarBlockUnloadEvent) {
        observed.remove(event.rebarBlock)?.close()
    }

    override fun close() {
        HandlerList.unregisterAll(this)
        observed.values.forEach { it.close() }
        observed.clear()
    }

    private inner class Observation(
        private val machine: RecipeProcessorRebarBlock<*>,
        private val world: World,
        private val input: VirtualInventory,
        private val output: VirtualInventory,
    ) : AutoCloseable {
        val cycle = MachineInputCycle<ItemStack>(alloy = machine is CrudeAlloyFurnace)

        private val beforeInput = Consumer<ItemPreUpdateEvent> { event ->
            val reason = event.updateReason
            if (reason is MachineUpdateReason) return@Consumer
            val player = (reason as? PlayerUpdateReason)?.player()
            val item = event.newItem
            if (event.isCancelled || player == null || item == null || !event.isAdd || event.addedAmount <= 0 ||
                event.previousItem?.isSimilar(item) == false || !accepts(player)
            ) {
                cycle.discardInputs()
            } else {
                cycle.begin(player.uniqueId, event.slot, item, input.items, machine.isProcessingRecipe)
            }
        }

        private val afterInput = Consumer<ItemPostUpdateEvent> { event ->
            when (val reason = event.updateReason) {
                is MachineUpdateReason -> cycle.consume(
                    event.slot,
                    if (event.isRemove && event.removedAmount > 0) event.previousItem else null,
                )
                is PlayerUpdateReason -> cycle.confirm(
                    reason.player().uniqueId,
                    event.slot,
                    if (event.isAdd && event.addedAmount > 0) event.newItem else null,
                    machine.currentRecipe?.takeUnless { it is PipeBendingRecipe && !creditPipeRecipe(it.key) },
                )
                else -> cycle.discardInputs()
            }
        }

        private val beforeOutput = Consumer<ItemPreUpdateEvent> { event ->
            val reason = event.updateReason
            if (reason is MachineUpdateReason && event.isAdd && event.addedAmount > 0) {
                val recipe = if (!event.isCancelled && !machine.isProcessingRecipe) machine.lastRecipe else null
                cycle.finishing(recipe, reason, event.slot)
            }
        }

        private val afterOutput = Consumer<ItemPostUpdateEvent> { event ->
            val reason = event.updateReason
            if (reason !is MachineUpdateReason || !event.isAdd || event.addedAmount <= 0) return@Consumer
            val id = cycle.produced(reason, event.slot) ?: return@Consumer
            val player = plugin.server.getPlayer(id) ?: return@Consumer
            if (player.isOnline && player.world == world && accepts(player)) completed(player)
        }

        init {
            input.addPreUpdateHandler(beforeInput)
            input.addPostUpdateHandler(afterInput)
            output.addPreUpdateHandler(beforeOutput)
            output.addPostUpdateHandler(afterOutput)
        }

        override fun close() {
            input.removePreUpdateHandler(beforeInput)
            input.removePostUpdateHandler(afterInput)
            output.removePreUpdateHandler(beforeOutput)
            output.removePostUpdateHandler(afterOutput)
        }
    }
}
