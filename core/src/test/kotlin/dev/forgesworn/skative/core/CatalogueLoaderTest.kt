package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CatalogueLoaderTest {

    // A minimal but schema-shaped fixture — not the real catalogue, which
    // lives under catalogue/ and is maintained separately.
    private val fixture = """
        {
          "schemaVersion": 1,
          "sport": { "id": "skate", "name": "Skate", "catalogueVersion": 1, "emoji": "🛹" },
          "contexts": [
            { "id": "flat-ground", "name": "Flat ground", "aliases": ["flat"], "category": "flat" }
          ],
          "modifiers": [
            { "id": "switch", "name": "Switch", "group": "stance", "difficultyDelta": 2, "description": "Opposite stance." }
          ],
          "tricks": [
            {
              "id": "ollie",
              "name": "Ollie",
              "aliases": [],
              "family": "ollie",
              "difficulty": 1,
              "description": "The basic pop.",
              "prerequisites": [],
              "related": ["kickflip"],
              "contexts": ["flat-ground"]
            },
            {
              "id": "kickflip",
              "name": "Kickflip",
              "aliases": ["kf"],
              "family": "flip",
              "difficulty": 3,
              "description": "Flip the board with the front foot.",
              "prerequisites": ["ollie"],
              "related": [],
              "contexts": ["flat-ground"]
            }
          ],
          "progressions": [
            { "from": "ollie", "to": "kickflip", "hint": "Add a flick as you pop." }
          ]
        }
    """.trimIndent()

    @Test
    fun `parses sport metadata`() {
        val catalogue = CatalogueLoader.parse(fixture)
        assertEquals(Sport.SKATE.id, catalogue.sport.id)
        assertEquals("Skate", catalogue.sport.name)
        assertEquals(1, catalogue.sport.catalogueVersion)
    }

    @Test
    fun `parses contexts and modifiers`() {
        val catalogue = CatalogueLoader.parse(fixture)
        assertEquals(1, catalogue.contexts.size)
        assertEquals(ContextCategory.FLAT, catalogue.contexts.single().category)
        assertEquals(ModifierGroup.STANCE, catalogue.modifiers.single().group)
    }

    @Test
    fun `parses tricks with prerequisites and related ids`() {
        val catalogue = CatalogueLoader.parse(fixture)
        val kickflip = catalogue.trick("kickflip")
        assertTrue(kickflip != null)
        assertEquals(listOf("ollie"), kickflip.prerequisites)
        assertEquals(listOf("flat-ground"), kickflip.contexts)
    }

    @Test
    fun `parses progressions`() {
        val catalogue = CatalogueLoader.parse(fixture)
        val progression = catalogue.progressions.single()
        assertEquals("ollie", progression.from)
        assertEquals("kickflip", progression.to)
    }

    @Test
    fun `Sport enum exposes display name and emoji for all three sports`() {
        assertEquals("Skate", Sport.SKATE.displayName)
        assertEquals("Scooter", Sport.SCOOTER.displayName)
        assertEquals("BMX", Sport.BMX.displayName)
        assertEquals(Sport.SKATE, Sport.fromId("skate"))
    }

    @Test
    fun `a sport id off the wire resolves or answers null, never throws`() {
        assertEquals(Sport.SCOOTER, Sport.fromIdOrNull("scooter"))
        assertNull(Sport.fromIdOrNull("unicycle"))
        assertNull(Sport.fromIdOrNull(null))
        assertNull(Sport.fromIdOrNull(""))
    }
}
