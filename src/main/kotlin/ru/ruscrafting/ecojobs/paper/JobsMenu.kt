package ru.ruscrafting.ecojobs.paper

import com.destroystokyo.paper.profile.ProfileProperty
import com.willfp.ecojobs.jobs.Job
import net.luckperms.api.LuckPerms
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.SkullMeta
import org.bukkit.plugin.java.JavaPlugin
import ru.arc.core.BudgetedTaskQueue
import ru.arc.core.BukkitTaskScheduler
import ru.arc.core.LifecycleTaskScope
import ru.arc.core.whenCompleteSync
import ru.arc.paper.menu.PaperMenuConfiguration
import ru.arc.paper.menu.PaperMenuFrame
import ru.arc.paper.menu.PaperMenuRuntime
import ru.ruscrafting.ecojobs.boost.BoostService
import ru.ruscrafting.ecojobs.boost.VoucherService
import ru.ruscrafting.ecojobs.config.AddonSettings
import ru.ruscrafting.ecojobs.config.BoosterRegistry
import ru.ruscrafting.ecojobs.config.GuiItemDefinition
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.config.JobsMenuPresentation
import ru.ruscrafting.ecojobs.config.ShopCurrency
import ru.ruscrafting.ecojobs.domain.BoostInstance
import ru.ruscrafting.ecojobs.domain.BoostType
import ru.ruscrafting.ecojobs.domain.Multipliers
import ru.ruscrafting.ecojobs.earnings.EarningsReport
import ru.ruscrafting.ecojobs.earnings.EarningsService
import ru.ruscrafting.ecojobs.earnings.EarningsTotals
import ru.ruscrafting.ecojobs.earnings.localDate
import ru.ruscrafting.ecojobs.earnings.localDateTime
import ru.ruscrafting.ecojobs.integration.EcoJobsBridge
import ru.ruscrafting.ecojobs.integration.JobCost
import ru.ruscrafting.ecojobs.integration.JobJoinBlock
import ru.ruscrafting.ecojobs.integration.JobMembership
import ru.ruscrafting.ecojobs.integration.RankingEntry
import ru.ruscrafting.ecojobs.shop.BoosterShopService
import ru.ruscrafting.ecojobs.shop.PurchaseResult
import ru.ruscrafting.ecojobs.shop.PlayerShopDeliveryGateway
import java.text.DecimalFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import ru.ruscrafting.ecojobs.config.BoosterPreset
import kotlin.math.ceil

sealed interface JobsView {
    data object Main : JobsView
    data class Catalog(val activeOnly: Boolean, val page: Int, val back: JobsView) : JobsView
    data class JobCard(val jobId: String, val back: JobsView) : JobsView
    data class JoinConfirm(val back: JobCard) : JobsView
    data class LeaveConfirm(val jobId: String, val back: JobsView) : JobsView
    data class Levels(val jobId: String, val page: Int, val back: JobsView) : JobsView
    data class Earnings(
        val jobId: String, val page: Int, val back: JobsView,
        val dates: List<LocalDate> = emptyList(),
    ) : JobsView
    data class EarningsHours(val jobId: String, val date: LocalDate, val back: JobsView, val page: Int = 1) : JobsView
    data class LeaderboardSelector(val page: Int, val back: JobsView) : JobsView
    data class Leaderboard(val jobId: String?, val page: Int, val back: JobsView) : JobsView
    data class Boosts(val jobId: String?, val page: Int, val back: JobsView) : JobsView
    data class Help(val back: JobsView) : JobsView
    data class Admin(val back: JobsView) : JobsView
    data class Presets(val page: Int, val back: JobsView) : JobsView
    data class Shop(val page: Int, val back: JobsView, val offers: List<ShopOffer> = emptyList()) : JobsView
    data class ShopConfirm(val preset: BoosterPreset, val back: JobsView) : JobsView
}

data class ShopOffer(val preset: BoosterPreset, val affordable: Boolean, val paid: Boolean = false) {
    val price get() = requireNotNull(preset.price)
}

class JobsMenu(
    private val plugin: JavaPlugin,
    private val settings: () -> AddonSettings,
    private val locale: JobsLocale,
    private val ecoJobs: EcoJobsBridge,
    private val boosts: BoostService,
    private val boosters: () -> BoosterRegistry,
    private val vouchers: VoucherService,
    private val earnings: () -> EarningsService?,
    private val reload: () -> java.util.concurrent.CompletableFuture<Result<Unit>>,
    private val layouts: JobsMenuLayouts,
    dialogDisplay: JobsDialogDisplay? = null,
    private val escapeGoesBack: (Player) -> Boolean = { player ->
        plugin.server.servicesManager.load(LuckPerms::class.java)?.userManager
            ?.getUser(player.uniqueId)?.cachedData?.metaData?.getMetaValue("arc-menu-escape") != "close"
    },
    private val shop: BoosterShopService? = null,
) : AutoCloseable, Listener {
    internal companion object {
        const val MAIN_MENU_COMMAND = "menu"
    }

    private val number = DecimalFormat("#,##0.##")
    private val plain = PlainTextComponentSerializer.plainText()
    private val pendingClicks = mutableSetOf<java.util.UUID>()
    private val shopPurchases = mutableSetOf<java.util.UUID>()
    private val callbacks = LifecycleTaskScope(BukkitTaskScheduler(plugin))
    private val visits = mutableMapOf<java.util.UUID, Any>()
    private var replacingMenus = false
    private val menuRuntimeDelegate = lazy { PaperMenuRuntime(plugin, BukkitTaskScheduler(plugin), layouts.current()) }
    private val menuRuntime by menuRuntimeDelegate
    private val activeFrames = mutableMapOf<java.util.UUID, ActiveFrame>()
    /** Direct NPC/command entry closes on Escape; nested screens still return to their real parent. */
    private val directEntryViews = mutableMapOf<java.util.UUID, JobsView>()
    private val inventoryTransitions = mutableSetOf<java.util.UUID>()
    private val pendingInventoryReturns = mutableMapOf<java.util.UUID, ActiveFrame>()

    private val dialogDisplayDelegate = lazy { dialogDisplay ?: NativeJobsDialogDisplay(plugin) }
    private val dialogs by dialogDisplayDelegate
    private val presentations = mutableMapOf<java.util.UUID, JobsMenuPresentation>()
    private var listening = false
    private var adminMenu: JobsAdminMenu? = null

    internal fun installAdminActions(execute: (Player, List<String>, (List<Component>) -> Unit) -> Unit) {
        if (!listening) {
            plugin.server.pluginManager.registerEvents(this, plugin)
            listening = true
        }
        adminMenu = JobsAdminMenu(locale, boosters, execute, dialogs,
            { player -> dialogs.close(player) }, { player -> openRoot(player, JobsMenuPresentation.DIALOG) }, escapeGoesBack, ::adminStatus)
    }

    internal fun adminStatus(sender: CommandSender): Component {
        val config = settings()
        val enabled = shop != null && config.shop.enabled && config.redemptionStorage.enabled
        return locale.render("admin-dialog.overview", sender, mapOf(
            "presets" to locale.text(boosters().size),
            "shop" to locale.render(if (enabled) "admin-dialog.shop-on" else "admin-dialog.shop-off", sender),
        ))
    }

    internal fun openAdminCommand(player: Player, args: List<String>): Boolean {
        val command = args.firstOrNull()?.lowercase() ?: return false
        if (command !in setOf("admin", "help", "reload", "boosters", "booster", "boost", "diagnose")) return false
        if (command != "admin" && !JobsAdminMenu.canOpen(player)) return false
        val admin = adminMenu ?: return false
        dialogs.beginFlow(player)
        dismiss(player, closeDialog = false)
        admin.route(player, args)
        return true
    }

    private class ActiveFrame(
        val view: JobsView,
        val frame: PaperMenuFrame,
        val membership: JobMembership? = null,
        val leaderboard: LeaderboardPage? = null,
        val progress: ProgressPage? = null,
        var detailSlot: Int? = null,
        var revision: Long = 0,
        var processing: Boolean = false,
    )

    fun openRoot(player: Player, presentation: JobsMenuPresentation? = null) =
        openEntry(player, JobsView.Main, presentation ?: settings().menuPresentation)

    fun openShop(player: Player) = openEntry(player, JobsView.Shop(1, JobsView.Main), settings().menuPresentation)

    fun openBoosts(player: Player) = openEntry(player, JobsView.Boosts(null, 1, JobsView.Main), settings().menuPresentation)

    private fun openEntry(player: Player, view: JobsView, next: JobsMenuPresentation) {
        if (next == JobsMenuPresentation.DIALOG) dialogs.beginFlow(player)
        dismiss(player, closeDialog = next != JobsMenuPresentation.DIALOG)
        directEntryViews[player.uniqueId] = view
        presentations[player.uniqueId] = next
        open(player, view)
    }

    private fun usesDialog(player: Player) = presentations[player.uniqueId] == JobsMenuPresentation.DIALOG

    private fun dismiss(player: Player, closeDialog: Boolean = true) {
        if (!replacingMenus) visits.remove(player.uniqueId)
        adminMenu?.invalidate(player)
        activeFrames.remove(player.uniqueId)
        if (presentations.remove(player.uniqueId) == JobsMenuPresentation.DIALOG && closeDialog) dialogs.close(player)
        directEntryViews.remove(player.uniqueId)
        pendingInventoryReturns.remove(player.uniqueId)
        if (menuRuntimeDelegate.isInitialized()) menuRuntime.session(player)?.close()
    }

    @EventHandler
    fun onQuit(event: PlayerQuitEvent) {
        visits.remove(event.player.uniqueId)
        adminMenu?.invalidate(event.player)
        activeFrames.remove(event.player.uniqueId)
        presentations.remove(event.player.uniqueId)
        directEntryViews.remove(event.player.uniqueId)
        pendingInventoryReturns.remove(event.player.uniqueId)
        pendingClicks.remove(event.player.uniqueId)
    }

    @EventHandler
    fun onInventoryClose(event: InventoryCloseEvent) {
        // Inventory transitions close the old inventory before publishing their frame.
        if (presentations[event.player.uniqueId] == JobsMenuPresentation.INVENTORY) {
            val playerId = event.player.uniqueId
            val active = activeFrames.remove(playerId)
            presentations.remove(event.player.uniqueId)
            if (playerId in inventoryTransitions) {
                pendingInventoryReturns.remove(playerId)
                return
            }
            if (!replacingMenus && event.reason == InventoryCloseEvent.Reason.PLAYER) visits.remove(playerId)
            if (event.reason != InventoryCloseEvent.Reason.PLAYER || active == null) {
                directEntryViews.remove(playerId)
                pendingInventoryReturns.remove(playerId)
                return
            }
            val player = event.player as? Player ?: return
            val parent = parentView(active.view)
            if (escapeGoesBack(player) && parent != null && !isDirectEntry(playerId, active.view)) {
                pendingInventoryReturns[playerId] = active
                plugin.server.scheduler.runTask(plugin, Runnable {
                    if (pendingInventoryReturns[playerId] !== active || !player.isOnline) return@Runnable
                    val topType = runCatching { player.openInventory.topInventory.type }.getOrNull()
                    if (topType != null && topType != InventoryType.CRAFTING) {
                        pendingInventoryReturns.remove(playerId)
                        return@Runnable
                    }
                    pendingInventoryReturns.remove(playerId)
                    presentations[playerId] = JobsMenuPresentation.INVENTORY
                    open(player, parent)
                })
            } else {
                directEntryViews.remove(playerId)
            }
        }
    }

    fun open(player: Player, view: JobsView = JobsView.Main) {
        visits[player.uniqueId] = Any()
        // A new screen supersedes any deferred Escape return scheduled by the prior screen.
        pendingInventoryReturns.remove(player.uniqueId)
        adminMenu?.invalidate(player)
        if (!listening) {
            plugin.server.pluginManager.registerEvents(this, plugin)
            listening = true
        }
        presentations.putIfAbsent(player.uniqueId, settings().menuPresentation)
        when (view) {
            JobsView.Main -> openMain(player)
            is JobsView.Catalog -> openCatalog(player, view)
            is JobsView.JobCard -> openJobCard(player, view)
            is JobsView.JoinConfirm -> openJoin(player, view)
            is JobsView.LeaveConfirm -> openLeave(player, view)
            is JobsView.Levels -> openLevels(player, view)
            is JobsView.Earnings -> openEarnings(player, view)
            is JobsView.EarningsHours -> openEarningsHours(player, view)
            is JobsView.LeaderboardSelector -> openLeaderboardSelector(player, view)
            is JobsView.Leaderboard -> openLeaderboard(player, view)
            is JobsView.Boosts -> openBoosts(player, view)
            is JobsView.Help -> openHelp(player, view)
            is JobsView.Admin -> openAdmin(player, view)
            is JobsView.Presets -> openPresets(player, view)
            is JobsView.Shop -> openShop(player, view)
            is JobsView.ShopConfirm -> openShopConfirm(player, view)
        }
    }

    private fun dispatchClick(player: Player, view: JobsView, slot: Int) {
        val expected = activeFrames[player.uniqueId] ?: return
        if (!pendingClicks.add(player.uniqueId)) return
        val action = Runnable {
            try {
                if (!player.isOnline || activeFrames[player.uniqueId] !== expected) return@Runnable
                if (!usesDialog(player) && menuRuntime.session(player) == null) return@Runnable
                if (!player.hasPermission("arcecojobs.use")) {
                    dismiss(player)
                    player.sendMessage(locale.render("message.no-permission", player))
                    return@Runnable
                }
                when (view) {
                    JobsView.Main -> clickMain(player, slot)
                    is JobsView.Catalog -> clickCatalog(player, view, slot)
                    is JobsView.JobCard -> clickJobCard(player, view, slot)
                    is JobsView.JoinConfirm -> clickJoin(player, view, slot)
                    is JobsView.LeaveConfirm -> clickLeave(player, view, slot)
                    is JobsView.Levels -> clickPaged(player, view, slot, pageCount(ecoJobs.job(view.jobId)?.maxLevel ?: 0, content(view, player).size))
                    is JobsView.Earnings -> clickEarnings(player, view, slot)
                    is JobsView.EarningsHours -> if (slot == element(view, "back")) open(player, view.back)
                    is JobsView.LeaderboardSelector -> clickLeaderboardSelector(player, view, slot)
                    is JobsView.Leaderboard -> clickPaged(
                        player,
                        view,
                        slot,
                        expected.leaderboard?.pages ?: 1,
                    )
                    is JobsView.Boosts -> clickPaged(player, view, slot, pageCount(applicableBoosts(player, view.jobId).size, content(view, player).size))
                    is JobsView.Help -> if (slot == element(view, "back")) open(player, view.back)
                    is JobsView.Admin -> clickAdmin(player, view, slot)
                    is JobsView.Presets -> clickPresets(player, view, slot)
                    is JobsView.Shop -> clickShop(player, view, slot)
                    is JobsView.ShopConfirm -> clickShopConfirm(player, view, slot)
                }
            } finally {
                pendingClicks.remove(player.uniqueId)
                // Core consumes the whole registration, including rejected/no-op actions.
                if (usesDialog(player) && activeFrames[player.uniqueId] === expected) showDialog(player, expected)
            }
        }
        // Native callbacks must open their child before Core's dispatch scope ends.
        // Inventory events still defer mutations until the event has completed.
        if (usesDialog(player)) action.run() else plugin.server.scheduler.runTask(plugin, action)
    }

    fun replaceMenus(candidate: PaperMenuConfiguration) {
        layouts.replace(candidate)
        replacingMenus = true
        try {
            activeFrames.keys.toList().mapNotNull(Bukkit::getPlayer).forEach(::dismiss)
            if (menuRuntimeDelegate.isInitialized()) menuRuntime.replace(candidate)
        } finally { replacingMenus = false }
    }

    override fun close() {
        callbacks.close()
        shopPurchases.clear()
        visits.clear()
        activeFrames.keys.toList().mapNotNull(Bukkit::getPlayer).forEach(::dismiss)
        adminMenu?.clear()
        activeFrames.clear()
        presentations.clear()
        directEntryViews.clear()
        pendingInventoryReturns.clear()
        pendingClicks.clear()
        if (menuRuntimeDelegate.isInitialized()) menuRuntime.close()
        if (dialogDisplayDelegate.isInitialized()) dialogs.close()
        if (listening) HandlerList.unregisterAll(this)
    }

    private fun openMain(player: Player) {
        val view = JobsView.Main
        val inventory = inventory(player, view, "menu.main.title")
        val active = ecoJobs.activeJobs(player)
        val limit = ecoJobs.limit(player)
        inventory.setItem(element(view, "profile"), playerHead(player, "menu.main.profile-name", "menu.main.profile-lore", mapOf(
            "player" to text(player.name),
            "active" to text(active.size),
            "limit" to text(limit),
            "level" to text(ecoJobs.totalLevel(player)),
        )))
        inventory.setItem(element(view, "catalog"), item(settings().guiItems.catalog, player, "menu.main.catalog-name", "menu.main.catalog-lore"))
        if (active.isNotEmpty() || !usesDialog(player)) inventory.setItem(element(view, "active"), item(settings().guiItems["main-active"], player, "menu.main.active-name", "menu.main.active-lore", mapOf(
            "active" to text(active.size),
        )))
        inventory.setItem(element(view, "leaderboard"), item(settings().guiItems["main-leaderboard"], player, "menu.main.leaderboard-name", "menu.main.leaderboard-lore"))
        inventory.setItem(element(view, "boosts"), item(settings().guiItems["main-boosts"], player, "menu.main.boosts-name", "menu.main.boosts-lore", mapOf(
            "count" to text(boosts.active(player).size),
        )))
        if (settings().shop.enabled) inventory.setItem(element(view, "shop"), item(settings().guiItems["main-shop"], player, "menu.main.shop-name", "menu.main.shop-lore"))
        inventory.setItem(element(view, "help"), item(settings().guiItems["main-help"], player, "menu.main.help-name", "menu.main.help-lore"))
        inventory.setItem(element(view, "back"), backItem(player))
        if (JobsAdminMenu.canOpen(player)) {
            inventory.setItem(element(view, "admin"), item(settings().guiItems["main-admin"], player, "menu.main.admin-name", "menu.main.admin-lore"))
        }
        show(player, view, inventory)
    }

    internal fun clickMain(player: Player, slot: Int) {
        val view = JobsView.Main
        when (slot) {
            element(view, "catalog") -> open(player, JobsView.Catalog(false, 1, view))
            element(view, "active") -> open(player, JobsView.Catalog(true, 1, view))
            element(view, "leaderboard") -> open(player, JobsView.LeaderboardSelector(1, view))
            element(view, "boosts") -> open(player, JobsView.Boosts(null, 1, view))
            element(view, "shop") -> open(player, JobsView.Shop(1, view))
            element(view, "help") -> open(player, JobsView.Help(view))
            element(view, "back") -> {
                // The ARC root replaces the current dialog directly; closing first resets the mouse.
                dismiss(player, closeDialog = !usesDialog(player))
                player.performCommand(MAIN_MENU_COMMAND)
            }
            element(view, "admin") -> if (JobsAdminMenu.canOpen(player)) open(player, JobsView.Admin(view))
        }
    }

    private fun openCatalog(player: Player, view: JobsView.Catalog) {
        val jobs = ecoJobs.jobs().filter { !view.activeOnly || ecoJobs.active(player, it) }
        val content = content(view, player)
        val pages = pageCount(jobs.size, content.size)
        val current = view.copy(page = view.page.coerceIn(1, pages))
        val inventory = inventory(player, current, if (view.activeOnly) "menu.catalog.title-active" else "menu.catalog.title")
        val visibleJobs = jobs.page(current.page, content.size)
        val workerCounts = ecoJobs.onlineWorkerCounts(visibleJobs)
        val compact = view.activeOnly && usesDialog(player)
        val labels = mutableMapOf<Int, Component>()
        visibleJobs.forEachIndexed { index, job ->
            val state = when {
                ecoJobs.active(player, job) -> locale.render("menu.catalog.state-active", player)
                ecoJobs.has(player, job) -> locale.render("menu.catalog.state-available", player)
                else -> locale.render("menu.catalog.state-locked", player)
            }
            val level = ecoJobs.level(player, job)
            if (compact) labels[content[index]] = JobsMainLayout.activeProfession(
                job.id, titleText(ecoJobs.name(job)), locale.render("dialog.levels.short", player, mapOf("level" to text(level))),
            )
            inventory.setItem(content[index], jobItem(job, player, "menu.catalog.job-lore", mapOf(
                "description" to ecoJobs.description(job),
                "level" to text(level),
                "max" to text(job.maxLevel),
                "state" to state,
                "workers" to text(workerCounts[index]),
            )))
        }
        if (jobs.isEmpty()) inventory.setItem(element(current, "empty"), if (view.activeOnly) {
            item(settings().guiItems["empty"], player, "menu.catalog.empty-name", "menu.catalog.empty-lore")
        } else item(settings().guiItems["empty"], player, "menu.catalog.no-jobs"))
        navigation(inventory, player, current, current.page, pages)
        val progress = if (compact && jobs.isNotEmpty()) {
            val profile = locale.lines("menu.main.profile-lore", player, mapOf(
                "player" to text(player.name), "active" to text(jobs.size), "limit" to text(ecoJobs.limit(player)),
                "level" to text(ecoJobs.totalLevel(player)),
            )).dropWhile { plain.serialize(it).isBlank() }
            ProgressPage(listOf(JobsProgressLayout.panel(
                JobsDialogStyle.text(Component.join(net.kyori.adventure.text.JoinConfiguration.newlines(), profile)),
                ru.arc.paper.menu.DialogTables.PanelSkin.COCOA,
            )), labels)
        } else null
        show(player, current, inventory, progress = progress)
    }

    private fun clickCatalog(player: Player, view: JobsView.Catalog, slot: Int) {
        val jobs = ecoJobs.jobs().filter { !view.activeOnly || ecoJobs.active(player, it) }
        val content = content(view, player)
        val index = content.indexOf(slot)
        if (index >= 0) jobs.getOrNull((view.page - 1) * content.size + index)?.let {
            open(player, JobsView.JobCard(it.id, view))
            return
        }
        clickPaged(player, view, slot, pageCount(jobs.size, content.size))
    }

    private fun openJobCard(player: Player, view: JobsView.JobCard) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val inventory = inventory(player, view, "menu.job.title", mapOf("job" to titleText(ecoJobs.name(job))))
        val membership = ecoJobs.membership(player, job)
        val active = membership.active
        val conditions = membershipText(player, membership)
        val state = locale.render(
            when {
                active -> "menu.catalog.state-active"
                membership.canJoin -> "menu.catalog.state-available"
                membership.joinBlock == JobJoinBlock.LOCKED -> "menu.catalog.state-locked"
                else -> "menu.catalog.state-unavailable"
            },
            player,
        )
        val level = ecoJobs.level(player, job)
        val maximum = if (level >= job.maxLevel) locale.render("menu.job.maximum", player) else null
        // Older inventory translations use the individual values instead of <experience>.
        val experienceValues = mapOf(
            "xp" to text(locale.jobNumber(ecoJobs.xp(player, job), player)),
            "required" to (maximum ?: text(ecoJobs.requiredXp(player, job))),
            "progress" to if (maximum != null) text(100)
                else text(locale.jobNumber((ecoJobs.progress(player, job) * 100).coerceIn(0.0, 100.0), player)),
        )
        val experience = maximum ?: locale.render("menu.job.experience", player, experienceValues)
        val overview = if (usesDialog(player)) "dialog.job.overview" else "menu.job.overview-lore"
        inventory.setItem(element(view, "overview"), jobItem(job, player, overview, mapOf(
            "job" to ecoJobs.name(job),
            "description" to ecoJobs.description(job),
            "level" to text(level),
            "max" to text(job.maxLevel),
            "experience" to experience,
            "state" to state,
        ) + conditions + experienceValues, "menu.job.overview-name", mapOf("job" to ecoJobs.name(job)),
            loreBlocks = if (usesDialog(player)) mapOf("rewards" to ecoJobs.rewards(player, job, level.coerceAtLeast(1))) else emptyMap(),
        ))
        inventory.setItem(element(view, "scale"), item(settings().guiItems["job-scale"], player, "menu.job.scale-name", "menu.job.scale-lore", mapOf("max" to text(job.maxLevel))))
        inventory.setItem(element(view, "earnings"), earningsSummaryItem(player, null))
        inventory.setItem(element(view, "leaderboard"), item(settings().guiItems["job-leaderboard"], player, "menu.job.leaderboard-name", "menu.job.leaderboard-lore", mapOf(
            "rank" to text(ecoJobs.rank(player, job)?.toString() ?: "—"),
        )))
        inventory.setItem(element(view, "boosts"), item(settings().guiItems["job-boosts"], player, "menu.job.boosts-name", "menu.job.boosts-lore", mapOf(
            "xp_multiplier" to text(formatMultiplier(boosts.multiplier(player, job.id, BoostType.XP))),
            "money_multiplier" to text(formatMultiplier(boosts.multiplier(player, job.id, BoostType.MONEY))),
        )))
        when {
            active -> inventory.setItem(element(view, "action"), item(settings().guiItems["job-leave"], player, "menu.job.leave-name", "menu.job.leave-lore", conditions))
            membership.canJoin -> inventory.setItem(element(view, "action"), item(settings().guiItems["job-join"], player,
                if (membership.joinCost.free) "menu.job.join-name" else "menu.job.review-name", "menu.job.join-lore", conditions))
            else -> inventory.setItem(element(view, "action"), item(settings().guiItems["job-unavailable"], player, "menu.job.unavailable-name", "menu.job.unavailable-lore", conditions))
        }
        inventory.setItem(element(view, "back"), backItem(player))
        show(player, view, inventory, membership)
        loadEarnings(player, view) { report ->
            updateFrame(player, view) { it.setItem(element(view, "earnings"), earningsSummaryItem(player, report)) }
        }
    }

    private fun clickJobCard(player: Player, view: JobsView.JobCard, slot: Int) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        when (slot) {
            element(view, "earnings") -> if (settings().earnings.enabled) open(player, JobsView.Earnings(job.id, 1, view))
            element(view, "scale") -> {
                val levels = JobsView.Levels(job.id, 1, view)
                open(player, levels.copy(page = levelPage(ecoJobs.level(player, job), levels, player)))
            }
            element(view, "leaderboard") -> open(player, JobsView.Leaderboard(job.id, 1, view))
            element(view, "boosts") -> open(player, JobsView.Boosts(job.id, 1, view))
            element(view, "action") -> {
                val membership = ecoJobs.membership(player, job)
                if (membershipChanged(player, view, membership)) return
                when {
                    membership.active -> open(player, JobsView.LeaveConfirm(job.id, view))
                    !membership.canJoin -> {
                        player.sendMessage(locale.render("message.join-failed", player,
                            mapOf("job" to ecoJobs.name(job), "reason" to joinReason(player, membership))))
                        open(player, view)
                    }
                    !membership.joinCost.free -> open(player, JobsView.JoinConfirm(view))
                    else -> join(player, job, view)
                }
            }
            element(view, "back") -> open(player, view.back)
        }
    }

    private fun openJoin(player: Player, view: JobsView.JoinConfirm) {
        val job = ecoJobs.job(view.back.jobId) ?: return open(player, view.back)
        val membership = ecoJobs.membership(player, job)
        if (!membership.canJoin || membership.joinCost.free) return open(player, view.back)
        val frame = inventory(player, view, "menu.job.confirm-title")
        val values = membershipText(player, membership) + ("job" to ecoJobs.name(job))
        frame.setItem(element(view, "confirm"), item(settings().guiItems.confirm, player,
            "menu.job.confirm-name", "menu.job.confirm-lore", values))
        frame.setItem(element(view, "cancel"), backItem(player))
        show(player, view, frame, membership)
    }

    private fun clickJoin(player: Player, view: JobsView.JoinConfirm, slot: Int) {
        if (slot == element(view, "cancel")) return open(player, view.back)
        if (slot != element(view, "confirm")) return
        val job = ecoJobs.job(view.back.jobId) ?: return open(player, view.back)
        val membership = ecoJobs.membership(player, job)
        if (membershipChanged(player, view, membership)) return
        if (!membership.canJoin || membership.joinCost.free) return open(player, view.back)
        join(player, job, view.back)
    }

    private fun join(player: Player, job: Job, card: JobsView.JobCard) {
        if (ecoJobs.join(player, job)) {
            player.sendMessage(locale.render("message.joined", player, mapOf("job" to ecoJobs.name(job))))
        } else {
            player.sendMessage(locale.render("message.join-failed", player,
                mapOf("job" to ecoJobs.name(job), "reason" to joinReason(player, ecoJobs.membership(player, job)))))
        }
        open(player, card)
    }

    private fun openLeave(player: Player, view: JobsView.LeaveConfirm) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val membership = ecoJobs.membership(player, job)
        if (!membership.active) return open(player, view.back)
        val inventory = inventory(player, view, "menu.leave.title", mapOf("job" to titleText(ecoJobs.name(job))))
        val conditions = membershipText(player, membership) + ("job" to ecoJobs.name(job))
        val available = membership.leaveCost.affordable
        inventory.setItem(element(view, "confirm"), item(
            if (available) settings().guiItems.confirm else settings().guiItems["job-unavailable"], player,
            when {
                !available -> "menu.leave.unavailable-name"
                membership.leaveCost.free -> "menu.leave.confirm-name"
                else -> "menu.leave.confirm-paid"
            },
            if (available) "menu.leave.confirm-lore" else "menu.leave.unavailable-lore", conditions,
        ))
        inventory.setItem(element(view, "cancel"), item(settings().guiItems.cancel, player, "menu.leave.cancel-name", "menu.leave.cancel-lore"))
        show(player, view, inventory, membership)
    }

    private fun clickLeave(player: Player, view: JobsView.LeaveConfirm, slot: Int) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        when (slot) {
            element(view, "confirm") -> {
                val membership = ecoJobs.membership(player, job)
                if (membershipChanged(player, view, membership)) return
                if (membership.active && membership.leaveCost.affordable && ecoJobs.leave(player, job)) {
                    player.sendMessage(locale.render("message.left", player, mapOf("job" to ecoJobs.name(job))))
                    open(player, JobsView.JobCard(job.id, (view.back as? JobsView.JobCard)?.back ?: JobsView.Main))
                } else {
                    player.sendMessage(locale.render("message.leave-failed", player,
                        mapOf("job" to ecoJobs.name(job), "reason" to leaveReason(player, ecoJobs.membership(player, job)))))
                    open(player, view)
                }
            }
            element(view, "cancel") -> open(player, view.back)
        }
    }

    private fun membershipText(player: Player, membership: JobMembership): Map<String, Component> = mapOf(
        "free" to text((membership.limit - membership.usedSlots).coerceAtLeast(0)),
        "join_price" to costText(player, membership.joinCost),
        "leave_price" to costText(player, membership.leaveCost),
        "retention" to locale.render(if (membership.resetsProgress) "menu.job.progress-reset" else "menu.job.progress-kept", player),
        "join_reason" to joinReason(player, membership),
        "leave_reason" to leaveReason(player, membership),
    )

    private fun costText(player: Player, cost: JobCost): Component = when {
        cost.free -> locale.render("menu.job.cost-free", player)
        cost.coins -> locale.render("menu.job.cost-coins", player, mapOf("amount" to text(number.format(cost.value))))
        else -> cost.display
    }

    private fun joinReason(player: Player, membership: JobMembership): Component = when (membership.joinBlock) {
        JobJoinBlock.LOCKED -> locale.render("menu.job.blocked-locked", player)
        JobJoinBlock.FULL -> locale.render("menu.job.blocked-full", player,
            mapOf("used" to text(membership.usedSlots), "limit" to text(membership.limit)))
        JobJoinBlock.PRICE -> priceReason(player, membership.joinCost)
        else -> locale.render("menu.job.blocked-unavailable", player)
    }

    private fun leaveReason(player: Player, membership: JobMembership): Component = when {
        !membership.active -> locale.render("menu.job.blocked-inactive", player)
        !membership.leaveCost.affordable -> priceReason(player, membership.leaveCost)
        else -> locale.render("menu.job.blocked-unavailable", player)
    }

    private fun priceReason(player: Player, cost: JobCost): Component = locale.render(
        if (cost.coins) "menu.job.blocked-coins" else "menu.job.blocked-cost", player,
        mapOf("price" to costText(player, cost)),
    )

    private fun membershipChanged(player: Player, view: JobsView, current: JobMembership): Boolean {
        val shown = activeFrames[player.uniqueId]?.membership ?: return false
        val leaving = view is JobsView.LeaveConfirm
        val changed = shown.active != current.active || if (leaving) {
            !shown.leaveCost.sameTerms(current.leaveCost) || shown.resetsProgress != current.resetsProgress
        } else !shown.joinCost.sameTerms(current.joinCost) || view is JobsView.JoinConfirm &&
            (!shown.leaveCost.sameTerms(current.leaveCost) || shown.resetsProgress != current.resetsProgress)
        if (changed) {
            player.sendMessage(locale.render("message.conditions-changed", player))
            open(player, view)
        }
        return changed
    }

    private fun openLevels(player: Player, view: JobsView.Levels) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val content = content(view, player)
        val pages = pageCount(job.maxLevel, content.size)
        val currentView = view.copy(page = view.page.coerceIn(1, pages))
        val inventory = inventory(player, currentView, "menu.levels.title", mapOf("job" to titleText(ecoJobs.name(job))))
        val playerLevel = ecoJobs.level(player, job)
        val requirements = linkedMapOf<Int, Pair<Int, Double>>()
        ((currentView.page - 1) * content.size + 1..minOf(currentView.page * content.size, job.maxLevel)).forEachIndexed { index, level ->
            val state = when {
                level < playerLevel -> Triple("level-reached", "menu.levels.reached-name", "menu.levels.status-reached")
                level == playerLevel -> Triple("level-current", "menu.levels.current-name", "menu.levels.status-current")
                else -> Triple("level-future", "menu.levels.future-name", "menu.levels.status-future")
            }
            val required = job.getExpForLevel(level)
            requirements[content[index]] = level to required
            val rewards = ecoJobs.rewards(player, job, level).ifEmpty { listOf(locale.render("menu.levels.no-rewards", player)) }
            inventory.setItem(content[index], item(settings().guiItems[state.first], player, state.second, "menu.levels.lore", mapOf(
                "level" to text(level),
                "required" to text(if (required.isFinite()) locale.jobNumber(required, player) else "—"),
                "status" to locale.render(state.third, player),
            ), loreBlocks = mapOf("rewards" to rewards)))
        }
        navigation(inventory, player, currentView, currentView.page, pages)
        val progress = if (usesDialog(player)) {
            val target = if (playerLevel < job.maxLevel) job.getExpForLevel(playerLevel + 1)
                .takeIf { it.isFinite() && it > 0 } else null
            JobsProgressLayout(player, locale).levels(
                playerLevel, job.maxLevel, ecoJobs.xp(player, job), target, requirements,
            )
        } else null
        show(player, currentView, inventory, progress = progress)
    }

    private fun openEarnings(player: Player, view: JobsView.Earnings) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val inventory = inventory(
            player,
            view,
            "menu.earnings.title",
            mapOf("job" to titleText(ecoJobs.name(job))),
        )
        inventory.setItem(element(view, "status"), earningsLoadingItem(player))
        inventory.setItem(element(view, "back"), backItem(player))
        show(player, view, inventory)
        loadEarnings(player, view) { report -> renderEarnings(player, view, report) }
    }

    private fun renderEarnings(player: Player, view: JobsView.Earnings, report: EarningsReport) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val content = content(view, player)
        val now = ZonedDateTime.now(report.zoneId)
        val today = now.toLocalDate()
        val retention = settings().earnings.retentionDays
        val first = today.minusDays(retention - 1L)
        val days = report.hourly.groupingBy { it.localDate(report.zoneId) }
            .fold(EarningsTotals()) { sum, entry -> sum + entry.totals }
            .filter { (date, totals) -> date in first..today && !totals.empty }
        val dates = if (usesDialog(player)) days.keys.sortedDescending()
            else List(retention) { today.minusDays(it.toLong()) }
        val pages = pageCount(dates.size, content.size)
        val current = view.copy(page = view.page.coerceIn(1, pages), dates = dates)
        val inventory = inventory(
            player,
            current,
            "menu.earnings.title",
            mapOf("job" to titleText(ecoJobs.name(job))),
        )
        val visible = dates.page(current.page, content.size)
        val progress = if (usesDialog(player)) {
            JobsProgressLayout(player, locale).history(
                days, today, report.forHour(today, now.hour), retention, content.zip(visible).toMap(), current.page, pages,
            )
        } else {
            inventory.setItem(element(current, "summary"), earningsSummaryItem(player, report))
            null
        }
        visible.forEachIndexed { index, date ->
            val totals = days[date] ?: EarningsTotals()
            inventory.setItem(
                content[index],
                item(
                    settings().guiItems[if (totals.empty) "earnings-day-empty" else "earnings-day-active"],
                    player,
                    if (date == today) "menu.earnings.today-name" else "menu.earnings.day-name",
                    "menu.earnings.day-lore",
                    earningsValues(player, totals) + ("date" to text(formatDate(date))),
                ),
            )
        }
        navigation(inventory, player, current, current.page, pages)
        replaceFrame(player, view, current, inventory, progress = progress)
    }

    private fun clickEarnings(player: Player, view: JobsView.Earnings, slot: Int) {
        val content = content(view, player)
        val index = content.indexOf(slot)
        // The player may leave the menu open across midnight. Use the date they actually saw.
        val date = when {
            index >= 0 -> view.dates.getOrNull((view.page - 1) * content.size + index)
            slot == element(view, "summary") -> view.dates.firstOrNull()
            else -> null
        }
        if (date != null) return open(player, JobsView.EarningsHours(view.jobId, date, view))
        clickPaged(player, view, slot, pageCount(view.dates.size, content.size))
    }

    private fun openEarningsHours(player: Player, view: JobsView.EarningsHours) {
        val job = ecoJobs.job(view.jobId) ?: return open(player, view.back)
        val inventory = inventory(
            player,
            view,
            "menu.earnings.hours-title",
            mapOf("job" to titleText(ecoJobs.name(job)), "date" to text(formatDate(view.date))),
        )
        inventory.setItem(element(view, "status"), earningsLoadingItem(player))
        inventory.setItem(element(view, "back"), backItem(player))
        show(player, view, inventory)
        loadEarnings(player, view) { report ->
            val rendered = inventory(
                player,
                view,
                "menu.earnings.hours-title",
                mapOf("job" to titleText(ecoJobs.name(job)), "date" to text(formatDate(view.date))),
            )
            if (usesDialog(player)) {
                val hours = report.hourly.mapNotNull { entry ->
                    val local = entry.localDateTime(report.zoneId)
                    if (local.toLocalDate() == view.date && !entry.totals.empty) local.hour to entry.totals else null
                }.groupingBy { it.first }.fold(EarningsTotals()) { sum, entry -> sum + entry.second }
                val progress = JobsProgressLayout(player, locale).hours(view.date, report.zoneId, hours, view.page)
                rendered.setItem(element(view, "back"), backItem(player))
                replaceFrame(player, view, view, rendered, progress = progress)
                return@loadEarnings
            }
            rendered.setItem(element(view, "summary"), item(
                settings().guiItems["earnings-loading"],
                player,
                "menu.earnings.day-summary-name",
                "menu.earnings.day-summary-lore",
                earningsValues(player, report.forDate(view.date)) + ("date" to text(formatDate(view.date))),
            ))
            (0..23).forEach { hour ->
                val totals = report.forHour(view.date, hour)
                rendered.setItem(
                    content(view, player)[hour],
                    item(
                        settings().guiItems[if (totals.empty) "earnings-hour-empty" else "earnings-hour-active"],
                        player,
                        "menu.earnings.hour-name",
                        "menu.earnings.hour-lore",
                        earningsValues(player, totals) + mapOf(
                            "from" to text(hourLabel(hour)),
                            "to" to text(hourLabel((hour + 1) % 24)),
                        ),
                    ),
                )
            }
            rendered.setItem(element(view, "back"), backItem(player))
            replaceFrame(player, view, view, rendered)
        }
    }

    private fun loadEarnings(player: Player, view: JobsView, render: (EarningsReport) -> Unit) {
        val expected = activeFrames[player.uniqueId] ?: return
        val service = earnings()
        if (!settings().earnings.enabled || service == null) {
            updateFrame(player, view) { it.setItem(earningsSlot(view), earningsUnavailableItem(player)) }
            return
        }
        val jobId = when (view) {
            is JobsView.JobCard -> view.jobId
            is JobsView.Earnings -> view.jobId
            is JobsView.EarningsHours -> view.jobId
            else -> return
        }
        service.report(player.uniqueId, jobId).whenComplete { report, failure ->
            if (!plugin.isEnabled) return@whenComplete
            plugin.server.scheduler.runTask(plugin, Runnable {
                if (!player.isOnline || activeFrames[player.uniqueId] !== expected) return@Runnable
                if (failure == null) render(report) else {
                    updateFrame(player, view) { it.setItem(earningsSlot(view), earningsUnavailableItem(player)) }
                }
            })
        }
    }

    private fun earningsSummaryItem(player: Player, report: EarningsReport?): ItemStack {
        if (!settings().earnings.enabled || earnings() == null) return earningsUnavailableItem(player)
        if (report == null) return earningsLoadingItem(player)
        val now = ZonedDateTime.now(settings().earnings.zoneId)
        val today = report.forDate(now.toLocalDate())
        val hour = report.forHour(now.toLocalDate(), now.hour)
        val week = (0L..6L).fold(EarningsTotals()) { total, daysAgo ->
            total + report.forDate(now.toLocalDate().minusDays(daysAgo))
        }
        return item(
            settings().guiItems["earnings-summary"],
            player,
            "menu.earnings.summary-name",
            "menu.earnings.summary-lore",
            mapOf(
                "today_money" to text(locale.jobNumber(today.money, player)),
                "today_xp" to text(locale.jobNumber(today.xp, player)),
                "hour_money" to text(locale.jobNumber(hour.money, player)),
                "hour_xp" to text(locale.jobNumber(hour.xp, player)),
                "week_money" to text(locale.jobNumber(week.money, player)),
                "week_xp" to text(locale.jobNumber(week.xp, player)),
            ),
        )
    }

    private fun earningsLoadingItem(player: Player): ItemStack =
        item(settings().guiItems["earnings-loading"], player, "menu.earnings.loading-name", "menu.earnings.loading-lore")

    private fun earningsUnavailableItem(player: Player): ItemStack =
        item(settings().guiItems["earnings-unavailable"], player, "menu.earnings.unavailable-name", "menu.earnings.unavailable-lore")

    private fun earningsValues(player: Player, totals: EarningsTotals): Map<String, Component> = mapOf(
        "money" to text(locale.jobNumber(totals.money, player)),
        "xp" to text(locale.jobNumber(totals.xp, player)),
    )

    private fun formatDate(date: LocalDate): String = "%02d.%02d.%04d".format(date.dayOfMonth, date.monthValue, date.year)
    private fun hourLabel(hour: Int): String = "%02d:00".format(hour)

    private fun openLeaderboardSelector(player: Player, view: JobsView.LeaderboardSelector) {
        val jobs = ecoJobs.jobs()
        val content = content(view, player)
        val pages = pageCount(jobs.size, content.size)
        val currentView = view.copy(page = view.page.coerceIn(1, pages))
        val inventory = inventory(player, currentView, "menu.leaderboard.selector-title")
        inventory.setItem(element(currentView, "global"), item(settings().guiItems["leaderboard-global"], player, "menu.leaderboard.global-name", "menu.leaderboard.global-lore"))
        jobs.page(currentView.page, content.size).forEachIndexed { index, job ->
            inventory.setItem(content[index], jobItem(job, player, "menu.leaderboard.job-lore", mapOf("job" to ecoJobs.name(job))))
        }
        navigation(inventory, player, currentView, currentView.page, pages)
        show(player, currentView, inventory)
    }

    private fun clickLeaderboardSelector(player: Player, view: JobsView.LeaderboardSelector, slot: Int) {
        if (slot == element(view, "global")) return open(player, JobsView.Leaderboard(null, 1, view))
        val content = content(view, player)
        val index = content.indexOf(slot)
        if (index >= 0) ecoJobs.jobs().getOrNull((view.page - 1) * content.size + index)?.let {
            return open(player, JobsView.Leaderboard(it.id, 1, view))
        }
        clickPaged(player, view, slot, pageCount(ecoJobs.jobs().size, content.size))
    }

    /** Refresh only existing visits, one viewer per native step. An old callback cannot reopen a closed board. */
    internal fun refreshLeaderboards(nativeWork: BudgetedTaskQueue) {
        val viewers = activeFrames.filterValues { it.view is JobsView.Leaderboard }.iterator()
        if (!viewers.hasNext()) return
        val token = callbacks.token()
        nativeWork.submit({ callbacks.isCurrent(token) }) {
            val (id, expected) = viewers.next()
            val player = Bukkit.getPlayer(id)
            if (player != null && player.isOnline && activeFrames[id] === expected && id !in pendingClicks) {
                try {
                    if (player.hasPermission("arcecojobs.use")) openLeaderboard(player, expected.view as JobsView.Leaderboard, expected)
                    else dismiss(player)
                } catch (failure: RuntimeException) {
                    plugin.logger.warning("Could not refresh a job ranking view (${failure.javaClass.simpleName})")
                }
            }
            !viewers.hasNext()
        }
    }

    private fun openLeaderboard(player: Player, view: JobsView.Leaderboard, refreshing: ActiveFrame? = null) {
        val job = view.jobId?.let(ecoJobs::job)
        if (view.jobId != null && job == null) return open(player, view.back)
        val rankings = ecoJobs.rankings(job)
        val pageSize = leaderboardPageSize(player)
        val pages = pageCount(rankings?.size ?: 0, pageSize)
        val currentView = view.copy(page = view.page.coerceIn(1, pages))
        val start = (currentView.page - 1) * pageSize
        val ownRank = ecoJobs.rank(player, job)
        val page = LeaderboardPage(
            firstRank = start + 1,
            entries = rankings?.subList(start, minOf(start + pageSize, rankings.size))?.toList().orEmpty(),
            ownRank = ownRank,
            own = ownRank?.let { rankings?.getOrNull(it - 1) },
            pages = pages,
            status = when {
                rankings == null -> if (ecoJobs.rankingsFailed()) "failed" else "loading"
                rankings.isEmpty() -> "empty"
                else -> null
            },
        )
        if (refreshing?.leaderboard == page) return
        val titlePath = if (job == null) "menu.leaderboard.title-global" else "menu.leaderboard.title-job"
        val titleValues = mapOf("job" to (job?.let(ecoJobs::name)?.let(::titleText) ?: Component.empty()))
        val inventory = inventory(player, currentView, titlePath, titleValues)
        if (page.status != null) {
            val icon = if (page.status == "empty") "empty" else "leaderboard-${page.status}"
            inventory.setItem(element(currentView, "status"), item(settings().guiItems[icon], player,
                "menu.leaderboard.${page.status}-name", "menu.leaderboard.${page.status}-lore"))
        }
        if (!usesDialog(player) && rankings != null) {
            val content = content(currentView, player)
            require(pageSize <= content.size) { "leaderboards.entries-per-page exceeds configured leaderboard content region" }
            page.entries.forEachIndexed { index, entry ->
                val rank = page.firstRank + index
                inventory.setItem(content[index], playerHead(entry, player, "menu.leaderboard.entry-name",
                    if (job == null) "menu.leaderboard.entry-global-lore" else "menu.leaderboard.entry-job-lore", mapOf(
                        "rank_color" to rankLabel(rank), "rank" to text(rank), "player" to text(entry.name),
                        "level" to text(entry.level), "xp" to text(number.format(entry.xp)),
                    )))
            }
            inventory.setItem(element(currentView, "self"), item(settings().guiItems["leaderboard-self"], player,
                "menu.leaderboard.self-name", "menu.leaderboard.self-lore", mapOf(
                    "rank" to text(ownRank ?: "—"), "level" to text(page.own?.level ?: 0),
                    "xp" to text(number.format(page.own?.xp ?: 0.0)),
                )))
        }
        navigation(inventory, player, currentView, currentView.page, pages)
        if (refreshing != null) replaceFrame(player, view, currentView, inventory, page)
        else show(player, currentView, inventory, leaderboard = page)
    }

    private fun openBoosts(player: Player, view: JobsView.Boosts) {
        val job = view.jobId?.let(ecoJobs::job)
        if (view.jobId != null && job == null) return open(player, view.back)
        val applicable = applicableBoosts(player, view.jobId)
        val content = content(view, player)
        val pages = pageCount(applicable.size, content.size)
        val currentView = view.copy(page = view.page.coerceIn(1, pages))
        val inventory = inventory(
            player,
            currentView,
            if (job == null) "menu.boosts.title" else "menu.boosts.title-job",
            mapOf("job" to (job?.let(ecoJobs::name)?.let(::titleText) ?: Component.empty())),
        )
        if (!usesDialog(player)) {
            val summaryJobs = job?.let { listOf(it.id) } ?: ecoJobs.jobs().map { it.id }
            val summaryXp = summaryJobs.maxOfOrNull { boosts.multiplier(player, it, BoostType.XP) } ?: 1.0
            val summaryMoney = summaryJobs.maxOfOrNull { boosts.multiplier(player, it, BoostType.MONEY) } ?: 1.0
            inventory.setItem(element(currentView, "summary"), item(settings().guiItems["boosts-summary"], player, "menu.boosts.summary-name", "menu.boosts.summary-lore", mapOf(
                "xp_multiplier" to text(formatMultiplier(summaryXp)),
                "money_multiplier" to text(formatMultiplier(summaryMoney)),
            )))
        }
        applicable.page(currentView.page, content.size).forEachIndexed { index, boost ->
            inventory.setItem(content[index], boostItem(player, boost))
        }
        if (applicable.isEmpty()) inventory.setItem(element(currentView, "empty"), item(settings().guiItems["empty"], player,
            if (job == null) "menu.boosts.empty-name" else "menu.boosts.empty-job-name", "menu.boosts.empty-lore"))
        navigation(inventory, player, currentView, currentView.page, pages)
        show(player, currentView, inventory)
    }

    private fun shopPages(player: Player, view: JobsView.Shop): List<List<ShopOffer>> {
        val paid = shop?.paidVouchers(player.uniqueId).orEmpty().associateBy { it.presetId }
        // Already-paid vouchers must remain collectable after a preset leaves the public catalog.
        return boosters().values().mapNotNull { preset ->
            val receipt = paid[preset.id]
            when {
                receipt != null -> ShopOffer(preset.copy(price = receipt.price, shopVisible = false), true, paid = true)
                !preset.enabled || !preset.shopVisible || preset.price == null -> null
                else -> ShopOffer(preset, shop?.canAfford(player.uniqueId, preset.price) == true)
            }
        }.sortedWith(compareBy({ it.paid }, { it.price.currency }, { it.preset.duration }, { it.price.amount }, { it.preset.id }))
            .chunked(content(view, player).size)
    }

    private fun offerValues(player: Player, offer: ShopOffer): Map<String, Component> {
        val preset = offer.preset
        val price = offer.price
        val hint = when {
            offer.paid -> "paid"
            offer.affordable -> "available"
            else -> "unavailable"
        }
        return mapOf(
            "type" to locale.render(if (preset.isMastery) "common.type-mastery" else "menu.shop.effect-${preset.type.token}", player),
            "jobs" to jobsLabel(preset.jobs, player),
            "multiplier" to text(Multipliers.format(preset.multiplierBasisPoints)),
            "duration" to text(locale.duration(preset.duration, player)),
            "price" to JobsShopLayout.price(offer),
            "currency" to shopCurrency(player, price.currency),
            "currency_name" to locale.render("menu.shop.name-${price.currency.name.lowercase()}", player),
            "hint" to locale.render("menu.shop.$hint", player),
        )
    }

    private fun openShop(player: Player, view: JobsView.Shop, feedback: Component? = null) {
        val pages = shopPages(player, view)
        val content = content(view, player)
        val page = view.page.coerceIn(1, pages.size.coerceAtLeast(1))
        val offers = pages.getOrNull(page - 1).orEmpty()
        val current = view.copy(page = page, offers = offers)
        val inventory = inventory(player, current, "menu.shop.title")
        offers.forEachIndexed { index, offer ->
            val preset = offer.preset
            val stack = when {
                offer.paid -> item(preset.item.material, player, "menu.shop.claim", "menu.shop.offer-lore", offerValues(player, offer))
                usesDialog(player) -> item(preset.item.material, player, "menu.shop.offer-name", "menu.shop.offer-lore", offerValues(player, offer))
                else -> vouchers.create(preset, player, shopPreview = true, previewPrice = JobsShopLayout.price(offer))
            }
            inventory.setItem(content[index], stack)
        }
        if (offers.isEmpty()) inventory.setItem(element(current, "empty"), item(settings().guiItems["empty"], player, "menu.shop.empty-name"))
        navigation(inventory, player, current, current.page, pages.size)
        if (usesDialog(player) && feedback != null) inventory.setItem(element(current, "summary"), ItemStack(Material.PAPER).apply {
            editMeta { it.displayName(feedback.decoration(TextDecoration.ITALIC, false)) }
        })
        show(player, current, inventory)
    }

    private fun clickShop(player: Player, view: JobsView.Shop, slot: Int) {
        val index = content(view, player).indexOf(slot)
        if (index >= 0) {
            val offer = view.offers.getOrNull(index) ?: return
            val preset = offer.preset
            // A hidden recovery copy cannot reserve a new payment if the receipt has already closed.
            if (offer.paid) return completePurchase(player, view, preset)
            if (boosters().get(preset.id) != preset || shop?.canAfford(player.uniqueId, offer.price) != true) {
                return openShop(player, view)
            }
            return open(player, JobsView.ShopConfirm(preset, view))
        }
        if (slot == element(view, "back")) open(player, view.back)
        else if (slot == element(view, "previous") && view.page > 1) open(player, view.copy(page = view.page - 1))
        else if (slot == element(view, "next") && view.page < shopPages(player, view).size) open(player, view.copy(page = view.page + 1))
    }

    private fun openShopConfirm(player: Player, view: JobsView.ShopConfirm) {
        val preset = boosters().get(view.preset.id)
        if (preset == null || preset != view.preset) return open(player, view.back)
        val frame = inventory(player, view, "menu.shop.confirm-title")
        frame.setItem(element(view, "confirm"), item(settings().guiItems.confirm, player,
            "menu.shop.confirm-name", "menu.shop.confirm-lore", offerValues(player, ShopOffer(preset, true))))
        frame.setItem(element(view, "cancel"), item(settings().guiItems.cancel, player, "menu.shop.cancel-name", "menu.shop.cancel-lore"))
        show(player, view, frame)
    }

    private fun shopCurrency(player: Player, currency: ShopCurrency): Component =
        locale.render("menu.shop.currency-${currency.name.lowercase()}", player)

    private fun clickShopConfirm(player: Player, view: JobsView.ShopConfirm, slot: Int) {
        if (slot == element(view, "cancel")) return open(player, view.back)
        if (slot != element(view, "confirm")) return
        val preset = boosters().get(view.preset.id)
        if (preset != view.preset) {
            player.sendMessage(locale.render("message.shop-unavailable", player))
            return open(player, view.back)
        }
        completePurchase(player, view.back, preset)
    }

    private fun completePurchase(player: Player, back: JobsView, preset: BoosterPreset) {
        if (!shopPurchases.add(player.uniqueId)) {
            player.sendMessage(locale.render("dialog.shop.processing", player))
            return
        }
        val expected = activeFrames[player.uniqueId]
        expected?.processing = true
        val purchase = shop?.buy(player.uniqueId, preset, PlayerShopDeliveryGateway(player, vouchers))
            ?: java.util.concurrent.CompletableFuture.completedFuture(PurchaseResult.ShopDisabled)
        purchase.whenCompleteSync(callbacks) { result, failure ->
            shopPurchases.remove(player.uniqueId)
            if (failure != null) plugin.logger.log(java.util.logging.Level.SEVERE, "Could not complete job booster purchase", failure)
            if (!player.isOnline) return@whenCompleteSync
            val key = when (result) {
                is PurchaseResult.Delivered, is PurchaseResult.Recovered -> "message.shop-purchased"
                PurchaseResult.ShopDisabled -> "message.shop-disabled"
                PurchaseResult.InsufficientFunds -> "message.shop-insufficient"
                PurchaseResult.InventoryFull -> "message.inventory-full"
                PurchaseResult.PaymentPending -> "message.shop-pending"
                PurchaseResult.PaymentFailed, PurchaseResult.DeliveryFailed, null -> "message.shop-failed"
                PurchaseResult.Unavailable -> "message.shop-unavailable"
            }
            val paid = when (result) {
                is PurchaseResult.Delivered -> result.purchase.price
                is PurchaseResult.Recovered -> result.purchase.price
                else -> null
            }
            val feedback = locale.render(key, player, paid?.let {
                mapOf("price" to text(it.amount.toPlainString()), "currency" to shopCurrency(player, it.currency))
            }.orEmpty())
            player.sendMessage(feedback)
            if (activeFrames[player.uniqueId] !== expected) return@whenCompleteSync
            if (back is JobsView.Shop) openShop(player, back, feedback) else open(player, back)
        }
    }

    private fun openHelp(player: Player, view: JobsView.Help) {
        val inventory = inventory(player, view, "menu.help.title")
        inventory.setItem(element(view, "jobs"), item(settings().guiItems.catalog, player, "menu.help.jobs-name", "menu.help.jobs-lore"))
        inventory.setItem(element(view, "levels"), item(settings().guiItems["help-levels"], player, "menu.help.levels-name", "menu.help.levels-lore"))
        inventory.setItem(element(view, "boosts"), item(settings().guiItems["help-boosts"], player, "menu.help.boosts-name", "menu.help.boosts-lore"))
        inventory.setItem(element(view, "commands"), item(settings().guiItems["help-commands"], player, "menu.help.commands-name", "menu.help.commands-lore"))
        inventory.setItem(element(view, "back"), backItem(player))
        show(player, view, inventory)
    }

    private fun openAdmin(player: Player, view: JobsView.Admin) {
        if (usesDialog(player) && adminMenu != null) {
            openAdminCommand(player, listOf("admin"))
            return
        }
        if (!player.hasPermission("arcecojobs.admin")) return open(player, view.back)
        val problems = ecoJobs.moneyIntegrationProblems()
        val ok = Component.text("OK", NamedTextColor.GREEN)
        val bad = Component.text(if (problems.isEmpty()) "OK" else problems.joinToString(", "), if (problems.isEmpty()) NamedTextColor.GREEN else NamedTextColor.RED)
        val inventory = inventory(player, view, "menu.admin.title")
        inventory.setItem(element(view, "status"), item(settings().guiItems["admin-status"], player, "menu.admin.status-name", "menu.admin.status-lore", mapOf(
            "ecojobs" to ok,
            "luckperms" to ok,
            "papi" to ok,
            "jobs" to text(ecoJobs.jobs().size),
            "money" to bad,
        )))
        inventory.setItem(element(view, "reload"), item(settings().guiItems.refresh, player, "menu.admin.reload-name", "menu.admin.reload-lore"))
        inventory.setItem(element(view, "presets"), item(settings().guiItems["admin-presets"], player, "menu.admin.presets-name", "menu.admin.presets-lore", mapOf("count" to text(boosters().values().size))))
        inventory.setItem(element(view, "help"), item(settings().guiItems["admin-help"], player, "menu.admin.help-name", "menu.admin.help-lore"))
        inventory.setItem(element(view, "back"), backItem(player))
        show(player, view, inventory)
    }

    private fun clickAdmin(player: Player, view: JobsView.Admin, slot: Int) {
        if (!player.hasPermission("arcecojobs.admin")) return open(player, view.back)
        when (slot) {
            element(view, "reload") -> if (player.hasPermission("arcecojobs.admin.reload")) {
                val visit = visits[player.uniqueId]
                reload().whenCompleteSync(callbacks) { result, failure ->
                    if (!player.isOnline || visits[player.uniqueId] !== visit) return@whenCompleteSync
                    (result ?: Result.failure(failure ?: IllegalStateException("Reload did not complete"))).fold(
                        onSuccess = {
                            player.sendMessage(locale.render("message.reload-ok", player))
                            open(player, view)
                        },
                        onFailure = { error -> player.sendMessage(locale.render("message.reload-failed", player, mapOf("reason" to text(error.message ?: "unknown")))) },
                    )
                }
            }
            element(view, "presets") -> if (player.hasPermission("arcecojobs.admin.booster")) open(player, JobsView.Presets(1, view))
            element(view, "help") -> locale.lines("command.admin-help", player).forEach(player::sendMessage)
            element(view, "back") -> open(player, view.back)
        }
    }

    private fun openPresets(player: Player, view: JobsView.Presets) {
        if (!player.hasPermission("arcecojobs.admin.booster")) return open(player, view.back)
        val presets = boosters().values()
        val content = content(view, player)
        val pages = pageCount(presets.size, content.size)
        val currentView = view.copy(page = view.page.coerceIn(1, pages))
        val inventory = inventory(player, currentView, "menu.admin.presets-title")
        presets.page(currentView.page, content.size).forEachIndexed { index, preset ->
            val preview = vouchers.create(preset, player)
            preview.editMeta { meta ->
                meta.lore(locale.lines("menu.admin.preset-lore", player, mapOf(
                    "type" to locale.type(preset.type, player, preset.isMastery),
                    "multiplier" to text(Multipliers.format(preset.multiplierBasisPoints)),
                    "duration" to text(locale.duration(preset.duration, player)),
                    "jobs" to jobsLabel(preset.jobs, player),
                    "state" to locale.render(
                        if (preset.enabled) "menu.admin.preset-state-enabled" else "menu.admin.preset-state-disabled",
                        player,
                    ),
                    "action" to locale.render(
                        if (preset.enabled) "menu.admin.preset-action-enabled" else "menu.admin.preset-action-disabled",
                        player,
                    ),
                )).map { it.decoration(TextDecoration.ITALIC, false) })
            }
            inventory.setItem(content[index], preview)
        }
        navigation(inventory, player, currentView, currentView.page, pages)
        show(player, currentView, inventory)
    }

    private fun clickPresets(player: Player, view: JobsView.Presets, slot: Int) {
        if (!player.hasPermission("arcecojobs.admin.booster")) return open(player, view.back)
        val presets = boosters().values()
        val content = content(view, player)
        val index = content.indexOf(slot)
        if (index >= 0) presets.getOrNull((view.page - 1) * content.size + index)?.let { preset ->
            if (!preset.enabled) {
                player.sendMessage(locale.render("message.booster-disabled", player, mapOf("id" to text(preset.id))))
                return
            }
            val leftovers = player.inventory.addItem(vouchers.create(preset, player))
            if (leftovers.isEmpty()) {
                player.sendMessage(locale.render("message.booster-received", player, mapOf(
                    "amount" to text(1),
                    "item" to locale.presetName(preset, player),
                )))
            } else player.sendMessage(locale.render("message.inventory-full", player))
            return
        }
        clickPaged(player, view, slot, pageCount(presets.size, content.size))
    }

    private fun clickPaged(player: Player, view: JobsView, slot: Int, pages: Int) {
        when (slot) {
            element(view, "back") -> open(player, when (view) {
                is JobsView.Catalog -> view.back
                is JobsView.Levels -> view.back
                is JobsView.Earnings -> view.back
                is JobsView.EarningsHours -> view.back
                is JobsView.LeaderboardSelector -> view.back
                is JobsView.Leaderboard -> view.back
                is JobsView.Boosts -> view.back
                is JobsView.Presets -> view.back
                else -> JobsView.Main
            })
            element(view, "previous") -> when (view) {
                is JobsView.Catalog -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.Levels -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.Earnings -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.LeaderboardSelector -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.Leaderboard -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.Boosts -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                is JobsView.Presets -> if (view.page > 1) open(player, view.copy(page = view.page - 1))
                else -> Unit
            }
            element(view, "next") -> when (view) {
                is JobsView.Catalog -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.Levels -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.Earnings -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.LeaderboardSelector -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.Leaderboard -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.Boosts -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                is JobsView.Presets -> if (view.page < pages) open(player, view.copy(page = view.page + 1))
                else -> Unit
            }
        }
    }

    private fun navigation(inventory: PaperMenuFrame, player: Player, view: JobsView, page: Int, pages: Int) {
        inventory.setItem(element(view, "back"), backItem(player))
        if (page > 1) inventory.setItem(element(view, "previous"), item(settings().guiItems.previous, player, "common.previous-name", "common.previous-lore", mapOf(
            "page" to text(page), "pages" to text(pages),
        )))
        if (page < pages) inventory.setItem(element(view, "next"), item(settings().guiItems.next, player, "common.next-name", "common.next-lore", mapOf(
            "page" to text(page), "pages" to text(pages),
        )))
    }

    private fun inventory(
        player: Player,
        view: JobsView,
        titlePath: String,
        values: Map<String, Component> = emptyMap(),
    ): PaperMenuFrame {
        val filler = styledItem(settings().guiItems.background).apply { editMeta { it.displayName(Component.empty()) } }
        return PaperMenuFrame.physical(
            layouts.current().catalog.require(JobsMenuLayouts.menu(view)),
            locale.render(titlePath, player, values),
            filler,
        )
    }

    private fun show(
        player: Player, view: JobsView, frame: PaperMenuFrame, membership: JobMembership? = null,
        leaderboard: LeaderboardPage? = null,
        progress: ProgressPage? = null,
    ) {
        val presentation = presentations.getValue(player.uniqueId)
        if (presentation == JobsMenuPresentation.DIALOG) {
            // DialogAfterAction.NONE keeps the client screen open across navigation and refreshes.
            // closeInventory here would send close_window and recenter the mouse on every click.
            val active = ActiveFrame(view, frame, membership, leaderboard, progress)
            activeFrames[player.uniqueId] = active
            showDialog(player, active)
        } else {
            // Closing the previous inventory fires synchronously; publish ownership afterwards.
            inventoryTransitions += player.uniqueId
            try {
                if (menuRuntimeDelegate.isInitialized()) menuRuntime.session(player)?.close()
                player.closeInventory()
            } finally {
                inventoryTransitions -= player.uniqueId
            }
            presentations[player.uniqueId] = presentation
            activeFrames[player.uniqueId] = ActiveFrame(view, frame, membership, leaderboard, progress)
            menuRuntime.open(player, JobsMenuLayouts.menu(view)) {
                val active = activeFrames[player.uniqueId] ?: ActiveFrame(view, frame)
                active.frame.content { slot, _ -> dispatchClick(player, active.view, slot) }
            }
        }
    }

    private fun showDialog(player: Player, active: ActiveFrame) {
        val revision = ++active.revision
        fun current() = player.isOnline && activeFrames[player.uniqueId] === active &&
            active.revision == revision && player.uniqueId !in pendingClicks
        val screen = JobsDialogScreens.screen(
            player, active.view, active.frame, layouts, locale, active.detailSlot,
            escapeGoesBack(player),
            historyReturns = { dialogs.willReturnAfterShow(player, it) },
            direct = isDirectEntry(player.uniqueId, active.view),
            processing = active.processing,
            leaderboard = active.leaderboard,
            progress = active.progress,
            openHours = { page ->
                if (current() && active.view is JobsView.EarningsHours) {
                    if (player.hasPermission("arcecojobs.use")) open(player, active.view.copy(page = page))
                    else dismiss(player)
                }
            },
            careers = if (active.view == JobsView.Main) {
                // Keep larger, operator-defined catalogs on the paged path.
                ecoJobs.jobs().takeIf { it.size <= 12 }.orEmpty().map { job ->
                    val role = when {
                        ecoJobs.active(player, job) -> JobsDialogStyle.Role.SELECTED
                        ecoJobs.has(player, job) -> JobsDialogStyle.Role.AVAILABLE
                        else -> JobsDialogStyle.Role.UNAVAILABLE
                    }
                    JobsDialogScreens.Career(job.id, titleText(ecoJobs.name(job)), ecoJobs.description(job),
                        ecoJobs.level(player, job), job.maxLevel, role)
                }
            } else emptyList(),
            openJob = { id ->
                if (current()) {
                    if (player.hasPermission("arcecojobs.use")) open(player, JobsView.JobCard(id, JobsView.Main))
                    else dismiss(player)
                }
            },
            actionable = { id, index -> dialogActionable(player, active.view, id, index, active.membership) },
            role = { id, index -> dialogRole(player, active.view, id, index, active.membership) },
            forward = { id, index -> dialogForward(active.view, id, index) ||
                active.view is JobsView.JobCard && id == "action" && active.membership?.joinCost?.free == false },
            click = { slot -> if (current()) dispatchClick(player, active.view, slot) },
            detail = { slot -> if (current()) { active.detailSlot = slot; showDialog(player, active) } },
            close = { if (current()) dismiss(player) },
        )
        dialogs.show(player, screen,
            reopen = if (active.detailSlot != null) null else ({
                presentations[player.uniqueId] = JobsMenuPresentation.DIALOG
                open(player, active.view)
            }),
            onDismiss = {
                if (activeFrames[player.uniqueId] === active) {
                    activeFrames.remove(player.uniqueId)
                    if (!replacingMenus) visits.remove(player.uniqueId)
                }
                active.revision++
            },
            closeOnEscape = !escapeGoesBack(player) && screen.exitButton?.closeDialogBeforeAction != false,
        )
    }

    private fun parentView(view: JobsView): JobsView? = when (view) {
        JobsView.Main -> null
        is JobsView.Catalog -> view.back
        is JobsView.JobCard -> view.back
        is JobsView.JoinConfirm -> view.back
        is JobsView.LeaveConfirm -> view.back
        is JobsView.Levels -> view.back
        is JobsView.Earnings -> view.back
        is JobsView.EarningsHours -> view.back
        is JobsView.LeaderboardSelector -> view.back
        is JobsView.Leaderboard -> view.back
        is JobsView.Boosts -> view.back
        is JobsView.Help -> view.back
        is JobsView.Admin -> view.back
        is JobsView.Presets -> view.back
        is JobsView.Shop -> view.back
        is JobsView.ShopConfirm -> view.back
    }

    private fun isDirectEntry(playerId: java.util.UUID, view: JobsView): Boolean {
        val entry = directEntryViews[playerId] ?: return false
        return when {
            entry is JobsView.Main && view is JobsView.Main -> true
            entry is JobsView.Shop && view is JobsView.Shop -> true
            entry is JobsView.Boosts && view is JobsView.Boosts -> entry.jobId == view.jobId
            else -> entry == view
        }
    }

    private fun dialogActionable(player: Player, view: JobsView, id: String, index: Int?, membership: JobMembership?): Boolean {
        if (index != null) return when (view) {
            is JobsView.Catalog, is JobsView.LeaderboardSelector, is JobsView.Earnings, is JobsView.Shop -> true
            is JobsView.Presets -> player.hasPermission("arcecojobs.admin.booster") &&
                boosters().values().getOrNull((view.page - 1) * content(view, player).size + index)?.enabled == true
            else -> false
        }
        if (id in setOf("back", "cancel", "previous", "next")) return true
        return when (view) {
            JobsView.Main -> id != "profile" && (id != "shop" || settings().shop.enabled)
            is JobsView.JobCard -> when (id) {
                "action" -> membership?.let { it.active || it.canJoin } == true
                "earnings" -> settings().earnings.enabled && earnings() != null
                else -> id in setOf("scale", "leaderboard", "boosts")
            }
            is JobsView.JoinConfirm -> id == "confirm" && membership?.canJoin == true
            is JobsView.LeaveConfirm -> id == "confirm" && membership?.leaveCost?.affordable == true
            is JobsView.ShopConfirm -> id == "confirm" || id == "cancel"
            is JobsView.Earnings -> id == "summary"
            is JobsView.LeaderboardSelector -> id == "global"
            is JobsView.Admin -> when (id) {
                "reload" -> player.hasPermission("arcecojobs.admin.reload")
                "presets" -> player.hasPermission("arcecojobs.admin.booster")
                "help" -> true
                else -> false
            }
            else -> false
        }
    }

    private fun dialogRole(player: Player, view: JobsView, id: String, index: Int?, membership: JobMembership?): JobsDialogStyle.Role {
        if (id == "back" || id == "cancel") return JobsDialogStyle.Role.MUTED
        if (id == "previous" || id == "next") return JobsDialogStyle.Role.PAGINATION
        if (index != null) return when (view) {
            is JobsView.Catalog -> ecoJobs.jobs()
                .filter { !view.activeOnly || ecoJobs.active(player, it) }
                .getOrNull((view.page - 1) * content(view, player).size + index)
                ?.let { job ->
                    when {
                        ecoJobs.active(player, job) -> JobsDialogStyle.Role.SELECTED
                        ecoJobs.has(player, job) -> JobsDialogStyle.Role.AVAILABLE
                        else -> JobsDialogStyle.Role.UNAVAILABLE
                    }
                } ?: JobsDialogStyle.Role.UNAVAILABLE
            is JobsView.Levels, is JobsView.LeaderboardSelector, is JobsView.Leaderboard -> JobsDialogStyle.Role.PROGRESSION
            is JobsView.Earnings, is JobsView.EarningsHours, is JobsView.Boosts -> JobsDialogStyle.Role.PERSONAL
            is JobsView.Shop -> JobsDialogStyle.Role.TRADE
            is JobsView.Presets -> boosters().values()
                .getOrNull((view.page - 1) * content(view, player).size + index)
                ?.let { if (it.enabled) JobsDialogStyle.Role.PERSONAL else JobsDialogStyle.Role.UNAVAILABLE }
                ?: JobsDialogStyle.Role.UNAVAILABLE
            else -> JobsDialogStyle.Role.DEFAULT
        }
        return when (view) {
            JobsView.Main -> when (id) {
                "catalog" -> JobsDialogStyle.Role.ACTIVITY
                "active", "boosts" -> JobsDialogStyle.Role.PERSONAL
                "leaderboard" -> JobsDialogStyle.Role.PROGRESSION
                "shop" -> JobsDialogStyle.Role.TRADE
                "help", "admin" -> JobsDialogStyle.Role.MUTED
                else -> JobsDialogStyle.Role.DEFAULT
            }
            is JobsView.JobCard -> when (id) {
                "action" -> when {
                    membership?.active == true -> JobsDialogStyle.Role.DESTRUCTIVE
                    membership?.canJoin == true -> JobsDialogStyle.Role.SAVE
                    else -> JobsDialogStyle.Role.UNAVAILABLE
                }
                "earnings", "boosts" -> JobsDialogStyle.Role.PERSONAL
                "scale", "leaderboard" -> JobsDialogStyle.Role.PROGRESSION
                else -> JobsDialogStyle.Role.DEFAULT
            }
            is JobsView.LeaveConfirm -> when {
                id != "confirm" -> JobsDialogStyle.Role.DEFAULT
                membership?.leaveCost?.affordable == true -> JobsDialogStyle.Role.DESTRUCTIVE
                else -> JobsDialogStyle.Role.UNAVAILABLE
            }
            is JobsView.ShopConfirm, is JobsView.JoinConfirm -> if (id == "confirm") JobsDialogStyle.Role.SAVE else JobsDialogStyle.Role.DEFAULT
            is JobsView.Earnings -> if (id == "summary") JobsDialogStyle.Role.PERSONAL else JobsDialogStyle.Role.DEFAULT
            is JobsView.LeaderboardSelector -> if (id == "global") JobsDialogStyle.Role.PROGRESSION else JobsDialogStyle.Role.DEFAULT
            is JobsView.Help -> when (id) {
                "jobs" -> JobsDialogStyle.Role.ACTIVITY
                "levels" -> JobsDialogStyle.Role.PROGRESSION
                "boosts" -> JobsDialogStyle.Role.PERSONAL
                "commands" -> JobsDialogStyle.Role.MUTED
                else -> JobsDialogStyle.Role.DEFAULT
            }
            else -> JobsDialogStyle.Role.DEFAULT
        }
    }

    private fun dialogForward(view: JobsView, id: String, index: Int?): Boolean {
        if (index != null) return view is JobsView.Catalog || view is JobsView.Levels ||
            view is JobsView.Earnings || view is JobsView.EarningsHours || view is JobsView.LeaderboardSelector ||
            view is JobsView.Leaderboard || view is JobsView.Boosts || view is JobsView.Shop ||
            view is JobsView.Help
        return when (view) {
            JobsView.Main -> id in setOf("catalog", "active", "leaderboard", "boosts", "shop", "help", "admin")
            is JobsView.JobCard -> id in setOf("earnings", "scale", "leaderboard", "boosts")
            is JobsView.Earnings -> id == "summary"
            is JobsView.LeaderboardSelector -> id == "global"
            is JobsView.Help -> id in setOf("jobs", "levels", "boosts", "commands")
            is JobsView.Admin -> id == "presets"
            else -> false
        }
    }

    private fun replaceFrame(
        player: Player, expected: JobsView, next: JobsView, frame: PaperMenuFrame, leaderboard: LeaderboardPage? = null,
        progress: ProgressPage? = null,
    ) {
        if (activeFrames[player.uniqueId]?.view != expected) return
        val active = ActiveFrame(next, frame, leaderboard = leaderboard, progress = progress)
        activeFrames[player.uniqueId] = active
        if (usesDialog(player)) showDialog(player, active) else menuRuntime.session(player)?.refresh()
    }

    private fun updateFrame(player: Player, expected: JobsView, update: (PaperMenuFrame) -> Unit) {
        val active = activeFrames[player.uniqueId].takeIf { it?.view == expected } ?: return
        update(active.frame)
        if (usesDialog(player)) showDialog(player, active) else menuRuntime.session(player)?.requestRefresh()
    }

    private fun element(view: JobsView, id: String): Int = layouts.slot(view, id)

    private fun content(view: JobsView, player: Player): List<Int> = layouts.region(view, "content").let {
        if (!usesDialog(player)) it else when (view) {
            is JobsView.EarningsHours -> it
            is JobsView.Earnings -> it.take(4)
            is JobsView.Shop -> it.take(9)
            else -> it.take(8)
        }
    }

    private fun leaderboardPageSize(player: Player): Int =
        if (usesDialog(player)) minOf(8, settings().leaderboardEntriesPerPage) else settings().leaderboardEntriesPerPage

    private fun earningsSlot(view: JobsView): Int = when (view) {
        is JobsView.JobCard -> element(view, "earnings")
        is JobsView.Earnings, is JobsView.EarningsHours -> element(view, "status")
        else -> error("No earnings status slot for ${view::class.simpleName}")
    }

    private fun item(
        material: Material,
        player: Player,
        namePath: String,
        lorePath: String? = null,
        values: Map<String, Component> = emptyMap(),
        loreBlocks: Map<String, List<Component>> = emptyMap(),
    ): ItemStack = ItemStack(material).apply {
        editMeta { meta ->
            meta.displayName(locale.render(namePath, player, values).decoration(TextDecoration.ITALIC, false))
            if (lorePath != null) {
                meta.lore(locale.lines(lorePath, player, values, loreBlocks).map { it.decoration(TextDecoration.ITALIC, false) })
            }
        }
    }

    private fun item(
        definition: GuiItemDefinition,
        player: Player,
        namePath: String,
        lorePath: String? = null,
        values: Map<String, Component> = emptyMap(),
        loreBlocks: Map<String, List<Component>> = emptyMap(),
    ): ItemStack = styledItem(definition).apply {
        editMeta { meta ->
            meta.displayName(locale.render(namePath, player, values).decoration(TextDecoration.ITALIC, false))
            if (lorePath != null) {
                meta.lore(locale.lines(lorePath, player, values, loreBlocks).map { it.decoration(TextDecoration.ITALIC, false) })
            }
        }
    }

    private fun styledItem(definition: GuiItemDefinition): ItemStack = ItemStack(definition.material).apply {
        definition.customModelData?.let { modelData -> editMeta { it.setCustomModelData(modelData) } }
    }

    private fun jobItem(
        job: Job,
        player: Player,
        lorePath: String,
        loreValues: Map<String, Component>,
        namePath: String? = null,
        nameValues: Map<String, Component> = emptyMap(),
        loreBlocks: Map<String, List<Component>> = emptyMap(),
    ): ItemStack = job.getIcon(player).clone().apply {
        editMeta { meta ->
            meta.displayName(
                (namePath?.let { locale.render(it, player, nameValues) } ?: ecoJobs.name(job)).decoration(TextDecoration.ITALIC, false),
            )
            meta.lore(locale.lines(lorePath, player, loreValues, loreBlocks).map { it.decoration(TextDecoration.ITALIC, false) })
        }
    }

    private fun playerHead(
        owner: OfflinePlayer,
        audience: Player,
        namePath: String,
        lorePath: String,
        values: Map<String, Component>,
    ): ItemStack = item(Material.PLAYER_HEAD, audience, namePath, lorePath, values).apply {
        editMeta(SkullMeta::class.java) { it.owningPlayer = owner }
    }

    private fun playerHead(
        player: Player,
        namePath: String,
        lorePath: String,
        values: Map<String, Component>,
    ): ItemStack = playerHead(player as OfflinePlayer, player, namePath, lorePath, values)

    private fun playerHead(
        entry: RankingEntry,
        audience: Player,
        namePath: String,
        lorePath: String,
        values: Map<String, Component>,
    ): ItemStack = item(Material.PLAYER_HEAD, audience, namePath, lorePath, values).apply {
        val profile = Bukkit.createProfileExact(entry.uuid, entry.name.take(16))
        entry.texture?.let { profile.setProperty(ProfileProperty("textures", it.value, it.signature)) }
        editMeta(SkullMeta::class.java) { it.playerProfile = profile }
    }

    private fun boostItem(player: Player, boost: BoostInstance): ItemStack = item(
        Material.EXPERIENCE_BOTTLE,
        player,
        if (usesDialog(player)) "dialog.boosts.effect" else "menu.boosts.entry-name",
        if (usesDialog(player)) "dialog.boosts.scope" else "menu.boosts.entry-lore",
        mapOf(
            "multiplier" to text(Multipliers.format(boost.multiplierBasisPoints)),
            "type" to locale.type(boost.type, player, boost.isMastery),
            "effect" to locale.render(if (boost.isMastery) "common.type-mastery" else "menu.shop.effect-${boost.type.token}", player),
            "jobs" to jobsLabel(boost.jobs, player),
            "duration" to text(locale.duration(Duration.between(Instant.now(), boost.expiresAt).coerceAtLeast(Duration.ZERO), player)),
            "instance" to text(boost.instanceId.toString().take(8)),
        ),
    )

    private fun applicableBoosts(player: Player, jobId: String?): List<BoostInstance> = boosts.active(player).filter { boost ->
        jobId == null || "all" in boost.jobs || jobId in boost.jobs
    }

    private fun jobsLabel(jobs: Set<String>, player: Player): Component =
        if ("all" in jobs) locale.allJobs(player) else ecoJobs.names(jobs)

    private fun backItem(player: Player): ItemStack = item(settings().guiItems.back, player, "common.back-name", "common.back-lore")
    private fun text(value: Any?): Component = locale.text(value)
    private fun titleText(value: Component): Component = Component.text(plain.serialize(value))
    private fun formatMultiplier(multiplier: Double): String = Multipliers.format(Multipliers.toBasisPoints(multiplier))
    private fun levelPage(level: Int, view: JobsView.Levels, player: Player): Int =
        ((level.coerceAtLeast(1) - 1) / content(view, player).size) + 1
    private fun pageCount(size: Int, pageSize: Int): Int = ceil(size.coerceAtLeast(1) / pageSize.toDouble()).toInt().coerceAtLeast(1)
    private fun <T> List<T>.page(page: Int, pageSize: Int): List<T> = drop((page - 1) * pageSize).take(pageSize)
}
