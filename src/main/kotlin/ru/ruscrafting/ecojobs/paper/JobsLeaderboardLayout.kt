package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.`object`.ObjectContents
import net.kyori.adventure.text.`object`.PlayerHeadObjectContents
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogBody
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.integration.RankingEntry
import java.text.DecimalFormat

/** Holds just the visible rows so an unchanged refresh sends no new screen or inventory. */
internal data class LeaderboardPage(
    val firstRank: Int,
    val entries: List<RankingEntry>,
    val ownRank: Int?,
    val own: RankingEntry?,
    val pages: Int,
    val status: String?,
) {
    fun body(player: Player, locale: JobsLocale): List<PaperDialogBody> {
        val number = DecimalFormat("#,##0.##")
        fun label(key: String) = locale.render("dialog.leaderboard.$key", player)
        val heads = mutableMapOf<String, Component>()
        val rows = entries.mapIndexed { index, entry ->
            val rank = firstRank + index
            val tag = "jobs-head-$index"
            val head = ObjectContents.playerHead().id(entry.uuid).name(entry.name.take(16)).hat(true)
            entry.texture?.let { head.profileProperty(PlayerHeadObjectContents.property("textures", it.value, it.signature)) }
            heads[tag] = Component.`object`(head.build()).color(NamedTextColor.WHITE)
            // Core measures only text. Reserve the native head's advance and substitute it after layout.
            val face = DialogTextLayout.spacing.padding(8).insertion(tag)
            val color = if (rank == ownRank) 0x85DFC4 else 0xFFFFFF
            listOf(
                rankLabel(rank),
                Component.empty().append(face).append(Component.text(" ${entry.name}", TextColor.color(color))),
                Component.text(entry.level, TextColor.color(0xF4D87A)),
                Component.text(number.format(entry.xp), TextColor.color(0x92BED8)),
            )
        }
        fun withHeads(node: Component): Component = heads[node.insertion()] ?: node.children(node.children().map(::withHeads))
        val table = DialogTables.filledBody(
            rows, listOf(label("place"), label("player"), label("level"), label("xp")),
            316, listOf(36, 111, 22, 57), DialogTables.PanelSkin.NAVY,
        )
        val personal = if (own == null) label("unranked") else locale.render("dialog.leaderboard.personal", player, mapOf(
            "rank" to locale.text(ownRank), "level" to locale.text(own.level), "xp" to locale.text(number.format(own.xp)),
        ))
        return listOf(table.copy(text = withHeads(table.text)), PaperDialogBody(personal, 316))
    }
}

internal fun rankLabel(rank: Int): Component = Component.text("#$rank", TextColor.color(when (rank) {
    1 -> 0xFFD66E
    2 -> 0xDCE5ED
    3 -> 0xE2A176
    else -> 0x92BED8
}))
