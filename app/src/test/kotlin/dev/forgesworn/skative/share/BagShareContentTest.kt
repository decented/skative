package dev.forgesworn.skative.share

import dev.forgesworn.skative.core.ProgressionState
import dev.forgesworn.skative.core.TrickGroup
import dev.forgesworn.skative.core.TrickStatus
import dev.forgesworn.skative.core.TrickStatusRow
import dev.forgesworn.skative.ui.home.StickerCardUi
import kotlin.test.Test
import kotlin.test.assertEquals

class BagShareContentTest {

    private fun row(id: String, status: TrickStatus, best: Int = 0, difficulty: Int = 3) =
        TrickStatusRow(id, id.replaceFirstChar { it.uppercase() }, "flip", difficulty, status, landedContextCount = 0, workingOn = false, bestLandedCount = best)

    private fun card(name: String, state: ProgressionState, context: String = "Flat ground", mods: List<String> = emptyList()) = StickerCardUi(
        claimId = "c-$name", variantKey = "v-$name", stickerPath = "/s/$name.jpg", trickName = name, contextName = context,
        modifierNames = mods, state = state, clipCount = 3, performedAt = 0L,
    )

    @Test
    fun `the paper bag counts the Bag's two sections, not landed-or-better`() {
        val rows = listOf(
            row("a", TrickStatus.IN_THE_BAG, 3), row("b", TrickStatus.IN_THE_BAG, 4),
            row("c", TrickStatus.LANDED, 1), row("d", TrickStatus.SKETCHY), row("e", TrickStatus.NOT_TRIED),
        )
        assertEquals(PaperCounts(inTheBag = 2, landed = 1), BagShareContent.paperCounts(rows))
        assertEquals(PaperCounts(0, 0), BagShareContent.paperCounts(emptyList()))
    }

    @Test
    fun `families keep the Tricks list's order and carry the landed counts`() {
        val groups = listOf(
            TrickGroup("ollie", "Ollie", listOf(row("ollie", TrickStatus.IN_THE_BAG, 5, difficulty = 2))),
            TrickGroup("flip", "Flip", listOf(row("kickflip", TrickStatus.LANDED, 1), row("heelflip", TrickStatus.NOT_TRIED))),
        )
        val families = BagShareContent.paperFamilies(groups)
        assertEquals(listOf("Ollie", "Flip"), families.map { it.name })
        assertEquals(listOf(PaperRow("Ollie", 2, 5)), families[0].rows)
        assertEquals(listOf(1, 0), families[1].rows.map { it.bestLandedCount })
    }

    @Test
    fun `a tile says modifiers then context`() {
        assertEquals("Ledge", BagShareContent.tileSubtitle(emptyList(), "Ledge"))
        assertEquals("Switch · Ledge", BagShareContent.tileSubtitle(listOf("Switch"), "Ledge"))
        assertEquals("Switch · Fakie · Ledge", BagShareContent.tileSubtitle(listOf("Switch", "Fakie"), "Ledge"))
        assertEquals("Ledge", BagShareContent.tileSubtitle(listOf(" "), "Ledge"))
    }

    @Test
    fun `picture tiles keep their order and badge by state`() {
        val tiles = BagShareContent.pictureTiles(
            listOf(card("Kickflip", ProgressionState.IN_THE_BAG, mods = listOf("Switch")), card("Ollie", ProgressionState.LANDED)),
            "In the bag", "Landed",
        )
        assertEquals(listOf("Kickflip", "Ollie"), tiles.map { it.title })
        assertEquals(TileBadge(TileBadge.Kind.IN_THE_BAG, "In the bag"), tiles[0].badge)
        assertEquals(TileBadge(TileBadge.Kind.LANDED, "Landed"), tiles[1].badge)
        assertEquals("Switch · Flat ground", tiles[0].subtitle)
        assertEquals("/s/Ollie.jpg", tiles[1].stickerPath)
    }
}
