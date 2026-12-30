package ru.ruscrafting.ecojobs.industry

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.papermc.paper.event.inventory.ItemCraftedEvent
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.entity.Player
import org.bukkit.inventory.CraftingInventory
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.ShapelessRecipe
import org.bukkit.persistence.PersistentDataType
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.ecojobs.industry.PylonCraftingCatalog.Input
import ru.ruscrafting.ecojobs.industry.PylonCraftingCatalog.Recipe

class PylonCraftingCatalogTest : StringSpec({
    "normal and bulk takes require the current recipe and matching item metadata even after the result slot clears" {
        MockBukkitTestRuntime.open().use {
            val press = recipe("press", item("press"), input(item("plate")))
            val catalog = PylonCraftingCatalog(listOf(press))
            val table = CraftingTable()
            table.take(catalog, press) shouldBe true
            table.take(catalog, press, item("press", 16)) shouldBe true
            table.take(catalog, press, item("plate")) shouldBe false
            table.take(catalog, press, key = NamespacedKey.minecraft("press")) shouldBe false
            table.take(catalog, press, key = NamespacedKey("pylon", "unregistered")) shouldBe false
            table.take(PylonCraftingCatalog(emptyList()), press) shouldBe false
            every { table.inventory.recipe } returns null
            catalog.matches(ItemCraftedEvent(table.player, press.result)) shouldBe false
            every { table.player.openInventory.topInventory } returns mockk<Inventory>()
            catalog.matches(ItemCraftedEvent(table.player, press.result)) shouldBe false
        }
    }

    "exclude both ends of reversible packing including repeated slots, vanilla items and self-conversions" {
        MockBukkitTestRuntime.open().use {
            val ingot = item("tin")
            val block = item("tin_block")
            val charcoal = ItemStack(Material.CHARCOAL)
            val charcoalBlock = item("charcoal_block")
            val blocked = listOf(
                recipe("tin_block", block, *Array(9) { input(ingot) }),
                recipe("tin_from_block", item("tin", 9), input(block)),
                recipe("charcoal_block", charcoalBlock, input(charcoal, 9)),
                recipe("charcoal", ItemStack(Material.CHARCOAL, 9), input(charcoalBlock)),
                recipe("repack", item("wire"), input(item("wire"))),
                recipe("multiply", item("ore", 2), input(item("ore"))),
                recipe("no_inputs", item("free")),
            )
            val valid = recipe("tin_tool", item("tool"), input(ingot))
            val catalog = PylonCraftingCatalog(blocked + valid)
            val table = CraftingTable()
            blocked.forEach { table.take(catalog, it) shouldBe false }
            table.take(catalog, valid) shouldBe true
        }
    }

    "lossy recovery and recipes needing another ingredient remain payable" {
        MockBukkitTestRuntime.open().use {
            val valid = listOf(
                recipe("pack", item("bundle"), input(item("fiber"), 9)),
                recipe("recover", item("fiber", 8), input(item("bundle"))),
                recipe("make_plate", item("plate"), input(item("sheet"))),
                recipe("make_sheet", item("sheet", 2), input(item("plate")), input(item("resin"))),
            )
            val catalog = PylonCraftingCatalog(valid)
            val table = CraftingTable()
            valid.forEach { table.take(catalog, it) shouldBe true }
        }
    }
})

private fun item(id: String, amount: Int = 1) = ItemStack(Material.IRON_INGOT, amount).apply {
    editMeta { it.persistentDataContainer.set(NamespacedKey("pylon", "id"), PersistentDataType.STRING, id) }
}

private fun input(stack: ItemStack, amount: Int = 1) = Input(amount, stack::isSimilar)

private fun recipe(id: String, output: ItemStack, vararg inputs: Input) =
    Recipe(NamespacedKey("pylon", id), output, inputs.toList())

private class CraftingTable {
    val player = mockk<Player>()
    val inventory = mockk<CraftingInventory>()

    init {
        every { player.openInventory.topInventory } returns inventory
        every { inventory.result } returns null
        every { inventory.matrix } returns emptyArray()
    }

    fun take(catalog: PylonCraftingCatalog, recipe: Recipe, item: ItemStack = recipe.result, key: NamespacedKey = recipe.key): Boolean {
        every { inventory.recipe } returns ShapelessRecipe(key, recipe.result)
        return catalog.matches(ItemCraftedEvent(player, item))
    }
}
