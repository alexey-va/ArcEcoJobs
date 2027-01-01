package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.key.Key
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.ShadowColor
import net.kyori.adventure.text.format.TextColor
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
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
    private const val HALF = 100
    private const val NAME_X = 21
    private const val AXE = 0x10A024
    private const val ANVIL = 0x10A025
    private val iconFont = Key.key("arc:dialog_button_icons")
    private val theme = DialogDecoration.library()
    // Each group forms one row. Extra professions keep their original order after the standard jobs.
    private val professions = mapOf(
        "beekeeper" to 0xE508, "farmer" to 0xE509, "fisherman" to 0xE504,
        "lumberjack" to AXE, "miner" to 0x10A017, "slayer" to 0xE18B,
        "toolsmith" to ANVIL, "smelter" to 0xE5C1, "machinist" to 0xF9069,
        "builder" to 0xE519, "enchanter" to 0xE507, "explorer" to 0xE500,
    )
    private val order = professions.keys.withIndex().associate { it.value to it.index }

    fun arrange(screen: PaperDialogScreen, careers: List<JobsDialogScreens.Career>, exit: PaperDialogButton): PaperDialogScreen {
        val columns = if (careers.isEmpty()) 2 else 3
        // A 320px GUI reserves 10px on both sides. 96 + 100 + 100 and two 2px gutters fit exactly.
        val controls = buildList {
            fun width() = when {
                columns == 2 -> WIDTH
                size % columns == 0 -> 96
                else -> HALF
            }
            fun finish(section: String) {
                if (size % columns == 0) return
                val pair = columns == 3 && size % columns == 1
                fun appendLandscape(label: Component) = add(PaperDialogButton.decoration(
                    PaperDialogActionId.of("fill_${section}_$size"), label, width(),
                ))
                if (pair) appendLandscape(Component.empty())
                appendLandscape(when {
                    pair -> doubleLandscape
                    columns == 3 -> narrowLandscape
                    else -> landscape
                })
            }
            careers.indices.sortedBy { order[careers[it].id] ?: Int.MAX_VALUE }.forEach { index ->
                add(profession(screen.buttons[index].copy(width = width()), careers[index]))
            }
            finish("professions")
            screen.buttons.drop(careers.size).forEach {
                val control = it.copy(width = width())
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
            finish("services")
        }
        return screen.copy(title = heading(screen.title), buttons = controls, columns = columns, exitButton = footer(exit))
    }

    fun card(screen: PaperDialogScreen, jobId: String, action: JobsDialogStyle.Role): PaperDialogScreen {
        val leaving = action == JobsDialogStyle.Role.DESTRUCTIVE
        val controls = screen.buttons.mapTo(mutableListOf()) { button ->
            when (button.id.value) {
                "action" -> if (leaving) icon(button, 0xF9072, 0xF9044)
                    else icon(button, professions[jobId] ?: 0xF9060, 0xF9038)
                "earnings" -> icon(button, 0x10A013, 0xF9018)
                "scale" -> icon(button, 0xF9068, 0xF9020)
                "leaderboard" -> icon(button, 0x10A001, 0xF9020)
                "boosts" -> icon(button, 0x10A019, 0xF9020)
                else -> button
            }
        }
        if (controls.size % 2 == 1) {
            // Keep the destructive action last, away from the position of the join button.
            val index = if (leaving) controls.lastIndex else controls.size
            controls.add(index, PaperDialogButton.decoration(PaperDialogActionId.of("fill_card"), landscape, WIDTH))
        }
        return screen.copy(title = heading(screen.title), buttons = controls, exitButton = screen.exitButton?.let(::footer))
    }

    fun activeProfession(id: String, name: Component, level: Component): Component {
        val width = DialogTextLayout.naturalWidth(level) ?: return name
        val inset = if (id == "explorer") 17 else NAME_X
        val levelX = WIDTH - 7 - width
        val title = fit(name.color(NamedTextColor.WHITE), levelX - inset - 4)
        val symbol = Component.text(Character.toString(professions[id] ?: 0x10A017), NamedTextColor.WHITE)
            .font(iconFont).shadowColor(ShadowColor.none())
        return theme.buttonLabel(WIDTH) {
            at(if (inset == NAME_X) 1 else 0, symbol, requireNotNull(DialogTextLayout.naturalWidth(symbol)))
            at(inset, title, requireNotNull(DialogTextLayout.naturalWidth(title)))
            at(levelX, level.color(TextColor.color(0xc4abff)), width)
        }
    }

    fun progress(screen: PaperDialogScreen): PaperDialogScreen {
        val buttons = buildList<PaperDialogButton> {
            fun fill() = add(PaperDialogButton.decoration(PaperDialogActionId.of("fill_progress_$size"), landscape, WIDTH))
            screen.buttons.forEach { button ->
                if (screen.columns == 2 && size % 2 == 1 && button.id.value in setOf("previous", "next") &&
                    last().id.value != "previous") fill()
                if (screen.columns == 2 && size % 2 == 0 && button.id.value == "next") fill()
                add(when (button.id.value) {
                    "previous" -> icon(button, 0xF9063)
                    "next" -> icon(button, 0xF9064)
                    else -> button
                })
            }
            if (screen.columns == 2 && size % 2 == 1) fill()
        }
        return screen.copy(title = heading(screen.title), buttons = buttons, exitButton = screen.exitButton?.let(::footer))
    }

    private fun footer(exit: PaperDialogButton): PaperDialogButton {
        if (exit.closeDialogBeforeAction) return icon(exit, 0xF9060)
        val caption = exit.label.replaceText { it.match("^‹ ").replacement(Component.empty()).once() }
        return icon(exit.copy(label = caption), 0xF9063, 0xF9050)
    }

    private fun profession(button: PaperDialogButton, job: JobsDialogScreens.Career): PaperDialogButton {
        val point = professions[job.id] ?: 0x10A017
        val symbol = Component.text(Character.toString(point), NamedTextColor.WHITE)
            .font(iconFont).shadowColor(ShadowColor.none())
        val advance = DialogTextLayout.naturalWidth(symbol) ?: return button
        val mark = when (job.role) {
            JobsDialogStyle.Role.SELECTED -> Component.text("✔ ", TextColor.color(0x9bd48d))
            JobsDialogStyle.Role.UNAVAILABLE -> Component.text("× ", TextColor.color(0xff796d))
            else -> null
        }
        // A status marker can stand in for the profession icon on a narrow tile.
        val iconInset = if (job.id == "explorer") 17 else NAME_X
        val markWidth = mark?.let { requireNotNull(DialogTextLayout.naturalWidth(it)) } ?: 0
        val room = button.width - 4 - markWidth
        val showIcon = mark == null || (DialogTextLayout.naturalWidth(button.label) ?: Int.MAX_VALUE) <= room - iconInset
        val inset = if (showIcon) iconInset else 3
        val name = fit(button.label, room - inset)
        return button.copy(label = theme.buttonLabel(button.width) {
            if (showIcon) at(if (inset == NAME_X) 1 else 0, symbol, advance)
            if (mark != null) at(inset, mark, markWidth)
            at(inset + markWidth, name, requireNotNull(DialogTextLayout.naturalWidth(name)))
        })
    }

    // Operator-defined names may be longer than a whole column. Keep the complete name in the tooltip.
    private fun fit(label: Component, room: Int): Component {
        if ((DialogTextLayout.naturalWidth(label) ?: Int.MAX_VALUE) <= room) return label
        val text = PlainTextComponentSerializer.plainText().serialize(label)
        val short = StringBuilder()
        for (point in text.codePoints().iterator()) {
            val candidate = Component.text(short.toString() + Character.toString(point) + "…")
            if ((DialogTextLayout.naturalWidth(candidate) ?: Int.MAX_VALUE) > room) break
            short.appendCodePoint(point)
        }
        return Component.text(short.append("…").toString(), label.color())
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
        val room = button.width - 4 - DialogDecoration.BUTTON_TEXT_X
        // Drop the optional chevron before shortening a localized action such as a paid join or leave.
        val label = if ((DialogTextLayout.naturalWidth(button.label) ?: 0) > room) {
            button.label.replaceText { it.match(" ›$").replacement(Component.empty()).once() }
        } else button.label
        val caption = fit(label, room)
        val decorated = theme.iconButtonLabel(caption, button.width, point, frame) ?: return button
        val hint = if (caption == label) button.tooltip else button.label.appendNewline().append(button.tooltip)
        return button.copy(label = decorated, tooltip = hint)
    }

    // Same 143px crop and native hover masks as /privat's DialogVillageFiller.compact.
    private val bottom = Component.text(Character.toString(0xF2003), NamedTextColor.BLACK).font(Key.key("arc:pylon"))
    private val landscape = theme.buttonLabel(WIDTH) {
        val matte = Component.text(Character.toString(0xF5015), NamedTextColor.BLACK).font(Key.key("arc:skills"))
        at(-2, bottom, 87)
        at(55, bottom, 87)
        at(-2, matte, 142)
        at(0, matte, 142)
        at(-1, Glyph(0xF9091, 142))
    }.shadowColor(ShadowColor.none())

    // A single, continuous /privat panorama spans the two adjacent 100px widgets and their gutter.
    private val doubleLandscape = theme.buttonLabel(HALF) {
        at(-104, bottom, 87)
        at(-46, bottom, 87)
        at(12, bottom, 87)
        at(-104, Glyph(0xF9090, 203))
    }.shadowColor(ShadowColor.none())

    private val narrowLandscape = theme.buttonLabel(HALF) {
        at(-2, bottom, 87)
        at(12, bottom, 87)
        at(-1, Glyph(0xF9092, 99))
    }.shadowColor(ShadowColor.none())
}
