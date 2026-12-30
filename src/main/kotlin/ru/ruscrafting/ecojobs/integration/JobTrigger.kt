package ru.ruscrafting.ecojobs.integration

import com.willfp.libreforge.toDispatcher
import com.willfp.libreforge.triggers.TriggerData
import com.willfp.libreforge.triggers.impl.TriggerGroupCustom
import org.bukkit.entity.Player

/** Drive EcoJobs XP, money, work filters and boosts through the same synchronous action. */
internal fun dispatchJobTrigger(player: Player, triggerId: String, value: Double, altValue: Double = 1.0) {
    val dispatcher = player.toDispatcher()
    val data = TriggerData(
        dispatcher = dispatcher,
        player = player,
        victim = null,
        block = null,
        event = null,
        location = player.location,
        projectile = null,
        velocity = null,
        item = null,
        text = null,
        value = value,
        altValue = altValue,
    )
    TriggerGroupCustom.create(triggerId).dispatch(dispatcher, data)
}
