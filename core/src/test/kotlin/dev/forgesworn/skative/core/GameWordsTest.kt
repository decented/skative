package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The word a game is spelled with (decisions-v0.2 §19b). */
class GameWordsTest {

    private fun game(sport: Sport, letters: String) = SkateGame(
        id = "g",
        challengerPubkey = "a".repeat(64),
        opponentPubkey = "b".repeat(64),
        sport = sport,
        letters = letters,
        createdAt = 1,
    )

    @Test
    fun `each sport defaults to its own word`() {
        assertEquals("SKATE", GameWords.forSport(Sport.SKATE))
        assertEquals("SCOOT", GameWords.forSport(Sport.SCOOTER))
        assertEquals("BIKE", GameWords.forSport(Sport.BMX))
    }

    @Test
    fun `the sport's word is what a default challenge sends, and SKATIVE is never the default`() {
        for (sport in Sport.entries) {
            assertEquals(GameWords.forSport(sport), GameWords.resolve(GameWords.Choice.SPORT, "", sport))
        }
        assertEquals("SKATIVE", GameWords.resolve(GameWords.Choice.SKATIVE, "", Sport.SCOOTER))
        assertFalse(Sport.entries.any { GameWords.forSport(it) == GameWords.SKATIVE })
    }

    @Test
    fun `an own word is upper-cased and keeps only A to Z`() {
        assertEquals(GameWords.Typed("SHOP", refused = false), GameWords.filterTyped("shop"))
        assertEquals(GameWords.Typed("MIXED", refused = false), GameWords.filterTyped("MiXeD"))
    }

    @Test
    fun `characters other than letters are dropped and flagged for the hint`() {
        assertEquals(GameWords.Typed("SK", refused = true), GameWords.filterTyped("sk8"))
        assertEquals(GameWords.Typed("AB", refused = true), GameWords.filterTyped("a b"))
        assertEquals(GameWords.Typed("CAF", refused = true), GameWords.filterTyped("café"))
        assertEquals(GameWords.Typed("", refused = true), GameWords.filterTyped("🛹"))
    }

    @Test
    fun `an own word stops at nine letters without being refused`() {
        assertEquals(GameWords.Typed("ABCDEFGHI", refused = false), GameWords.filterTyped("abcdefghijkl"))
    }

    @Test
    fun `an own word is three to nine letters`() {
        assertFalse(GameWords.isValidCustom(""))
        assertFalse(GameWords.isValidCustom("BS"))
        assertTrue(GameWords.isValidCustom("BSK"))
        assertTrue(GameWords.isValidCustom("ABCDEFGHI"))
        assertFalse(GameWords.isValidCustom("ABCDEFGHIJ"))
        assertFalse(GameWords.isValidCustom("sk8er"))
        assertFalse(GameWords.isValidCustom("ABC D"))
    }

    @Test
    fun `an own word that is not sendable resolves to nothing`() {
        assertNull(GameWords.resolve(GameWords.Choice.CUSTOM, "BS", Sport.SKATE))
        assertEquals("SHOPNAME", GameWords.resolve(GameWords.Choice.CUSTOM, "SHOPNAME", Sport.BMX))
    }

    @Test
    fun `a game is named by its own word, in every sport`() {
        assertEquals("SCOOT", GameWords.displayName(game(Sport.SCOOTER, "SCOOT")))
        assertEquals("BIKE", GameWords.displayName(game(Sport.BMX, "BIKE")))
        assertEquals("SKATIVE", GameWords.displayName(game(Sport.SKATE, "SKATIVE")))
        // The word is the game's, not the sport's: a scooter game can be SKATE.
        assertEquals("SKATE", GameWords.displayName(game(Sport.SCOOTER, "SKATE")))
        assertEquals("SKATE", GameWords.displayName(game(Sport.SKATE, "  ")))
    }

    @Test
    fun `the scoreboard spells the game's own word`() {
        val g = game(Sport.SCOOTER, "SCOOT")
        val state = GameState.derive(g, emptyList())
        assertEquals("_ _ _ _ _", state.scoreboardFor(g.challengerPubkey))
        val bike = game(Sport.BMX, "BIKE")
        assertEquals("_ _ _ _", GameState.derive(bike, emptyList()).scoreboardFor(bike.challengerPubkey))
    }
}
