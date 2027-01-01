package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.PaperDialogBody
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogNavigation
import ru.arc.paper.menu.PaperDialogScreen
import ru.arc.paper.menu.PaperMenuFrame
import ru.ruscrafting.ecojobs.config.JobsLocale

/** Native guild screens share the inventory actions, prices and permission checks. */
internal object JobsDialogScreens {
    data class Career(
        val id: String,
        val name: Component,
        val description: Component,
        val level: Int,
        val maxLevel: Int,
        val role: JobsDialogStyle.Role,
    )

    fun screen(
        player: Player,
        view: JobsView,
        frame: PaperMenuFrame,
        layouts: JobsMenuLayouts,
        locale: JobsLocale,
        detailSlot: Int?,
        escapeGoesBack: Boolean,
        historyReturns: (PaperDialogScreen) -> Boolean,
        direct: Boolean,
        processing: Boolean,
        leaderboard: LeaderboardPage?,
        progress: ProgressPage?,
        openHours: (Int) -> Unit,
        careers: List<Career>,
        openJob: (String) -> Unit,
        actionable: (String, Int?) -> Boolean,
        role: (String, Int?) -> JobsDialogStyle.Role,
        forward: (String, Int?) -> Boolean,
        click: (Int) -> Unit,
        detail: (Int?) -> Unit,
        close: () -> Unit,
    ): PaperDialogScreen {
        val content = frame.content { _, _ -> }
        val layout = layouts.current().catalog.require(JobsMenuLayouts.menu(view))
        val screenId = when (view) {
            is JobsView.Shop -> "shop"
            is JobsView.ShopConfirm -> "shop-confirm"
            is JobsView.JoinConfirm -> "join-confirm"
            else -> JobsMenuLayouts.menu(view).value
        }
        val columns = when {
            detailSlot != null -> 1
            view is JobsView.Shop -> JobsShopLayout.columns(view.offers)
            view is JobsView.Earnings -> 1
            else -> 2
        }
        val buttonWidth = when {
            view is JobsView.Shop -> JobsShopLayout.WIDTH
            view is JobsView.Earnings -> JobsProgressLayout.DAY_WIDTH
            view is JobsView.Levels || view is JobsView.EarningsHours ||
                view is JobsView.Catalog && view.activeOnly -> JobsMainLayout.WIDTH
            view == JobsView.Main || view is JobsView.JobCard -> JobsMainLayout.WIDTH
            else -> 230
        }
        data class Row(val id: String, val slot: Int, val item: ItemStack, val actionable: Boolean)
        val rows = buildList {
            content.elements.forEach { (id, entry) ->
                add(Row(id.value, layout.slot(id).index, entry.item, entry.enabled && actionable(id.value, null)))
            }
            content.regions.forEach { (id, entries) ->
                val slots = layout.region(id)
                entries.forEachIndexed { index, entry ->
                    if (entry.enabled) add(Row("${id.value}_$index", slots[index].index, entry.item, actionable(id.value, index)))
                }
            }
        }
        fun button(
            id: String,
            label: Component,
            tooltip: Component = Component.empty(),
            role: JobsDialogStyle.Role = JobsDialogStyle.Role.DEFAULT,
            action: () -> Unit,
        ) =
            PaperDialogButton(
                id = PaperDialogActionId.of(id.replace('-', '_')), label = JobsDialogStyle.role(label, role),
                tooltip = JobsDialogStyle.text(tooltip), width = buttonWidth, onClick = { action() },
            )
        fun pageCaption(id: String, title: Component) =
            if (buttonWidth == JobsMainLayout.WIDTH) locale.render("dialog.paging.$id", player) else title
        val closeButton = button("close", locale.render("common.close-name", player),
            locale.render("dialog.close-tooltip", player), JobsDialogStyle.Role.MUTED, close)
        fun screen(title: Component, body: List<PaperDialogBody>, actions: List<PaperDialogButton>, back: PaperDialogButton, suffix: String = "") =
            PaperDialogScreen(
                id = "ecojobs.$screenId$suffix",
                title = JobsDialogStyle.title(title, titleRole(view)),
                body = body.map { it.copy(text = JobsDialogStyle.text(it.text)) },
                buttons = actions,
                // Core substitutes this footer with the actual shared history action.
                exitButton = when {
                    (!direct && view != JobsView.Main) || suffix.isNotEmpty() -> back.copy(width = 200)
                    escapeGoesBack -> null
                    else -> closeButton.copy(width = 200, closeDialogBeforeAction = true)
                },
                columns = if (actions.size <= 1) 1 else columns,
            )
        val selected = rows.firstOrNull { it.slot == detailSlot }
        if (selected != null && view is JobsView.Levels) {
            val parent = button("detail_back", JobsDialogStyle.back(locale.render("common.back-name", player)),
                locale.render("common.back-lore", player), JobsDialogStyle.Role.MUTED) { detail(null) }
            val level = JobsProgressLayout.panel(JobsDialogStyle.text(join(lore(selected.item))), DialogTables.PanelSkin.PLUM)
            return JobsMainLayout.progress(screen(name(selected.item), listOf(level), emptyList(), parent, ".detail"))
        }
        if (selected != null) return screen(
            name(selected.item),
            listOf(DialogTables.framedBody(JobsDialogStyle.text(join(lore(selected.item))), frame = when (view) {
                is JobsView.Help, is JobsView.Admin -> DialogTables.Frame.COMMON
                is JobsView.Earnings, is JobsView.EarningsHours, is JobsView.Leaderboard -> DialogTables.Frame.RARE
                is JobsView.Shop, is JobsView.ShopConfirm -> DialogTables.Frame.LEGENDARY
                is JobsView.Boosts, is JobsView.Levels, is JobsView.Presets -> DialogTables.Frame.EPIC
                else -> DialogTables.Frame.UNCOMMON
            }, width = 400)),
            emptyList(),
            button(
                "detail_back",
                JobsDialogStyle.back(locale.render("common.back-name", player)),
                locale.render("common.back-lore", player),
                JobsDialogStyle.Role.MUTED,
            ) { detail(null) },
            ".detail",
        )

        val body = mutableListOf<PaperDialogBody>()
        fun panel(text: Component, width: Int, skin: DialogTables.PanelSkin) {
            body += DialogTables.filledBody(listOf(listOf(JobsDialogStyle.text(text))), null, width, listOf(1), skin)
        }
        when (view) {
            JobsView.Main, is JobsView.JobCard, is JobsView.JoinConfirm, is JobsView.LeaveConfirm, is JobsView.ShopConfirm -> Unit
            is JobsView.Earnings, is JobsView.EarningsHours, is JobsView.Levels -> progress?.let { body += it.body }
            is JobsView.Catalog -> if (view.activeOnly) progress?.let { body += it.body }
                else body += PaperDialogBody(locale.render("dialog.catalog.description", player), 468)
            is JobsView.Shop -> if (rows.none { it.id == "empty" }) {
                panel(locale.render("dialog.shop.description", player), 332, DialogTables.PanelSkin.ORNATE)
            }
            is JobsView.Leaderboard -> if (leaderboard != null && leaderboard.entries.isNotEmpty()) {
                body += leaderboard.body(player, locale)
            }
            is JobsView.Boosts -> {
                val entries = rows.filter { it.id.startsWith("content_") }
                if (entries.isNotEmpty()) {
                    body += DialogTables.filledBody(
                        entries.map { listOf(name(it.item), join(lore(it.item))) },
                        listOf(locale.render("dialog.boosts.effect-header", player), locale.render("dialog.boosts.scope-header", player)),
                        380, listOf(2, 3), DialogTables.PanelSkin.PLUM,
                    )
                    body += PaperDialogBody(locale.render("dialog.boosts.description", player), 398)
                }
            }
            is JobsView.Help -> {
                val sections = rows.filterNot { it.id == "back" }
                panel(Component.join(JoinConfiguration.separator(Component.text("\n\n")), sections.map {
                    join(listOf(name(it.item)) + lore(it.item))
                }), 390, DialogTables.PanelSkin.COCOA)
            }
            else -> {
                body += PaperDialogBody(locale.render("dialog.$screenId.description", player), 468)
            }
        }
        val buttons = mutableListOf<PaperDialogButton>()
        careers.forEachIndexed { index, career ->
            val label = JobsDialogStyle.role(career.name.color(null), career.role)
            val fullName = JobsDialogStyle.state(career.name.color(null), career.role,
                locale.render("common.unavailable-prefix", player), trailingDetail = false)
            val progress = locale.render("dialog.main.level", player, mapOf(
                "level" to locale.text(career.level), "max" to locale.text(career.maxLevel),
            ))
            val hint = when (career.role) {
                JobsDialogStyle.Role.SELECTED -> "menu.catalog.state-active"
                JobsDialogStyle.Role.UNAVAILABLE -> "menu.job.blocked-locked"
                else -> "menu.catalog.state-available"
            }
            val tooltip = join(listOf(Component.empty(), fullName, career.description, Component.empty(),
                progress, locale.render(hint, player), Component.empty()))
            buttons += button("job_$index", label, tooltip) { openJob(career.id) }
        }
        var previous: PaperDialogButton? = null
        var next: PaperDialogButton? = null
        var back: PaperDialogButton? = null
        // Keep a blocked card on one panel. The inventory action supplies the localized reason.
        val blocked = if (view is JobsView.JobCard) rows.firstOrNull { it.id == "action" && !it.actionable } else null
        rows.forEach { row ->
            if (row === blocked) return@forEach
            if (processing && view is JobsView.ShopConfirm && row.id == "confirm") {
                panel(locale.render("dialog.shop.processing", player), 305, DialogTables.PanelSkin.ORNATE)
                return@forEach
            }
            if (view == JobsView.Main && row.id == "catalog" && careers.isNotEmpty()) return@forEach
            if (view is JobsView.Help && row.id != "back" || view is JobsView.Boosts && row.id.startsWith("content_")) return@forEach
            if (view is JobsView.JobCard && row.id == "earnings" && !row.actionable) return@forEach
            val title = name(row.item)
            val lines = lore(row.item)
            val prose = lines.dropWhile { plain.serialize(it).isBlank() }
            if (view == JobsView.Main && row.id == "profile") {
                val hint = if (careers.isEmpty()) "dialog.main.description" else "dialog.main.pick"
                panel(join(listOf(locale.render(hint, player)) + prose), 300, DialogTables.PanelSkin.COCOA)
                return@forEach
            }
            if (row.id == "empty" && (view is JobsView.Boosts || view is JobsView.Shop)) {
                panel(join(listOf(title) + lines), 325, DialogTables.PanelSkin.PLUM)
                return@forEach
            }
            val tooltip = when {
                view is JobsView.Catalog && view.activeOnly && row.id.startsWith("content_") ->
                    join(listOf(Component.empty(), title) + prose + Component.empty())
                prose.size <= 1 -> join(prose)
                else -> join(listOf(Component.empty()) + prose + Component.empty())
            }
            val buttonRole = role(row.id, row.id.substringAfter('_').toIntOrNull())
            val inline = row.id in setOf("overview", "summary", "status", "self", "empty", "confirm")
            if (inline) {
                when (row.id) {
                    "empty" -> panel(join(listOf(title) + lines), 300, DialogTables.PanelSkin.COCOA)
                    "overview" -> {
                        val overview = if (blocked == null) prose else {
                            val reason = lore(blocked.item).filterNot { plain.serialize(it).isBlank() }
                            prose.filterNot { plain.serialize(it).isBlank() } + Component.empty() + reason
                        }
                        panel(join(overview), 300, DialogTables.PanelSkin.COCOA)
                    }
                    "confirm" -> panel(join(if (row.actionable) prose else listOf(title) + lines), 340,
                        if (view is JobsView.ShopConfirm) DialogTables.PanelSkin.ORNATE else DialogTables.PanelSkin.COCOA)
                    "summary", "status", "self" -> panel(join(listOf(title) + lines),
                        if (view is JobsView.Earnings || view is JobsView.EarningsHours) 300 else 400, DialogTables.PanelSkin.NAVY)
                    else -> body += PaperDialogBody(JobsDialogStyle.text(join(listOf(title) + lines)), 468)
                }
            }
            val hasForwardMarker = forward(row.id, row.id.substringAfter('_').toIntOrNull()) ||
                view is JobsView.JobCard && row.id == "action" && buttonRole == JobsDialogStyle.Role.DESTRUCTIVE
            val label = progress?.labels?.get(row.slot) ?: when {
                view == JobsView.Main && careers.isNotEmpty() -> {
                    val compact = when (row.id) {
                        "active", "boosts", "help", "shop" -> locale.render("dialog.main.${row.id}", player)
                        else -> title
                    }
                    JobsDialogStyle.role(compact, buttonRole)
                }
                view is JobsView.JobCard && hasForwardMarker -> {
                    // Stable navigation labels while earnings load. The tooltip carries the current report or failure.
                    val compact = when (row.id) {
                        "earnings" -> locale.render("menu.earnings.summary-name", player)
                        "leaderboard" -> locale.render("menu.main.leaderboard-name", player)
                        "boosts" -> locale.render("dialog.main.boosts", player)
                        else -> title
                    }
                    JobsDialogStyle.forward(compact, buttonRole)
                }
                view is JobsView.Catalog && row.id.startsWith("content_") -> JobsDialogStyle.state(
                    title,
                    buttonRole,
                    locale.render("common.unavailable-prefix", player),
                    trailingDetail = row.actionable,
                )
                hasForwardMarker -> JobsDialogStyle.forward(title, buttonRole)
                else -> title
            }
            val labelRole = if (hasForwardMarker || view is JobsView.Catalog && row.id.startsWith("content_")) {
                JobsDialogStyle.Role.DEFAULT
            } else buttonRole
            val control = when {
                view is JobsView.Catalog && row.actionable -> button(row.id, label, tooltip, labelRole) { click(row.slot) }
                buttonRole == JobsDialogStyle.Role.UNAVAILABLE -> null
                row.actionable -> button(row.id, label, tooltip, labelRole) { click(row.slot) }
                inline -> null
                else -> button("info_${row.id}", label, tooltip, labelRole) { detail(row.slot) }
            }
            if (control != null) when (row.id) {
                "back", "cancel" -> back = control.copy(
                    label = JobsDialogStyle.back(locale.render("common.back-name", player)),
                    tooltip = locale.render("common.back-lore", player),
                )
                "previous" -> previous = PaperDialogNavigation.previous(control, pageCaption(row.id, title))
                "next" -> next = PaperDialogNavigation.next(control, pageCaption(row.id, title))
                else -> if (view is JobsView.JobCard && row.id == "action" && buttonRole == JobsDialogStyle.Role.SAVE) {
                    buttons.add(0, control)
                } else buttons += control
            }
        }
        val actions = if (view is JobsView.Shop) JobsShopLayout.buttons(player, locale, view.offers, buttons, columns) else buttons
        val parent = requireNotNull(back) { "Jobs dialog requires a parent action" }
        val page = screen(frame.title, body, actions, parent)
        if (view == JobsView.Main) {
            val exit = if (escapeGoesBack && historyReturns(page)) parent else closeButton.copy(closeDialogBeforeAction = true)
            return JobsMainLayout.arrange(page, careers, exit.copy(width = 200))
        }
        if (view is JobsView.JobCard) return JobsMainLayout.card(page, view.jobId, role("action", null))
        if (view is JobsView.EarningsHours && progress != null) {
            fun hourPage(id: String, target: Int): PaperDialogButton {
                val caption = locale.render("dialog.paging.$id", player)
                val hint = locale.render("common.$id-lore", player, mapOf(
                    "page" to locale.text(progress.page), "pages" to locale.text(progress.pages),
                ))
                val control = button(id, caption, hint) { openHours(target) }
                return if (id == "previous") PaperDialogNavigation.previous(control, caption)
                    else PaperDialogNavigation.next(control, caption)
            }
            if (progress.page > 1) previous = hourPage("previous", progress.page - 1)
            if (progress.page < progress.pages) next = hourPage("next", progress.page + 1)
        }
        val paged = PaperDialogNavigation.bottom(page, previous, next)
        return when (view) {
            is JobsView.Levels, is JobsView.EarningsHours -> JobsMainLayout.progress(paged.copy(columns = 2))
            is JobsView.Earnings -> JobsMainLayout.progress(paged)
            is JobsView.Catalog -> if (view.activeOnly) JobsMainLayout.progress(paged.copy(columns = 2)) else paged
            else -> paged
        }
    }

    private fun name(item: ItemStack): Component =
        (item.itemMeta.displayName() ?: Component.empty()).decoration(TextDecoration.ITALIC, false)

    private fun lore(item: ItemStack): List<Component> = item.itemMeta.lore().orEmpty()
        .filterNot { plain.serialize(it).contains("[▶]") }
        .dropLastWhile { plain.serialize(it).isBlank() }
        .map { it.decoration(TextDecoration.ITALIC, false) }

    private fun join(lines: List<Component>) = Component.join(JoinConfiguration.newlines(), lines)
        .decoration(TextDecoration.ITALIC, false)

    private fun titleRole(view: JobsView): JobsDialogStyle.Role = when (view) {
        JobsView.Main, is JobsView.Catalog, is JobsView.JobCard, is JobsView.JoinConfirm, is JobsView.LeaveConfirm,
        is JobsView.Help, is JobsView.Admin, is JobsView.Presets -> JobsDialogStyle.Role.ACTIVITY
        is JobsView.Levels, is JobsView.LeaderboardSelector, is JobsView.Leaderboard -> JobsDialogStyle.Role.PROGRESSION
        is JobsView.Earnings, is JobsView.EarningsHours, is JobsView.Boosts -> JobsDialogStyle.Role.PERSONAL
        is JobsView.Shop, is JobsView.ShopConfirm -> JobsDialogStyle.Role.TRADE
    }

    private val plain = PlainTextComponentSerializer.plainText()
}
