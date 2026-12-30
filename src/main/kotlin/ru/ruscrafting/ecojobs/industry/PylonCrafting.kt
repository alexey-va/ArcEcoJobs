package ru.ruscrafting.ecojobs.industry

import io.github.pylonmc.rebar.event.RebarConfigurableRecipesLoadedEvent
import io.github.pylonmc.rebar.recipe.RecipeType
import io.github.pylonmc.rebar.recipe.ingredient.ItemChoice
import io.papermc.paper.event.inventory.ItemCraftedEvent
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.Plugin

internal class PylonCrafting(
    private val plugin: Plugin,
    private val accepts: (Player) -> Boolean,
    private val completed: (Player) -> Unit,
) : Listener, AutoCloseable {
    private var catalog = loadCatalog()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onRecipesLoaded(event: RebarConfigurableRecipesLoadedEvent) {
        catalog = loadCatalog()
    }

    private fun loadCatalog(): PylonCraftingCatalog? = try {
        val recipes = RecipeType.vanillaCraftingRecipes().mapNotNull { recipe ->
            if (recipe.key.namespace != "pylon") return@mapNotNull null
            val inputs = recipe.inputs.map { ingredient ->
                val choice = ingredient as? ItemChoice ?: return@mapNotNull null
                PylonCraftingCatalog.Input(choice.amount, choice::matchesIgnoringAmount)
            }
            PylonCraftingCatalog.Recipe(recipe.key, recipe.result.item, inputs)
        }
        PylonCraftingCatalog(recipes)
    } catch (failure: RuntimeException) {
        plugin.logger.warning("Pylon crafting rewards paused until recipes reload (${failure.javaClass.simpleName})")
        null
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onCrafted(event: ItemCraftedEvent) {
        if (catalog?.matches(event) == true && accepts(event.player)) completed(event.player)
    }

    override fun close() {
        HandlerList.unregisterAll(this)
        catalog = null
    }
}
