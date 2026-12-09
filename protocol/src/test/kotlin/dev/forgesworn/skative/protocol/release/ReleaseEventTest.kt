package dev.forgesworn.skative.protocol.release

import dev.forgesworn.skative.protocol.Entropy
import dev.forgesworn.skative.protocol.Events
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Schnorr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private const val CHANNEL = "skative-android-apk"
private const val SHA256 = "f8e4c52ffccd77abf6ecb3ff01d0385237ad628e8ca9fed7d07fb4f88e29b449"
private const val CERT = "beaeed7da1b487ba3426f4d3737ef3dd6c1c08c6790a6bd994a9eaaa89037296"

/**
 * Signs a well-formed kind-30063 release event with a throwaway secp256k1
 * key, in place of a shared "LocalSigner" helper (the module has none yet).
 * Callers override just the field(s) under test.
 */
private fun signRelease(
    secretKey: ByteArray,
    kind: Int = ReleaseTrust.RELEASE_KIND,
    channel: String = CHANNEL,
    version: String = "0.1.0",
    versionCode: String = "5",
    sha256: String = SHA256,
    size: String = "12345",
    cert: String = CERT,
    urls: List<String> = listOf("https://blossom.primal.net/$SHA256.apk"),
    notes: String = "First dogfood build",
    createdAt: Long = 1_757_000_000L,
): NostrEvent {
    val tags = buildList {
        add(listOf("d", channel))
        add(listOf("version", version))
        add(listOf("version_code", versionCode))
        add(listOf("x", sha256))
        add(listOf("size", size))
        add(listOf("cert", cert))
        urls.forEach { add(listOf("url", it)) }
    }
    return Events.sign(secretKey, kind, createdAt, tags, notes)
}

class ReleaseEventTest {

    private val releaseSecretKey = Entropy.bytes(32)
    private val releasePubkeyHex = Schnorr.publicKeyHex(releaseSecretKey)

    @Test
    fun `parses a valid release event`() {
        val event = signRelease(releaseSecretKey)
        val release = ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex)

        assertNotNull(release)
        assertEquals("0.1.0", release.version)
        assertEquals(5, release.versionCode)
        assertEquals(SHA256, release.sha256)
        assertEquals(12345L, release.size)
        assertEquals(CERT, release.cert)
        assertEquals(listOf("https://blossom.primal.net/$SHA256.apk"), release.urls)
        assertEquals("First dogfood build", release.notes)
        assertEquals(1_757_000_000L, release.createdAt)
    }

    @Test
    fun `rejects the wrong kind`() {
        val event = signRelease(releaseSecretKey, kind = 1)
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects the wrong channel`() {
        val event = signRelease(releaseSecretKey, channel = "some-other-app-apk")
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects an untrusted pubkey`() {
        val otherKey = Entropy.bytes(32)
        val event = signRelease(otherKey) // valid in every other way, signed by a different key
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a tampered signature`() {
        val event = signRelease(releaseSecretKey)
        val flippedChar = if (event.sig[0] == '0') '1' else '0'
        val tampered = event.copy(sig = flippedChar + event.sig.substring(1))
        assertNull(ReleaseEvent.parse(tampered, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a tampered event id`() {
        val event = signRelease(releaseSecretKey)
        val flippedChar = if (event.id[0] == '0') '1' else '0'
        val tampered = event.copy(id = flippedChar + event.id.substring(1))
        assertNull(ReleaseEvent.parse(tampered, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a non-canonical url`() {
        val event = signRelease(
            releaseSecretKey,
            urls = listOf("https://media.primal.net/uploads2/a/1e/$SHA256"),
        )
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a non-https url`() {
        val event = signRelease(releaseSecretKey, urls = listOf("http://blossom.primal.net/$SHA256.apk"))
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a url with a query string`() {
        val event = signRelease(releaseSecretKey, urls = listOf("https://blossom.primal.net/$SHA256.apk?x=1"))
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects an uppercase sha256 tag`() {
        val event = signRelease(releaseSecretKey, sha256 = SHA256.uppercase())
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a non-decimal version_code`() {
        val event = signRelease(releaseSecretKey, versionCode = "5.0")
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a zero size`() {
        val event = signRelease(releaseSecretKey, size = "0")
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects a short cert hash`() {
        val event = signRelease(releaseSecretKey, cert = "abcd")
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `rejects no urls at all`() {
        val event = signRelease(releaseSecretKey, urls = emptyList())
        assertNull(ReleaseEvent.parse(event, CHANNEL, releasePubkeyHex))
    }

    @Test
    fun `pickLatest chooses the highest version code`() {
        val low = ReleaseEvent.parse(signRelease(releaseSecretKey, versionCode = "3"), CHANNEL, releasePubkeyHex)
        val high = ReleaseEvent.parse(signRelease(releaseSecretKey, versionCode = "9"), CHANNEL, releasePubkeyHex)
        val mid = ReleaseEvent.parse(signRelease(releaseSecretKey, versionCode = "5"), CHANNEL, releasePubkeyHex)
        assertNotNull(low)
        assertNotNull(high)
        assertNotNull(mid)

        val picked = ReleaseEvent.pickLatest(listOf(low, high, mid))
        assertEquals(9, picked?.versionCode)
    }

    @Test
    fun `pickLatest returns null for an empty list`() {
        assertNull(ReleaseEvent.pickLatest(emptyList()))
    }
}
