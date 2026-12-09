package dev.forgesworn.skative.net

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Deleting the last relay used to put the three defaults straight back
 * (review round 6, P2): an empty list was stored by removing the datastore
 * key, and [NetworkSettings.relays] reads a missing key as "never
 * configured" and hands back [RelayPool.DEFAULT_RELAYS] -- indistinguishable
 * from a rider who has never touched the screen. A rider who deliberately
 * removed every relay, one at a time, watched the defaults reconnect behind
 * their back.
 *
 * [NetworkSettings.setRelays] now stores an explicit empty marker instead of
 * clearing the key, so "no relays" is a state [NetworkSettings.relays] can
 * hold; "absent means defaults" only ever applies before the rider has set
 * anything at all -- that half is [relaysFrom], tested directly in
 * [RelaysFromTest] because a real `preferencesDataStore` is a singleton for
 * the life of the process and cannot honestly answer "what does an
 * untouched store read as" once anything else in the same JVM fork has
 * written to it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class)
class NetworkSettingsTest {

    private val context get() = ApplicationProvider.getApplicationContext<Application>()

    @Test
    fun `emptying the last relay does not bring the defaults back`() = runTest {
        val settings = NetworkSettings(context)

        settings.setRelays(listOf("wss://relay.trotters.cc"))
        assertEquals(listOf("wss://relay.trotters.cc"), settings.relays.first())

        settings.setRelays(emptyList())

        val after = settings.relays.first()
        assertTrue(after.isEmpty(), "an explicit empty list must stay empty, not fall back to $after")
    }

    @Test
    fun `removing relays one at a time still ends up empty`() = runTest {
        val settings = NetworkSettings(context)
        val a = "wss://relay.trotters.cc"
        val b = "wss://relay.damus.io"

        settings.setRelays(listOf(a, b))
        settings.setRelays(listOf(a, b) - b)
        settings.setRelays(listOf(a) - a)

        assertTrue(settings.relays.first().isEmpty())
    }

    @Test
    fun `a plain http Blossom server on the internet is refused and the setting kept`() = runTest {
        val settings = NetworkSettings(context)
        try {
            assertTrue(settings.setBlossomServer("https://blossom.example"))

            assertEquals(false, settings.setBlossomServer("http://blossom.example"))

            assertEquals("https://blossom.example", settings.blossomServer.first())
            assertTrue(settings.setBlossomServer("http://192.168.1.20:3000/"))
            assertEquals("http://192.168.1.20:3000", settings.blossomServer.first())
        } finally {
            // The datastore is one per process: later tests in this fork read the server too.
            settings.setBlossomServer("")
        }
    }
}

/** [relaysFrom] on its own: the part of the fix a shared datastore cannot verify honestly. */
class RelaysFromTest {

    @Test
    fun `an untouched store reads as the defaults`() {
        assertEquals(RelayPool.DEFAULT_RELAYS, relaysFrom(null))
    }

    @Test
    fun `the empty marker reads as no relays, not the defaults`() {
        assertEquals(emptyList(), relaysFrom(setOf("skative:no-relays")))
    }

    @Test
    fun `a stored set of real relays comes back sorted`() {
        assertEquals(
            listOf("wss://a.example", "wss://b.example"),
            relaysFrom(setOf("wss://b.example", "wss://a.example")),
        )
    }
}

/** Review 0.5.2: https, or plain http only on this phone or the rider's own network. */
class BlossomServerProblemTest {

    @Test
    fun `https anywhere is fine`() {
        assertNull(blossomServerProblem("https://nostr.download"))
        assertNull(blossomServerProblem("https://203.0.113.5:8443"))
    }

    @Test
    fun `plain http is allowed on loopback, private LAN addresses and local names`() {
        listOf(
            "http://localhost:3000", "http://127.0.0.1", "http://127.9.8.7:80", "http://[::1]:3000",
            "http://10.0.0.2", "http://172.16.0.1", "http://172.31.255.254", "http://192.168.1.20:3000",
            "http://blossom.local", "http://Blossom.Local:8080",
        ).forEach { assertNull(blossomServerProblem(it), it) }
    }

    @Test
    fun `plain http beyond the rider's network is refused with a reason`() {
        listOf(
            "http://blossom.example", "http://172.32.0.1", "http://172.15.0.1", "http://192.169.0.1",
            "http://8.8.8.8", "http://11.0.0.1", "http://localhost.example.com", "http://10.0.0.1.example.com",
        ).forEach { url ->
            assertTrue(blossomServerProblem(url)?.contains("https://") == true, url)
        }
    }

    @Test
    fun `something that is not a server address is refused`() {
        listOf("blossom.example", "ftp://blossom.example", "https://", "wss://relay.example").forEach {
            assertNotNull(blossomServerProblem(it), it)
        }
    }

    @Test
    fun `an upload to a plain http server on the internet is refused before anything is sent`() {
        val file = java.io.File.createTempFile("blossom", ".bin").apply { writeBytes(ByteArray(16)); deleteOnExit() }
        val signer = dev.forgesworn.skative.protocol.KeyGen.randomSigner()
        val refused = runCatching {
            kotlinx.coroutines.runBlocking { BlossomClient().upload(file, "video/mp4", signer, "http://blossom.example") }
        }.exceptionOrNull()
        assertTrue(refused is java.io.IOException && refused.message.orEmpty().contains("https://"), "$refused")
    }
}
