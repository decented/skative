package dev.forgesworn.skative.protocol

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SignetDependantStatusTest {

    /** The guardian's per-dependant endpoint key: the bunker Skative is paired to. */
    private val guardian = LocalSigner("0000000000000000000000000000000000000000000000000000000000000011")

    /** This device's NIP-46 transport key, the one Skative already holds. */
    private val transport = LocalSigner("0000000000000000000000000000000000000000000000000000000000000012")

    private val someoneElse = LocalSigner("0000000000000000000000000000000000000000000000000000000000000013")

    /** What Signet publishes: kind 30078, NIP-44 to the child's transport key. */
    private suspend fun guardianEvent(
        payload: String,
        recipient: String = transport.pubkeyHex,
        dTag: String = "signet:dependant-status",
        kind: Int = 30078,
        author: LocalSigner = guardian,
        createdAt: Long = 1_757_030_400,
    ): NostrEvent = author.sign(
        UnsignedEvent(
            kind = kind,
            createdAt = createdAt,
            tags = listOf(listOf("d", dTag), listOf("p", recipient)),
            content = author.nip44Encrypt(recipient, payload),
        ),
    )

    private fun payload(stage: String, updatedAt: Long = 1_757_000_000, guardianName: String? = null): String =
        buildString {
            append("""{"v":1,"stage":"$stage","updatedAt":$updatedAt""")
            guardianName?.let { append(""","guardianName":"$it"""") }
            append("}")
        }

    @Test
    fun `a record from anybody but the paired guardian is not read`() = runTest {
        // The `p` tag and the NIP-44 conversation are both symmetric: anybody
        // who knows this device's transport pubkey can address it and encrypt
        // to it. Only the paired endpoint key says it came from the guardian.
        val event = guardianEvent(payload("full-autonomy"), author = someoneElse)
        assertNull(SignetDependantStatus.parse(event, transport, guardian.pubkeyHex))
    }

    @Test
    fun `a pairing with no known guardian key reads nothing`() = runTest {
        // A nostrconnect:// pairing may never have learned the endpoint key.
        // With nothing to pin the author to, there is no record we may trust.
        val event = guardianEvent(payload("full-autonomy"))
        assertNull(SignetDependantStatus.parse(event, transport, null))
    }

    @Test
    fun `the paired guardian's own record is read`() = runTest {
        val event = guardianEvent(payload("full-autonomy"))
        assertEquals(
            SignetDependantStatus.Stage.FULL_AUTONOMY,
            SignetDependantStatus.parse(event, transport, guardian.pubkeyHex.uppercase())?.stage,
        )
    }

    @Test
    fun `an unknown stage keeps the token the guardian actually published`() = runTest {
        val status = SignetDependantStatus.parse(
            guardianEvent(payload("supervised-evenings")),
            transport,
            guardian.pubkeyHex,
        )!!
        assertEquals(SignetDependantStatus.Stage.UNKNOWN, status.stage)
        assertEquals("supervised-evenings", status.rawStage)
    }

    @Test
    fun `the kind and d tag are Signet's`() {
        assertEquals(30078, SignetDependantStatus.KIND)
        assertEquals("signet:dependant-status", SignetDependantStatus.D_TAG)
    }

    @Test
    fun `the filter asks for the record addressed to this device`() {
        assertEquals(
            Filter(
                kinds = listOf(30078),
                tags = mapOf(
                    "d" to listOf("signet:dependant-status"),
                    "p" to listOf(transport.pubkeyHex),
                ),
                limit = 1,
            ),
            SignetDependantStatus.filter(transport.pubkeyHex),
        )
    }

    @Test
    fun `the filter pins the guardian when the pairing is known`() {
        val filter = SignetDependantStatus.filter(transport.pubkeyHex, guardian.pubkeyHex)
        assertEquals(listOf(guardian.pubkeyHex), filter.authors)
    }

    @Test
    fun `the filter normalises the hex it is given`() {
        val filter = SignetDependantStatus.filter(transport.pubkeyHex.uppercase(), guardian.pubkeyHex.uppercase())
        assertEquals(listOf(guardian.pubkeyHex), filter.authors)
        assertEquals(listOf(transport.pubkeyHex), filter.tags["p"])
    }

    @Test
    fun `a status encrypted by the guardian to this device is read`() = runTest {
        val event = guardianEvent(payload("full-autonomy", updatedAt = 1_757_000_000, guardianName = "Mum"))
        val status = SignetDependantStatus.parse(event, transport, guardian.pubkeyHex)!!

        assertEquals(SignetDependantStatus.Stage.FULL_AUTONOMY, status.stage)
        assertEquals(1_757_000_000, status.updatedAt)
        assertEquals("Mum", status.guardianName)
        assertEquals(guardian.pubkeyHex, status.guardianPubkey)
        assertEquals(1_757_030_400, status.createdAt)
    }

    @Test
    fun `every stage Signet knows about is read`() = runTest {
        suspend fun stage(token: String) =
            SignetDependantStatus.parse(guardianEvent(payload(token)), transport, guardian.pubkeyHex)!!.stage

        assertEquals(SignetDependantStatus.Stage.FULL_CONTROL, stage("full-control"))
        assertEquals(SignetDependantStatus.Stage.REQUEST_APPROVE, stage("request-approve"))
        assertEquals(SignetDependantStatus.Stage.AUTONOMOUS_ALERTS, stage("autonomous-alerts"))
        assertEquals(SignetDependantStatus.Stage.AUTONOMOUS_LOGGING, stage("autonomous-logging"))
        assertEquals(SignetDependantStatus.Stage.FULL_AUTONOMY, stage("full-autonomy"))
    }

    @Test
    fun `a stage this build has never heard of is unknown, not an error`() = runTest {
        val status =
            SignetDependantStatus.parse(guardianEvent(payload("supervised-evenings")), transport, guardian.pubkeyHex)!!
        assertEquals(SignetDependantStatus.Stage.UNKNOWN, status.stage)
        assertFalse(SignetDependantStatus.feedAllowed(status.stage))
    }

    @Test
    fun `a payload from a future schema version is ignored`() = runTest {
        val event = guardianEvent("""{"v":2,"stage":"full-autonomy","updatedAt":1757000000}""")
        assertNull(SignetDependantStatus.parse(event, transport, guardian.pubkeyHex))
    }

    @Test
    fun `a payload with no usable updatedAt is ignored`() = runTest {
        assertNull(
            SignetDependantStatus.parse(
                guardianEvent(payload("full-autonomy", updatedAt = 0)),
                transport,
                guardian.pubkeyHex,
            ),
        )
        assertNull(
            SignetDependantStatus.parse(
                guardianEvent("""{"v":1,"stage":"full-autonomy"}"""),
                transport,
                guardian.pubkeyHex,
            ),
        )
    }

    @Test
    fun `a payload with no stage is ignored`() = runTest {
        val event = guardianEvent("""{"v":1,"updatedAt":1757000000}""")
        assertNull(SignetDependantStatus.parse(event, transport, guardian.pubkeyHex))
    }

    @Test
    fun `the wrong kind or the wrong d tag is not a status record`() = runTest {
        assertNull(
            SignetDependantStatus.parse(
                guardianEvent(payload("full-autonomy"), kind = 30079),
                transport,
                guardian.pubkeyHex,
            ),
        )
        assertNull(
            SignetDependantStatus.parse(
                guardianEvent(payload("full-autonomy"), dTag = "signet:other"),
                transport,
                guardian.pubkeyHex,
            ),
        )
    }

    @Test
    fun `a record addressed to another device is not ours to read`() = runTest {
        val event = guardianEvent(payload("full-autonomy"), recipient = someoneElse.pubkeyHex)
        assertNull(SignetDependantStatus.parse(event, transport, guardian.pubkeyHex))
    }

    @Test
    fun `a record we cannot decrypt is ignored rather than thrown`() = runTest {
        // Right shape, right p tag, but encrypted by somebody who is not the
        // author -- the MAC will not check out.
        val event = guardian.sign(
            UnsignedEvent(
                kind = 30078,
                createdAt = 1,
                tags = listOf(listOf("d", "signet:dependant-status"), listOf("p", transport.pubkeyHex)),
                content = someoneElse.nip44Encrypt(transport.pubkeyHex, payload("full-autonomy")),
            ),
        )
        assertNull(SignetDependantStatus.parse(event, transport, guardian.pubkeyHex))
    }

    @Test
    fun `content that is not a payload at all is ignored`() = runTest {
        assertNull(SignetDependantStatus.parse(guardianEvent("not json"), transport, guardian.pubkeyHex))
        assertNull(SignetDependantStatus.parse(guardianEvent("[1,2,3]"), transport, guardian.pubkeyHex))

        val notEvenCiphertext = guardian.sign(
            UnsignedEvent(
                kind = 30078,
                createdAt = 1,
                tags = listOf(listOf("d", "signet:dependant-status"), listOf("p", transport.pubkeyHex)),
                content = "plain text, no NIP-44 anywhere",
            ),
        )
        assertNull(SignetDependantStatus.parse(notEvenCiphertext, transport, guardian.pubkeyHex))
    }

    @Test
    fun `a guardian name is stripped of control characters and capped`() = runTest {
        val nasty = SignetDependantStatus.parse(
            guardianEvent(payload("full-control", guardianName = "M\\u202eum")),
            transport,
            guardian.pubkeyHex,
        )!!
        assertEquals("Mum", nasty.guardianName)

        val long = SignetDependantStatus.parse(
            guardianEvent(payload("full-control", guardianName = "M".repeat(200))),
            transport,
            guardian.pubkeyHex,
        )!!
        assertEquals(64, long.guardianName!!.length)
    }

    @Test
    fun `a guardian name that sanitises away is simply absent`() = runTest {
        val status = SignetDependantStatus.parse(
            guardianEvent(payload("full-control", guardianName = "   ")),
            transport,
            guardian.pubkeyHex,
        )!!
        assertNull(status.guardianName)
    }

    @Test
    fun `only full autonomy opens the feed`() {
        assertTrue(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.FULL_AUTONOMY))
        assertFalse(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.FULL_CONTROL))
        assertFalse(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.REQUEST_APPROVE))
        assertFalse(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.AUTONOMOUS_ALERTS))
        assertFalse(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.AUTONOMOUS_LOGGING))
        assertFalse(SignetDependantStatus.feedAllowed(SignetDependantStatus.Stage.UNKNOWN))
        assertFalse(SignetDependantStatus.feedAllowed(null))
    }
}
