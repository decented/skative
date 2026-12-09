package dev.forgesworn.skative.identity

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ProfileMetadataTest {
    @Test
    fun `changing a handle preserves every other public profile field`() {
        val content = """{"name":"Before","display_name":"Before","picture":"https://example.com/photo","about":"Bio","banner":"https://example.com/banner","website":"https://example.com","nip05":"rider@example.com","custom":{"v":2}}"""
        val before = Json.parseToJsonElement(content).jsonObject
        val after = Json.parseToJsonElement(mergeProfileChanges(content, skateHandleChanges(" After "))).jsonObject

        assertEquals("After", after["name"]!!.jsonPrimitive.content)
        assertEquals("After", after["display_name"]!!.jsonPrimitive.content)
        assertEquals(before.filterKeys { it !in setOf("name", "display_name") }, after.filterKeys { it !in setOf("name", "display_name") })
    }

    @Test
    fun `a profile with no name keeps its other fields when adding a handle`() {
        val after = Json.parseToJsonElement(mergeProfileChanges("""{"about":"Bio"}""", skateHandleChanges("Rider"))).jsonObject
        assertEquals("Bio", after["about"]!!.jsonPrimitive.content)
        assertEquals("Rider", after["name"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an unreadable profile cannot become an empty replacement`() {
        assertFailsWith<IllegalArgumentException> { mergeProfileChanges("[]", skateHandleChanges("Rider")) }
        assertFailsWith<IllegalArgumentException> { mergeProfileChanges("broken", skateHandleChanges("Rider")) }
    }

    @Test
    fun `a name-only draft preserves a newer address and metadata`() {
        val changes = editedProfileFields("Before", null, "After", "")
        val after = Json.parseToJsonElement(mergeProfileChanges("""{"name":"Before","nip05":"new@example.com","about":"New bio"}""", changes)).jsonObject
        assertEquals("After", after["name"]!!.jsonPrimitive.content)
        assertEquals("new@example.com", after["nip05"]!!.jsonPrimitive.content)
        assertEquals("New bio", after["about"]!!.jsonPrimitive.content)
    }

    @Test
    fun `explicitly clearing an address removes only that field`() {
        val changes = editedProfileFields("Rider", "old@example.com", " Rider ", " ")
        val after = Json.parseToJsonElement(mergeProfileChanges("""{"name":"Rider","nip05":"old@example.com","picture":"photo"}""", changes)).jsonObject
        assertEquals(setOf("nip05"), changes.keys)
        assertEquals(setOf("name", "picture"), after.keys)
        assertEquals(true, editedProfileFields("Rider", null, " Rider ", " ").isEmpty())
    }

    @Test
    fun `replacement timestamps supersede ties without extending far-future profiles`() {
        assertEquals(100L, profileEditTimestamp(100, null))
        assertEquals(100L, profileEditTimestamp(100, 99))
        assertEquals(101L, profileEditTimestamp(100, 100))
        assertEquals(102L, profileEditTimestamp(100, 101))
        assertEquals(null, profileEditTimestamp(100, Long.MAX_VALUE))
    }
}
