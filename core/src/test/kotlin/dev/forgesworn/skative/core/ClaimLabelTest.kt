package dev.forgesworn.skative.core

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Published claims carry the human-readable label alongside the ids
 * (decisions-v0.2 §3) so other clients can render them without the catalogue.
 */
class ClaimLabelTest {

    private val catalogue = CatalogueLoader.parse(
        """
        {
          "schemaVersion": 1,
          "sport": { "id": "skate", "name": "Skate", "catalogueVersion": 1, "emoji": "S" },
          "contexts": [
            { "id": "flat", "name": "Flat ground", "aliases": ["flat"], "category": "flat" },
            { "id": "ledge", "name": "Ledge", "aliases": [], "category": "street" }
          ],
          "modifiers": [
            { "id": "switch", "name": "Switch", "group": "stance", "difficultyDelta": 2, "description": "Opposite stance." },
            { "id": "backside", "name": "Backside", "group": "rotation", "difficultyDelta": 1, "description": "Back to the obstacle." },
            { "id": "to-fakie", "name": "To fakie", "group": "landing", "difficultyDelta": 1, "description": "Roll away fakie." }
          ],
          "tricks": [
            {
              "id": "kickflip", "name": "Kickflip", "aliases": ["kf"], "family": "flip",
              "difficulty": 3, "description": "Flip the board.",
              "prerequisites": [], "related": [], "contexts": ["flat", "ledge"]
            }
          ],
          "progressions": [{ "from": "kickflip", "to": "kickflip", "hint": "n/a" }]
        }
        """.trimIndent(),
    )

    @Test
    fun `a plain trick reads as trick on context`() {
        assertEquals("Kickflip on Flat ground", ClaimLabel.build(catalogue, "kickflip", "flat", emptyList()))
    }

    @Test
    fun `leading modifiers come before the trick name in group order`() {
        assertEquals(
            "Switch Backside Kickflip on Ledge",
            ClaimLabel.build(catalogue, "kickflip", "ledge", listOf("backside", "switch")),
        )
    }

    @Test
    fun `landing modifiers read after the trick name`() {
        assertEquals(
            "Switch Kickflip to fakie on Ledge",
            ClaimLabel.build(catalogue, "kickflip", "ledge", listOf("to-fakie", "switch")),
        )
    }

    @Test
    fun `unknown ids fall back to the raw id rather than throwing`() {
        assertEquals("nollie boneless on rail", ClaimLabel.build(catalogue, "boneless", "rail", listOf("nollie")))
    }
}
