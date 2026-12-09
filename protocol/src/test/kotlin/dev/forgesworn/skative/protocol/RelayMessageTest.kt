package dev.forgesworn.skative.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RelayMessageTest {

    private val signer = LocalSigner("0000000000000000000000000000000000000000000000000000000000000001")

    private fun sampleEvent(): NostrEvent = signer.signBlocking(
        UnsignedEvent(kind = 1, createdAt = 1_700_000_000, tags = listOf(listOf("t", "skate")), content = "hi"),
        auxRand = ByteArray(32),
    )

    @Test
    fun `filter serialises only the fields that are set`() {
        assertEquals("{}", Filter().toJson().toString())
        val filter = Filter(
            kinds = listOf(30580),
            authors = listOf("aa"),
            tags = mapOf("d" to listOf("claim-1"), "a" to listOf("30580:aa:claim-1")),
            since = 100,
            limit = 20,
        )
        assertEquals(
            """{"authors":["aa"],"kinds":[30580],"#a":["30580:aa:claim-1"],"#d":["claim-1"],"since":100,"limit":20}""",
            filter.toJson().toString(),
        )
        assertEquals(filter, Filter.fromJson(filter.toJson()))
    }

    @Test
    fun `an empty kinds list is not the same as no kinds constraint`() {
        assertEquals("""{"kinds":[]}""", Filter(kinds = emptyList()).toJson().toString())
        assertNull(Filter.fromJson(Json.parseToJsonElement("{}").jsonObject).kinds)
    }

    @Test
    fun `REQ encodes the NIP-01 frame and round trips`() {
        val req = ClientMessage.Req("sub1", listOf(Filter(kinds = listOf(1)), Filter(limit = 5)))
        assertEquals("""["REQ","sub1",{"kinds":[1]},{"limit":5}]""", req.encode())
        assertEquals(req, parseClientMessage(req.encode()))
    }

    @Test
    fun `EVENT and CLOSE round trip`() {
        val event = ClientMessage.Event(sampleEvent())
        assertTrue(event.encode().startsWith("""["EVENT",{"kind":1"""))
        assertEquals(event, parseClientMessage(event.encode()))

        val close = ClientMessage.Close("sub1")
        assertEquals("""["CLOSE","sub1"]""", close.encode())
        assertEquals(close, parseClientMessage(close.encode()))
    }

    @Test
    fun `a REQ needs a filter and a bounded subscription id`() {
        assertFailsWithIllegalArgument { ClientMessage.Req("sub1", emptyList()) }
        assertFailsWithIllegalArgument { ClientMessage.Req("", listOf(Filter())) }
        assertFailsWithIllegalArgument { ClientMessage.Req("x".repeat(65), listOf(Filter())) }
    }

    @Test
    fun `relay frames parse`() {
        val event = sampleEvent()
        assertEquals(
            RelayMessage.Event("sub1", event),
            RelayMessage.parse("""["EVENT","sub1",${event.toCompactJson()}]"""),
        )
        assertEquals(
            RelayMessage.Ok(event.id, true, ""),
            RelayMessage.parse("""["OK","${event.id}",true,""]"""),
        )
        assertEquals(
            RelayMessage.Ok(event.id, false, "blocked: no"),
            RelayMessage.parse("""["OK","${event.id}",false,"blocked: no"]"""),
        )
        assertEquals(RelayMessage.Eose("sub1"), RelayMessage.parse("""["EOSE","sub1"]"""))
        assertEquals(RelayMessage.Closed("sub1", "error: bad"), RelayMessage.parse("""["CLOSED","sub1","error: bad"]"""))
        assertEquals(RelayMessage.Notice("slow down"), RelayMessage.parse("""["NOTICE","slow down"]"""))
        assertEquals(RelayMessage.Auth("challenge-1"), RelayMessage.parse("""["AUTH","challenge-1"]"""))
    }

    @Test
    fun `an OK with no message defaults to empty rather than failing`() {
        assertEquals(RelayMessage.Ok("aa", true, ""), RelayMessage.parse("""["OK","aa",true]"""))
    }

    @Test
    fun `malformed relay frames parse to null instead of throwing`() {
        listOf(
            "",
            "not json",
            "{}",
            "[]",
            """["EVENT"]""",
            """["EVENT","sub1"]""",
            """["EVENT","sub1",{"kind":1}]""",
            """["OK"]""",
            """["OK","aa","yes"]""",
            """["EOSE"]""",
            """["WHAT","sub1"]""",
            """["NOTICE",{"a":1}]""",
        ).forEach { assertNull(RelayMessage.parse(it), "expected null for $it") }
    }

    @Test
    fun `relay frames re-encode to what was parsed`() {
        listOf(
            RelayMessage.Ok("aa", true, "") as RelayMessage,
            RelayMessage.Eose("sub1"),
            RelayMessage.Closed("sub1", "error"),
            RelayMessage.Notice("hi"),
            RelayMessage.Auth("challenge"),
            RelayMessage.Event("sub1", sampleEvent()),
        ).forEach { assertEquals(it, RelayMessage.parse(it.encode())) }
    }

    @Test
    fun `filter matching honours every constraint`() {
        val event = sampleEvent()
        assertTrue(Filter().matches(event))
        assertTrue(Filter(kinds = listOf(1), authors = listOf(event.pubkey)).matches(event))
        assertTrue(Filter(tags = mapOf("t" to listOf("skate", "bmx"))).matches(event))
        assertTrue(!Filter(kinds = listOf(2)).matches(event))
        assertTrue(!Filter(ids = listOf("00")).matches(event))
        assertTrue(!Filter(tags = mapOf("t" to listOf("bmx"))).matches(event))
        assertTrue(!Filter(since = event.createdAt + 1).matches(event))
        assertTrue(!Filter(until = event.createdAt - 1).matches(event))
    }

    @Test
    fun `encoded client frames are JSON arrays`() {
        val decoded = Json.parseToJsonElement(ClientMessage.Close("s").encode())
        assertTrue(decoded is JsonArray)
    }

    private fun assertFailsWithIllegalArgument(block: () -> Unit) {
        try {
            block()
            throw AssertionError("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
