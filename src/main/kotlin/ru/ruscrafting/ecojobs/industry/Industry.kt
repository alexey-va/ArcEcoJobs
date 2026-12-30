package ru.ruscrafting.ecojobs.industry

import org.bukkit.event.Listener
import org.bukkit.plugin.Plugin
import ru.arc.paper.runtime.PaperPluginRuntime
import ru.ruscrafting.ecojobs.paper.JobActivities

/** Keep optional Pylon, Rebar and InvUI classes out of the primary plugin class loader path. */
internal fun registerIndustry(plugin: Plugin, lifecycle: PaperPluginRuntime, work: JobActivities) {
    fun <T> install(listener: T) where T : Listener, T : AutoCloseable {
        plugin.server.pluginManager.registerEvents(lifecycle.own(listener), plugin)
    }
    install(PylonCrafting(plugin, work::canOperate, work::produced))
    install(MachineInputs(plugin, work::canOperate, work::produced))
    install(ManualMachines(plugin, work::canOperate, work::produced))
}
