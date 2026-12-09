package dev.forgesworn.skative.data.export

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The identity entry in a backup: whose scrapbook it is, as a pubkey, and
 * never a key (§45). A 0.3.x zip's secret key is read past and dropped.
 */
class BackupIdentityTest {

    private val secret = "7".repeat(64)
    private val pubkey = "a".repeat(64)

    @Test
    fun `an identity round trips through the zip entry`() {
        val identity = BackupIdentity(pubkeyHex = pubkey)

        assertEquals(identity, BackupIdentity.parse(identity.encode()))
    }

    @Test
    fun `the entry this build writes carries no secret key`() {
        val written = BackupIdentity(pubkeyHex = pubkey).encode()

        assertFalse(written.contains("secret", ignoreCase = true), "a backup must never carry a key: $written")
    }

    @Test
    fun `an old entry with a secret key reads as its pubkey only`() {
        val parsed = BackupIdentity.parse("""{"secretKeyHex":"$secret","pubkeyHex":"$pubkey"}""")

        assertEquals(BackupIdentity(pubkey), parsed)
        assertFalse(parsed.toString().contains(secret))
        assertFalse(parsed!!.encode().contains(secret))
    }

    @Test
    fun `anything without a hex pubkey is refused`() {
        assertNull(BackupIdentity.parse(""))
        assertNull(BackupIdentity.parse("not json"))
        assertNull(BackupIdentity.parse("""{"pubkeyHex":"short"}"""))
        assertNull(BackupIdentity.parse("""{"secretKeyHex":"$secret"}"""))
    }

    @Test
    fun `the pubkey is normalised to lower case so a comparison means something`() {
        val parsed = BackupIdentity.parse("""{"pubkeyHex":"${pubkey.uppercase()}"}""")

        assertEquals(pubkey, parsed?.pubkeyHex)
    }
}
