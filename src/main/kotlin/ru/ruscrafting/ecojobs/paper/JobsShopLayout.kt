package ru.ruscrafting.ecojobs.paper

import net.kyori.adventure.text.Component
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextColor
import org.bukkit.entity.Player
import ru.arc.paper.menu.DialogDecoration
import ru.arc.paper.menu.DialogDecoration.Glyph
import ru.arc.paper.menu.DialogTextLayout
import ru.arc.paper.menu.PaperDialogActionId
import ru.arc.paper.menu.PaperDialogButton
import ru.ruscrafting.ecojobs.config.JobsLocale
import ru.ruscrafting.ecojobs.config.ShopCurrency
import ru.ruscrafting.ecojobs.domain.Multipliers

/** Lands-style non-interactive ribbons share the native grid with aligned duration and price cells. */
internal object JobsShopLayout {
    const val WIDTH = 138
    private const val INNER = WIDTH - 4
    private val theme = DialogDecoration.library()

    fun price(offer: ShopOffer) = Component.text(
        offer.price.amount.toPlainString(), TextColor.color(if (offer.affordable) 0xf4d87a else 0xff6b61),
    )

    private val ShopOffer.section get() = if (paid) null else price.currency

    // A partial section may end a native grid, but cannot precede a full-width header.
    fun columns(offers: List<ShopOffer>): Int {
        val sizes = offers.groupingBy { it.section }.eachCount().values.toList()
        return if (sizes.dropLast(1).all { it % 3 == 0 }) 3 else 1
    }

    fun buttons(
        player: Player, locale: JobsLocale, offers: List<ShopOffer>, controls: List<PaperDialogButton>, columns: Int,
    ): List<PaperDialogButton> = buildList {
        val byId = controls.associateBy { it.id.value }
        offers.withIndex().groupBy { it.value.section }.forEach { (currency, entries) ->
            val key = currency?.name?.lowercase() ?: "paid"
            val glyph = if (currency == null) Component.text("✔", NamedTextColor.WHITE)
                else locale.render("menu.shop.currency-$key", player)
            val preset = entries.first().value.preset
            val uniform = currency != null && entries.all {
                it.value.preset.type == preset.type && it.value.preset.multiplierBasisPoints == preset.multiplierBasisPoints
            }
            var title = locale.render("menu.shop.section-$key", player)
            if (uniform) title = title.append(Component.text(" · "))
                .append(locale.render("menu.shop.effect-${preset.type.token}", player))
                .append(Component.text(" ${Multipliers.format(preset.multiplierBasisPoints)}", NamedTextColor.WHITE))
            val ribbon = header(key, currency == ShopCurrency.MONEY, title, glyph)
            if (columns == 1) add(ribbon[1]) else addAll(ribbon)
            entries.forEach { (index, offer) ->
                val control = byId.getValue("content_$index")
                val term = locale.shopDuration(offer.preset.duration, player)
                val label = when {
                    offer.paid -> locale.render("menu.shop.claim", player).append(Component.text(" · ")).append(term)
                    !uniform -> control.label
                    else -> aligned(term, price(offer).append(glyph), offer.affordable) ?: control.label
                }
                add(control.copy(label = label))
            }
        }
    }

    private fun aligned(duration: Component, cost: Component, affordable: Boolean): Component? {
        val left = DialogTextLayout.naturalWidth(duration) ?: return null
        val right = DialogTextLayout.naturalWidth(cost) ?: return null
        if (left + right + 30 > INNER) return null
        return theme.buttonLabel(WIDTH) {
            at(8, duration.colorIfAbsent(NamedTextColor.WHITE), left)
            at(INNER - 18 - right, cost, right)
            if (affordable) at(INNER - 10, Component.text("›", NamedTextColor.WHITE), 4)
        }
    }

    private fun header(key: String, coins: Boolean, title: Component, glyph: Component): List<PaperDialogButton> {
        val base = if (coins) 0xF9000 else 0xF9018
        val fill = Glyph(base + 1, 17)
        val ink = TextColor.color(if (coins) 0x81C5A3 else 0x75B5D9)
        val rule = Component.text("─", ink)
        val titleWidth = DialogTextLayout.naturalWidth(title)
        val iconWidth = DialogTextLayout.naturalWidth(glyph) ?: 10
        return List(3) { column ->
            val label = if (titleWidth == null || titleWidth > INNER - 6) {
                if (column == 1) title else glyph
            } else theme.buttonLabel(WIDTH) {
                // Both outer cells extend three pixels past the caption to cover the native 2px gutter.
                tile(if (column == 0) 14 else -3, if (column == 2) INNER - 14 else INNER + 3, fill)
                when (column) {
                    0 -> { at(-1, Glyph(base, 16)); at(11, glyph, iconWidth) }
                    1 -> at((INNER - titleWidth) / 2, title, titleWidth)
                    2 -> { at(INNER - 14, Glyph(base + 3, 15)); at(INNER - 11 - iconWidth, glyph, iconWidth) }
                }
                if (column != 1) for (x in 28..INNER - 10 step 8) at(if (column == 0) x else INNER - x - 8, rule, 9)
            }
            PaperDialogButton.decoration(PaperDialogActionId.of("section_${key}_$column"), label, WIDTH)
        }
    }
}
