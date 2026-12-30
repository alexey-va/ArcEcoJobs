package ru.ruscrafting.ecojobs.industry

import com.willfp.ecojobs.api.event.PlayerJobLeaveEvent
import io.github.pylonmc.pylon.PylonFluids
import io.github.pylonmc.pylon.PylonItems
import io.github.pylonmc.pylon.PylonKeys
import io.github.pylonmc.pylon.content.assembling.AssemblyTable
import io.github.pylonmc.pylon.content.machines.hydraulics.HydraulicPipeBender
import io.github.pylonmc.pylon.content.machines.hydraulics.HydraulicTableSaw
import io.github.pylonmc.pylon.content.machines.hydraulics.ManualHydraulicPurifier
import io.github.pylonmc.pylon.content.machines.simple.Crucible
import io.github.pylonmc.pylon.content.machines.simple.Grindstone
import io.github.pylonmc.pylon.content.machines.simple.GrindstoneHandle
import io.github.pylonmc.pylon.content.machines.simple.ImprovedManualCoreDrill
import io.github.pylonmc.pylon.content.machines.simple.ManualCoreDrill
import io.github.pylonmc.pylon.content.machines.simple.ManualCoreDrillLever
import io.github.pylonmc.pylon.content.machines.simple.MixingPot
import io.github.pylonmc.pylon.content.machines.simple.Press
import io.github.pylonmc.pylon.content.machines.simple.ShimmerAltar
import io.github.pylonmc.pylon.content.machines.smelting.BronzeAnvil
import io.github.pylonmc.pylon.content.resources.IronBloom
import io.github.pylonmc.pylon.content.tools.BrickMold
import io.github.pylonmc.pylon.content.tools.Hammer
import io.github.pylonmc.pylon.content.tools.Moldable
import io.github.pylonmc.pylon.recipes.CrucibleRecipe
import io.github.pylonmc.pylon.recipes.HammerRecipe
import io.github.pylonmc.pylon.recipes.MixingPotRecipe
import io.github.pylonmc.pylon.recipes.PipeBendingRecipe
import io.github.pylonmc.pylon.recipes.TableSawRecipe
import io.github.pylonmc.rebar.block.BlockStorage
import io.github.pylonmc.rebar.block.RebarBlock
import io.github.pylonmc.rebar.block.interfaces.RecipeProcessorRebarBlock
import io.github.pylonmc.rebar.event.RebarBlockBreakEvent
import io.github.pylonmc.rebar.event.RebarBlockUnloadEvent
import io.github.pylonmc.rebar.item.RebarItem
import io.github.pylonmc.rebar.recipe.ingredient.FluidOrItem
import io.github.pylonmc.rebar.recipe.ingredient.FluidWithAmount
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.data.type.Switch
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.PotionMeta
import org.bukkit.plugin.Plugin
import org.bukkit.potion.PotionType
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import java.util.IdentityHashMap
import kotlin.math.abs

internal class ManualMachines(
    plugin: Plugin,
    private val accepts: (Player) -> Boolean,
    private val completed: (Player) -> Unit,
) : Listener, AutoCloseable {
    private val tasks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val work = ManualMachinesWork<Block, ItemStack>(tasks::runLater) { id, block ->
        val player = plugin.server.getPlayer(id)
        if (player != null && player.isOnline && player.world == block.world && accepts(player)) completed(player)
    }
    private val after = IdentityHashMap<PlayerInteractEvent, () -> Unit>()
    private val during = IdentityHashMap<PlayerInteractEvent, (Location, ItemStack) -> Unit>()

    // Rebar dispatches the same interaction at NORMAL and MONITOR. Its tools can deny vanilla use
    // themselves, so the proof is a change made during this exact event, never the cancellation flag.
    @EventHandler(priority = EventPriority.LOW)
    fun beforeUse(event: PlayerInteractEvent) {
        if (event.hand != EquipmentSlot.HAND) return
        val block = event.clickedBlock ?: return
        if (event.action != Action.RIGHT_CLICK_BLOCK && event.action != Action.LEFT_CLICK_BLOCK) return
        val machine = BlockStorage.get(block)
        if (event.useInteractedBlock() != Event.Result.DENY && machine is BronzeAnvil) {
            observeForge(event, machine)
            return
        }
        if (event.action == Action.LEFT_CLICK_BLOCK) {
            if (machine is AssemblyTable && event.useItemInHand() != Event.Result.DENY && accepts(event.player)) {
                val output = machine.getVirtualInventories()["output"] ?: return
                fun amount() = (0 until output.size).sumOf { output.getItem(it)?.amount ?: 0 }
                val before = amount()
                after[event] = {
                    if (machine.present() && amount() > before) completed(event.player)
                }
            }
            return
        }
        if (machine is Press || machine is ShimmerAltar || machine is ManualHydraulicPurifier || machine is Crucible) {
            work.checkStored(block)
        }
        if (event.player.isSneaking) return
        if (event.useInteractedBlock() != Event.Result.DENY) {
            when (machine) {
                is HydraulicTableSaw -> return hydraulic(event, machine, machine.itemDisplay, machine.tickInterval)
                is HydraulicPipeBender -> return hydraulic(event, machine, machine.itemDisplay, machine.tickInterval)
                is Crucible -> return crucible(event, machine)
            }
        }
        val item = event.item
        if (event.useItemInHand() != Event.Result.DENY && item != null) {
            if (machine is Moldable && RebarItem.isRebarItem(item, BrickMold::class.java)) {
                if (!accepts(event.player)) return
                val result = machine.moldingResult()
                // dropItemNaturally jitters each axis by 0.25 and lowers the item by half its height.
                observeDrop(event, block.location.subtract(0.0, 0.125, 0.0), 0.5) {
                    it == result && machine.isMoldingFinished
                }
                return
            }
            // A hammer can work on a vanilla base block with no Rebar entry.
            if (event.blockFace == BlockFace.UP && RebarItem.isRebarItem(item, Hammer::class.java)) {
                val hammer = RebarItem.fromStack(item, Hammer::class.java) ?: return
                if (!hammer.baseBlock.matches(block) || event.player.hasCooldown(item) || !accepts(event.player)) return
                observeDrop(event, block.location.add(0.5, 1.1, 0.5), 0.001) { drop ->
                    HammerRecipe.RECIPE_TYPE.recipes.any { it.result() == drop }
                }
                return
            }
        }
        if (event.useInteractedBlock() == Event.Result.DENY) return
        when (machine) {
            is Press -> press(event, machine)
            is GrindstoneHandle -> grind(event, block)
            is ManualCoreDrillLever -> drill(event, block)
            is ManualHydraulicPurifier -> purify(event, machine)
            is ShimmerAltar -> shimmer(event, machine)
            is MixingPot -> mix(event, machine)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun afterUse(event: PlayerInteractEvent) {
        during.remove(event)
        after.remove(event)?.invoke()
    }

    private fun press(event: PlayerInteractEvent, press: Press) {
        if (press.isProcessingRecipe || !accepts(event.player)) return
        val oil = PylonFluids.PLANT_OIL
        val before = press.fluidAmount(oil)
        after[event] = started@{
            val recipe = press.currentRecipe ?: return@started
            val ticks = press.recipeTimeTicks ?: return@started
            work.watch(press.block, event.player.uniqueId, ticks + 1L) {
                press.present() && !press.isProcessingRecipe && press.lastRecipe === recipe &&
                    recipe.oilAmount() > 0 && press.fluidAmount(oil) >= before + recipe.oilAmount()
            }
        }
    }

    private fun grind(event: PlayerInteractEvent, handle: Block) {
        val mill = BlockStorage.get(handle.getRelative(BlockFace.DOWN)) as? Grindstone ?: return
        if (mill.isProcessingRecipe || !mill.isFormedAndFullyLoaded() || !accepts(event.player)) return
        val before = mill.itemDisplay.itemStack.takeUnless { it.isEmpty }?.amount ?: return
        after[event] = started@{
            val recipe = mill.currentRecipe ?: return@started
            val remaining = mill.itemDisplay.itemStack.takeUnless { it.isEmpty }?.amount ?: 0
            if (before - remaining != recipe.input().amount) return@started
            work.watch(mill.block, event.player.uniqueId, recipe.timeTicks() + 2L, mill.block) { item ->
                mill.present() && !mill.isProcessingRecipe && mill.lastRecipe === recipe &&
                    recipe.results().elements.any { it == item }
            }
        }
    }

    private fun drill(event: PlayerInteractEvent, lever: Block) {
        val facing = (lever.blockData as? Switch)?.facing ?: return
        val drill = BlockStorage.get(lever.getRelative(facing.oppositeFace)) as? ManualCoreDrill ?: return
        if (drill.isProcessing || !accepts(event.player)) return
        after[event] = started@{
            if (!drill.isProcessing) return@started
            val expected = if (drill is ImprovedManualCoreDrill) PylonItems.SUBSURFACE_CORE_CHUNK else PylonItems.SHALLOW_CORE_CHUNK
            val base = drill.block
            val outlet = base.world.getBlockAt(base.x, manualDrillOutletY(base.y), base.z)
            work.watch(drill.block, event.player.uniqueId, drill.cycleDuration + 20L, outlet) { item ->
                // Rebar stops the process immediately before CoreDrill.onProcessFinished spawns the item.
                drill.present() && !drill.isProcessing && expected == item
            }
        }
    }

    private fun <M> hydraulic(event: PlayerInteractEvent, machine: M, display: ItemDisplay, interval: Int)
        where M : RebarBlock, M : RecipeProcessorRebarBlock<*> {
        val block = machine.block
        if (!display.itemStack.isEmpty) {
            // A second click takes the whole stack out and aborts even someone else's recipe.
            after[event] = { if (!display.isValid || display.itemStack.isEmpty) work.cancel(block) }
            return
        }
        val held = event.item?.clone() ?: return
        if (held.isEmpty || machine.isProcessingRecipe || !accepts(event.player)) return
        val player = event.player.uniqueId
        after[event] = deposited@{
            if (!machine.present() || !display.isValid || display.itemStack != held ||
                !event.player.inventory.itemInMainHand.isEmpty
            ) return@deposited
            work.inspectStart(block, player, interval + 1L) {
                if (!machine.present() || !display.isValid || display.itemStack != held) return@inspectStart
                val recipe = machine.currentRecipe ?: return@inspectStart
                val remaining = machine.recipeTicksRemaining ?: return@inspectStart
                val (input, result) = when (recipe) {
                    is TableSawRecipe -> {
                        val output = recipe.result()
                        val planks = Tag.LOGS.isTagged(held.type) && Tag.PLANKS.isTagged(output.type)
                        val sticks = Tag.PLANKS.isTagged(held.type) && output.type == Material.STICK
                        if (!planks && !sticks) return@inspectStart
                        recipe.input() to output
                    }
                    is PipeBendingRecipe -> {
                        if (!creditPipeRecipe(recipe.key)) return@inspectStart
                        recipe.input() to recipe.result()
                    }
                    else -> return@inspectStart
                }
                if (remaining <= 0 || !input.matches(held) || input.amount <= 0) return@inspectStart
                val outlet = block.getRelative(BlockFace.UP)
                work.watch(block, player, remaining + interval + 1L, outlet) finished@{ drop ->
                    if (drop != result || !machine.present() || !display.isValid || machine.isProcessingRecipe ||
                        machine.lastRecipe !== recipe
                    ) return@finished false
                    val left = display.itemStack
                    consumedFromLoad(held.amount, if (left.isEmpty) 0 else left.amount, held.isSimilar(left)) == input.amount
                }
            }
        }
    }

    private fun crucible(event: PlayerInteractEvent, machine: Crucible) {
        val held = event.item?.clone() ?: return
        val input = machine.getLogisticGroupOrThrow("input").slots.singleOrNull() ?: return
        if (input.getAmount() != 0L || held.isEmpty || !accepts(event.player)) return
        val recipe = CrucibleRecipe.RECIPE_TYPE.recipes.firstOrNull { it.matches(held) } ?: return
        val yield = recipe.output()
        // A bucket of lava makes obsidian again. Only the smaller, consumptive recipes qualify.
        val allowed = when (held.type) {
            Material.COBBLESTONE, Material.COBBLED_DEEPSLATE -> yield.fluid == PylonFluids.LAVA
            else -> (Tag.BASE_STONE_NETHER.isTagged(held.type) && yield.fluid == PylonFluids.LAVA) ||
                (Tag.LEAVES.isTagged(held.type) && yield.fluid == PylonFluids.WATER)
        }
        if (!allowed || recipe.input().amount != 1 || yield.amount >= 1_000.0) return
        val initial = machine.fluidAmount
        if (initial > 0 && machine.fluidType != yield.fluid) return
        val loaded = minOf(machine.capacity, held.amount)
        after[event] = deposited@{
            val hand = event.player.inventory.itemInMainHand
            if (!machine.present() || input.getAmount() != loaded.toLong() || !held.isSimilar(input.getItemStack()) ||
                consumedFromLoad(held.amount, if (hand.isEmpty) 0 else hand.amount, held.isSimilar(hand)) != loaded
            ) return@deposited
            // A hot crucible can finish several items before the first idle tick interval elapses.
            work.watch(machine.block, event.player.uniqueId, machine.smeltTime + 1L) finished@{
                if (!machine.present() || machine.fluidType != yield.fluid) return@finished false
                val consumed = consumedFromLoad(loaded, input.getAmount().toInt(), held.isSimilar(input.getItemStack()))
                matchesCrucibleYield(consumed, yield.amount, machine.fluidAmount - initial)
            }
        }
    }

    private fun shimmer(event: PlayerInteractEvent, altar: ShimmerAltar) {
        if (altar.isProcessingRecipe || event.item == null || !accepts(event.player)) return
        after[event] = started@{
            val recipe = altar.currentRecipe ?: return@started
            val ticks = altar.recipeTimeTicks ?: return@started
            if (altar.itemDisplay.itemStack == recipe.result()) return@started
            work.watch(altar.block, event.player.uniqueId, ticks + 1L) {
                altar.present() && !altar.isProcessingRecipe && altar.lastRecipe === recipe &&
                    altar.itemDisplay.itemStack == recipe.result()
            }
        }
    }

    private fun purify(event: PlayerInteractEvent, purifier: ManualHydraulicPurifier) {
        if (purifier.isProcessing || !accepts(event.player)) return
        val dirty = PylonFluids.DIRTY_HYDRAULIC_FLUID
        val clean = PylonFluids.HYDRAULIC_FLUID
        val consumed = purifier.fluidAmount(dirty)
        val produced = purifier.fluidAmount(clean)
        after[event] = started@{
            // Pylon itself denies use of the block. A full cancellation also denies the held item.
            if (!purifier.isProcessing || event.useItemInHand() == Event.Result.DENY) return@started
            work.watch(purifier.block, event.player.uniqueId, purifier.cycleDuration + 1L) {
                purifier.present() && !purifier.isProcessing && purifier.hydraulicFluidPerCycle > 0 &&
                    purifier.fluidAmount(dirty) <= consumed - purifier.hydraulicFluidPerCycle &&
                    purifier.fluidAmount(clean) >= produced + purifier.hydraulicFluidPerCycle
            }
        }
    }

    private fun observeForge(event: PlayerInteractEvent, anvil: BronzeAnvil) {
        val display = anvil.itemDisplay ?: return
        val bloom = RebarItem.fromStack(display.itemStack, IronBloom::class.java) ?: return
        if (event.action == Action.RIGHT_CLICK_BLOCK) {
            val before = display.itemStack
            after[event] = { if (before != display.itemStack) work.cancel(anvil.block) }
            return
        }
        val tool = event.item ?: return
        val valid = RebarItem.isRebarItem(tool, PylonKeys.TONGS) ||
            (RebarItem.isRebarItem(tool, Hammer::class.java) && !event.player.hasCooldown(tool))
        val before = bloom.working
        after[event] = struck@{
            val now = RebarItem.fromStack(display.itemStack, IronBloom::class.java)?.working
            if (now == before) return@struck
            val target = -anvil.tolerance..anvil.tolerance
            if (now == null || now !in target) return@struck work.cancel(anvil.block)
            if (before in target || !valid || bloom.temperature <= 0 || !accepts(event.player)) return@struck
            // Cooling is probabilistic. Removing the bloom or timing out never pays.
            val outlet = anvil.block.getRelative(BlockFace.UP)
            work.watch(anvil.block, event.player.uniqueId, 20L * 120, outlet) { item ->
                item == PylonItems.WROUGHT_IRON && anvil.present() && display.isValid && display.itemStack.isEmpty
            }
        }
    }

    private fun mix(event: PlayerInteractEvent, pot: MixingPot) {
        val held = event.item
        if (held != null && mixingTransfer(
                held.type, RebarItem.isRebarItem(held),
                held.type == Material.POTION && (held.itemMeta as? PotionMeta)?.basePotionType == PotionType.WATER,
            )
        ) return
        if (!accepts(event.player)) return
        val fluid = pot.fluidType ?: return
        val amount = pot.fluidAmount
        var produced: ItemStack? = null
        during[event] = { at, item -> if (at.block == pot.block) produced = item }
        after[event] = mixed@{
            if (!pot.present()) return@mixed
            val remaining = pot.fluidAmount
            val resultFluid = pot.fluidType
            if (produced == null && (resultFluid == null || resultFluid == fluid)) return@mixed
            val matched = MixingPotRecipe.RECIPE_TYPE.recipes.any { recipe ->
                if (!recipe.inputFluid().matches(fluid, amount)) return@any false
                when (val output = recipe.output()) {
                    is FluidOrItem.Item -> output.item == produced &&
                        abs(amount - remaining - recipe.inputFluid().amount) < 1E-6
                    is FluidWithAmount -> resultFluid != fluid && output.fluid == resultFluid && output.amount == remaining
                }
            }
            if (matched) completed(event.player)
        }
    }

    private fun observeDrop(event: PlayerInteractEvent, at: Location, radius: Double, matches: (ItemStack) -> Boolean) {
        var produced = false
        during[event] = { point, item ->
            if (point.world == at.world && point.distanceSquared(at) <= radius * radius && matches(item)) produced = true
        }
        after[event] = { if (produced) completed(event.player) }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onSpawn(event: ItemSpawnEvent) {
        if (during.isEmpty() && !work.expectsDrops) return
        val point = event.location
        val outlet = point.world.getBlockAt(point.blockX, manualDropY(point.y, event.entity.height), point.blockZ)
        val watched = work.expectsDrop(outlet)
        if (!watched && during.isEmpty()) return
        val entity = event.entity
        if (entity.thrower != null) return
        val item = entity.itemStack
        if (!event.isCancelled) during.values.singleOrNull()?.invoke(point, item)
        if (watched) work.drop(outlet, item, event.isCancelled)
    }

    private fun RebarBlock.present() = block.world.isChunkLoaded(block.x shr 4, block.z shr 4) &&
        BlockStorage.get(block) === this

    @EventHandler(priority = EventPriority.MONITOR)
    fun onBreak(event: RebarBlockBreakEvent) = work.cancel(event.block)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onUnload(event: RebarBlockUnloadEvent) = work.cancel(event.block)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) = work.forget(event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onWorldChange(event: PlayerChangedWorldEvent) = work.forget(event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDeath(event: PlayerDeathEvent) = work.forget(event.player.uniqueId)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLeave(event: PlayerJobLeaveEvent) {
        if (event.job.id == "machinist") work.forget(event.player.uniqueId)
    }

    override fun close() {
        HandlerList.unregisterAll(this)
        after.clear()
        during.clear()
        work.clear()
        tasks.close()
    }
}
