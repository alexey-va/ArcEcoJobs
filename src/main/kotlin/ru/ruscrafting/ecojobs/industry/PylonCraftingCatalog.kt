package ru.ruscrafting.ecojobs.industry

import io.papermc.paper.event.inventory.ItemCraftedEvent
import org.bukkit.Keyed
import org.bukkit.NamespacedKey
import org.bukkit.inventory.CraftingInventory
import org.bukkit.inventory.ItemStack

/** Snapshot for a single Rebar recipe generation. Only the payable outputs survive indexing. */
internal class PylonCraftingCatalog(recipes: List<Recipe>) {
    class Input(val amount: Int, val matchesIgnoringAmount: (ItemStack) -> Boolean)

    class Recipe(val key: NamespacedKey, val result: ItemStack, val inputs: List<Input>) {
        private val consumed = inputs.sumOf { it.amount.toLong() }
        private val produced = result.amount.toLong()

        fun formsCycleWith(other: Recipe): Boolean =
            consumed * other.consumed <= produced * other.produced &&
                inputs.all { it.matchesIgnoringAmount(other.result) } &&
                other.inputs.all { it.matchesIgnoringAmount(result) }
    }

    private val outputs: Map<NamespacedKey, ItemStack> = buildMap {
        val candidates = recipes.filter { recipe ->
            !recipe.result.isEmpty && recipe.inputs.isNotEmpty() && recipe.inputs.all { it.amount > 0 }
        }
        for (recipe in candidates) {
            require(put(recipe.key, recipe.result) == null) { "Ambiguous Pylon crafting key" }
        }
        // Include self-conversions. Even an already excluded recipe can form another pair.
        for ((i, first) in candidates.withIndex()) {
            for (j in i until candidates.size) {
                val second = candidates[j]
                if (first.formsCycleWith(second)) {
                    remove(first.key)
                    remove(second.key)
                }
            }
        }
    }

    fun matches(event: ItemCraftedEvent): Boolean {
        if (outputs.isEmpty()) return false
        // Paper supplies the current recipe for both take and quick-craft. The result slot may be empty.
        val inventory = event.player.openInventory.topInventory as? CraftingInventory ?: return false
        val key = (inventory.recipe as? Keyed)?.key ?: return false
        val expected = outputs[key] ?: return false
        return expected.isSimilar(event.craftedItem)
    }
}
