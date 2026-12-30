package ru.ruscrafting.ecojobs.industry

import org.bukkit.Material
import kotlin.math.floor

/** Both manual core drills drop from the centre of the second block below the drill body. */
internal fun manualDrillOutletY(machineY: Int): Int = machineY - 2

/** CraftWorld.dropItemNaturally positions the bottom of the entity half its height below the drop point. */
internal fun manualDropY(bottom: Double, height: Double): Int = floor(bottom + height / 2.0).toInt()

/** Only a net decrease of the original stack is evidence of consumption. */
internal fun consumedFromLoad(loaded: Int, left: Int, sameItem: Boolean): Int =
    if (loaded > 0 && left in 0 until loaded && (left == 0 || sameItem)) loaded - left else 0

internal fun matchesCrucibleYield(consumed: Int, unit: Double, increase: Double): Boolean =
    consumed > 0 && unit > 0.0 && unit < 1_000.0 && increase == consumed * unit

/** Rebar items bypass PylonUtils.handleFluidTankRightClick, even if they reuse a vanilla container. */
internal fun mixingTransfer(material: Material, rebarItem: Boolean, waterPotion: Boolean): Boolean =
    !rebarItem && when (material) {
        Material.BUCKET, Material.WATER_BUCKET, Material.LAVA_BUCKET, Material.GLASS_BOTTLE -> true
        Material.POTION -> waterPotion
        else -> false
    }
