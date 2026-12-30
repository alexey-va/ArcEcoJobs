package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.DialogHeading
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.arc.paper.menu.PaperDialogScreen

/** The profession list and the service controls each start on a fresh native row. */
internal object JobsMainLayout {
    const val WIDTH = 143
    private const val GRID_WIDTH = 2 * WIDTH + 2
    private val theme = DialogDecoration.library()
    private val professions = mapOf(
        "beekeeper" to 0xE508, "builder" to 0xE519, "enchanter" to 0xE507,
        "explorer" to 0xE500, "farmer" to 0xE509, "fisherman" to 0xE504,
        "lumberjack" to 0x1FA93, "miner" to 0x10A017, "slayer" to 0xE18B,
        "smelter" to 0xE5C1, "toolsmith" to 0xE51B,
    )

    fun arrange(screen: PaperDialogScreen, careers: List<JobsDialogScreens.Career>, exit: PaperDialogButton): PaperDialogScreen {
        // Keep the entire localized locked marker and the profession name readable, even at 320px.
        val compact = screen.buttons.all {
            (DialogTextLayout.naturalWidth(it.label) ?: Int.MAX_VALUE) <= WIDTH - 4 - DialogDecoration.BUTTON_TEXT_X
        }
        val width = if (compact) WIDTH else GRID_WIDTH
        val controls = buildList {
            careers.forEachIndexed { index, job ->
                add(icon(screen.buttons[index].copy(width = width), professions[job.id] ?: 0x10A017))
            }
            if (compact && size % 2 == 1) add(village("fill_professions"))
            screen.buttons.drop(careers.size).forEach {
                val control = it.copy(width = width)
                add(when (control.id.value) {
                    "catalog" -> icon(control, 0x10A017)
                    "active" -> icon(control, 0x10A000, 0xF9020)
                    "leaderboard" -> icon(control, 0x10A001, 0xF9020)
                    "boosts" -> icon(control, 0x10A019, 0xF9020)
                    "shop" -> icon(control, 0x10A013, 0xF9020)
                    "help" -> icon(control, 0x10A01C, 0xF9018)
                    "admin" -> icon(control, 0xF9069, 0xF9018)
                    else -> control
                })
            }
            if (compact && size % 2 == 1) add(village("fill_services"))
        }
        val footer = if (exit.closeDialogBeforeAction) icon(exit, 0xF9060) else {
            val caption = exit.label.replaceText { it.match("^‹ ").replacement(Component.empty()).once() }
            icon(exit.copy(label = caption), 0xF9063, 0xF9050)
        }
        return screen.copy(title = heading(screen.title), buttons = controls, columns = if (compact) 2 else 1, exitButton = footer)
    }

    private fun heading(title: Component): Component {
        val text = DialogHeading.H2.apply(title)
        val width = DialogTextLayout.naturalWidth(text) ?: return title
        if (width !in 1..128) return title
        val row = theme.headingBody(text, minOf(width + 152, 248), DialogDecoration.HeadingStyle.DIAMOND)
        return DialogTextLayout.spacing.padding(30).append(row.text)
    }

    private fun icon(button: PaperDialogButton, point: Int, base: Int? = null): PaperDialogButton {
        val frame = base?.let { DialogDecoration.ButtonFrame(Glyph(it, 16), Glyph(it + 1, 17), Glyph(it + 3, 15)) }
        val label = theme.iconButtonLabel(button.label, button.width, point, frame) ?: return button
        return button.copy(label = label)
    }

    // Same 143px crop and native hover masks as /privat's DialogVillageFiller.compact.
    private val landscape = theme.buttonLabel(WIDTH) {
        val bottom = Component.text(Character.toString(0xF2003), NamedTextColor.BLACK).font(Key.key("arc:pylon"))
        val matte = Component.text(Character.toString(0xF5015), NamedTextColor.BLACK).font(Key.key("arc:skills"))
        at(-2, bottom, 87)
        at(55, bottom, 87)
        at(-2, matte, 142)
        at(0, matte, 142)
        at(-1, Glyph(0xF9091, 142))
    }.shadowColor(ShadowColor.none())

    private fun village(id: String) = PaperDialogButton.decoration(PaperDialogActionId.of(id), landscape, WIDTH)
}
