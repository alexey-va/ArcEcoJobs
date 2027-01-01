package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.JoinConfiguration
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogTables
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogBody
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.earnings.EarningsTotals
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Labels are keyed by the same inventory slots as their tooltip and click handlers. */
internal data class ProgressPage(
    val body: List<PaperDialogBody>,
    val labels: Map<Int, Component> = emptyMap(),
    val page: Int = 1,
    val pages: Int = 1,
)

internal class JobsProgressLayout(private val player: Player, private val locale: JobsLocale) {
    fun history(
        days: Map<LocalDate, EarningsTotals>,
        today: LocalDate,
        hour: EarningsTotals,
        retention: Int,
        slots: Map<Int, LocalDate>,
        page: Int,
        pages: Int,
    ): ProgressPage {
        if (days.isEmpty()) return ProgressPage(listOf(panel(
            text("earnings.empty", "days" to retention), DialogTables.PanelSkin.NAVY,
        )))
        val summary = if (page == 1) {
            val week = days.filterKeys { it >= today.minusDays(6) }.values.fold(EarningsTotals(), EarningsTotals::plus)
            val rows = listOf(
                amounts(text("earnings.today"), days[today] ?: EarningsTotals()),
                amounts(text("earnings.hour"), hour),
                amounts(text("earnings.week"), week),
            )
            panel(Component.join(JoinConfiguration.newlines(), rows), DialogTables.PanelSkin.NAVY)
        } else {
            PaperDialogBody(text("earnings.history", "days" to retention, "page" to page, "pages" to pages), 300)
        }
        val labels = slots.mapValues { (_, date) ->
            val total = days.getValue(date)
            val day = if (date == today) text("earnings.today")
                else Component.text(date.format(DATE), NamedTextColor.WHITE)
            val value = money(total)
            val xp = experience(total)
            val dayWidth = DialogTextLayout.naturalWidth(day)
            val coinWidth = DialogTextLayout.naturalWidth(value)
            val xpWidth = DialogTextLayout.naturalWidth(xp)
            if (dayWidth == null || coinWidth == null || xpWidth == null ||
                dayWidth + coinWidth > 137 || xpWidth > 86) {
                // Very large custom amounts remain complete on hover and in the day report.
                decoration.iconButtonLabel(JobsDialogStyle.forward(day, JobsDialogStyle.Role.AVAILABLE), DAY_WIDTH, COINS)
                    ?: day
            } else decoration.buttonLabel(DAY_WIDTH) {
                buttonIcon(COINS)
                at(DialogDecoration.BUTTON_TEXT_X, day, dayWidth)
                at(174 - coinWidth, value, coinWidth)
                at(267 - xpWidth, xp, xpWidth)
                at(275, arrow, arrowWidth)
            }
        }
        return ProgressPage(listOf(summary), labels)
    }

    fun hours(date: LocalDate, zone: ZoneId, hours: Map<Int, EarningsTotals>, requested: Int): ProgressPage {
        if (hours.isEmpty()) return ProgressPage(listOf(panel(text("earnings-hours.empty"), DialogTables.PanelSkin.NAVY)))
        val entries = hours.entries.sortedBy { it.key }
        val pages = (entries.size + HOURS_PER_PAGE - 1) / HOURS_PER_PAGE
        val page = requested.coerceIn(1, pages)
        val time = if (zone.id == "Europe/Moscow") text("earnings-hours.moscow")
            else text("earnings-hours.zone", "zone" to zone.rules.getOffset(date.atStartOfDay(zone).toInstant()))
        val rows = buildList {
            add(amounts(time, hours.values.fold(EarningsTotals(), EarningsTotals::plus)))
            add(Component.empty())
            entries.drop((page - 1) * HOURS_PER_PAGE).take(HOURS_PER_PAGE).forEach { (hour, total) ->
                add(amounts(Component.text("%02d:00–%02d:00".format(hour, (hour + 1) % 24), prose), total))
            }
        }
        return ProgressPage(listOf(panel(Component.join(JoinConfiguration.newlines(), rows), DialogTables.PanelSkin.NAVY)),
            page = page, pages = pages)
    }

    /** One uninterrupted panel. The amount columns line up with the interactive rows underneath. */
    private fun amounts(label: Component, totals: EarningsTotals): Component {
        val coins = money(totals)
        val xp = experience(totals)
        val left = DialogTextLayout.naturalWidth(label)
        val middle = DialogTextLayout.naturalWidth(coins)
        val right = DialogTextLayout.naturalWidth(xp)
        if (left == null || middle == null || right == null || left + middle > 153 || right > 86) {
            return Component.join(JoinConfiguration.separator(Component.space()), label, coins, xp)
        }
        return Component.empty().append(label)
            .append(DialogTextLayout.spacing.padding(160 - left - middle)).append(coins)
            .append(DialogTextLayout.spacing.padding(93 - right)).append(xp)
    }

    fun levels(
        current: Int,
        max: Int,
        xp: Double,
        target: Double?,
        requirements: Map<Int, Pair<Int, Double>>,
    ): ProgressPage {
        val summary = when {
            current >= max -> text("levels.maximum", "level" to current)
            target == null -> text("levels.current", "level" to current, "max" to max)
            else -> text("levels.current", "level" to current, "max" to max).append(Component.text("    "))
                .append(text("levels.progress", "xp" to number(xp), "target" to number(target)))
                .appendNewline().append(text("levels.next", "level" to current + 1,
                    "remaining" to number((target - xp).coerceAtLeast(0.0))))
        }
        return ProgressPage(listOf(panel(summary, DialogTables.PanelSkin.PLUM)),
            requirements.mapValues { (_, entry) -> levelLabel(entry.first, current, entry.second) })
    }

    private fun levelLabel(level: Int, current: Int, required: Double): Component {
        val icon = when {
            level < current -> 0xF9060
            level == current -> 0x10A001
            else -> 0xF9068
        }
        val name = text("levels.short", "level" to level).color(when {
            level < current -> TextColor.color(0x9bd48d)
            level == current -> TextColor.color(0xf4d87a)
            else -> NamedTextColor.WHITE
        })
        val value = when {
            level == current -> text("levels.now")
            required.isFinite() -> text("levels.threshold", "xp" to number(required))
            else -> Component.empty()
        }
        val labelWidth = DialogTextLayout.naturalWidth(name)
        val valueWidth = DialogTextLayout.naturalWidth(value)
        val width = JobsMainLayout.WIDTH
        if (labelWidth == null || valueWidth == null || labelWidth + valueWidth > 93) {
            return decoration.iconButtonLabel(name.append(Component.space()).append(arrow), width, icon) ?: name
        }
        return decoration.buttonLabel(width) {
            buttonIcon(icon)
            at(DialogDecoration.BUTTON_TEXT_X, name, labelWidth)
            at(127 - valueWidth, value, valueWidth)
            at(132, arrow, arrowWidth)
        }
    }

    private fun number(value: Number) = locale.jobNumber(value, player)
    private fun money(totals: EarningsTotals) = text("earnings.money", "money" to number(totals.money))
    private fun experience(totals: EarningsTotals) = text("earnings.experience", "xp" to number(totals.xp))
    private fun text(id: String, vararg values: Pair<String, Any>): Component =
        locale.render("dialog.$id", player, values.associate { (name, value) -> name to locale.text(value) })

    companion object {
        const val DAY_WIDTH = 288
        private const val HOURS_PER_PAGE = 10
        private const val COINS = 0x10A013
        private val DATE = DateTimeFormatter.ofPattern("dd.MM.yyyy")
        private val decoration = DialogDecoration.library()
        private val prose = TextColor.color(0xe8dfd2)
        private val arrow = Component.text("›", TextColor.color(0xc4a7e7))
        private val arrowWidth = requireNotNull(DialogTextLayout.naturalWidth(arrow))

        fun panel(text: Component, skin: DialogTables.PanelSkin): PaperDialogBody =
            DialogTables.filledBody(listOf(listOf(text)), null, 300, listOf(1), skin)
    }
}
