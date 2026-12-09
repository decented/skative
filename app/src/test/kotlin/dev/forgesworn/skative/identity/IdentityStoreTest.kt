package dev.forgesworn.skative.identity

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdentityStoreTest {

    private fun store(
        values: MutableMap<String, String> = mutableMapOf(),
        vault: KeyVault = FakeKeyVault(),
    ): Pair<IdentityStore, FakeKeyValueStore> {
        val kv = FakeKeyValueStore(values)
        return IdentityStore(kv, vault) to kv
    }

    /** A vault that counts every unwrap, so a test can prove a blob was never opened. */
    private class CountingVault : KeyVault {
        private val real = FakeKeyVault()
        var unwraps = 0
        override fun wrap(plaintext: ByteArray): ByteArray = real.wrap(plaintext)
        override fun unwrap(blob: ByteArray): ByteArray {
            unwraps++
            return real.unwrap(blob)
        }
    }

    @Test
    fun `a fresh store is logged out and mints no identity key`() {
        val vault = FakeKeyVault()
        val (identity, kv) = store(vault = vault)

        assertNull(identity.loggedInPubkey())
        assertNull(identity.signetConnection.value)
        assertEquals(0, vault.wrapCount, "nothing may be minted just by starting up")
        assertTrue(kv.values.isEmpty(), "found ${kv.values.keys}")
    }

    @Test
    fun `first start deletes an old identity key without opening it`() {
        val vault = CountingVault()
        val (_, kv) = store(
            values = mutableMapOf(
                IdentityStore.KEY_RETIRED_SECRET to "b2xkIGtleQ==",
                IdentityStore.KEY_RETIRED_SECRET_BACKUP to "b2xkZXIga2V5",
                "identity.mode" to "LOCAL",
                "identity.name" to "Rider",
            ),
            vault = vault,
        )

        assertFalse(IdentityStore.KEY_RETIRED_SECRET in kv.values)
        assertFalse(IdentityStore.KEY_RETIRED_SECRET_BACKUP in kv.values)
        assertFalse("identity.mode" in kv.values)
        assertEquals(0, vault.unwraps, "the old key is deleted unread")
        assertEquals("Rider", kv.values["identity.name"], "only the retired key goes")
    }

    @Test
    fun `an old NIP-55 choice without a pairing does not read as a login`() {
        val (identity, kv) = store(
            values = mutableMapOf("identity.mode" to "NIP55", "identity.remotePubkey" to "ee".repeat(32)),
        )

        assertNull(identity.loggedInPubkey())
        assertFalse("identity.remotePubkey" in kv.values)
    }

    @Test
    fun `an old NIP-55 choice beside a leftover Signet pairing boots logged out`() {
        val (identity, kv) = store(
            values = mutableMapOf(
                "identity.mode" to "NIP55",
                "identity.bunker" to "bunker://${"ab".repeat(32)}?relay=wss://r",
                "identity.remotePubkey" to "ee".repeat(32),
                "identity.signetEndpoint" to "ab".repeat(32),
            ),
        )

        assertNull(identity.loggedInPubkey())
        assertNull(identity.signetConnection.value)
        assertTrue(kv.values.keys.none { it.startsWith("identity.") && it != "identity.transport" }, "found ${kv.values.keys}")
    }

    @Test
    fun `an old Signet login is still the login`() {
        val remote = "ee".repeat(32)
        val (identity, _) = store(
            values = mutableMapOf(
                "identity.mode" to "SIGNET",
                "identity.bunker" to "bunker://${"ab".repeat(32)}?relay=wss://r",
                "identity.remotePubkey" to remote,
            ),
        )

        assertEquals(remote, identity.loggedInPubkey())
    }

    @Test
    fun `the pairing is the login, survives a restart and forgetting it logs out`() {
        val kv = FakeKeyValueStore()
        val first = IdentityStore(kv, FakeKeyVault())
        first.rememberSignet(bunkerUri = "bunker://abc?relay=wss://r", remotePubkey = "ff".repeat(32))

        val second = IdentityStore(kv, FakeKeyVault())
        assertEquals("ff".repeat(32), second.loggedInPubkey())
        assertEquals("bunker://abc?relay=wss://r", second.signetConnection.value?.bunkerUri)

        second.forgetSignet()
        assertNull(second.loggedInPubkey())
        assertNull(IdentityStore(kv, FakeKeyVault()).signetConnection.value)
    }

    @Test
    fun `the transport key persists and is the only key kept`() {
        val (identity, kv) = store()
        val transport = identity.transportSigner().pubkeyHex

        assertEquals(transport, IdentityStore(kv, FakeKeyVault()).transportSigner().pubkeyHex)
        assertEquals(setOf("identity.transport"), kv.values.keys)
    }

    @Test
    fun `a different login never inherits the previous profile`() {
        val (identity, _) = store()
        identity.rememberSignet("bunker://first?relay=wss://r", "aa".repeat(32))
        identity.setProfile("First rider", "first@example.com")

        identity.rememberSignet("bunker://second?relay=wss://r", "bb".repeat(32))

        assertNull(identity.profile.value.displayName)
        assertNull(identity.profile.value.nip05)
    }

    @Test
    fun `a new pairing after logout looks up its name again`() {
        val (identity, _) = store()
        identity.rememberSignet("bunker://first?relay=wss://r", "aa".repeat(32))
        identity.setProfile("First rider", null)
        identity.forgetSignet()
        assertEquals("First rider", identity.profile.value.displayName)

        identity.rememberSignet("bunker://first?relay=wss://r", "aa".repeat(32))

        assertNull(identity.profile.value.displayName)
    }

    @Test
    fun `remembering the same active login preserves its confirmed handle`() {
        val (identity, _) = store()
        identity.rememberSignet("bunker://first?relay=wss://r", "aa".repeat(32))
        identity.setProfile("First rider", null)

        identity.rememberSignet("bunker://first?relay=wss://other", "aa".repeat(32))

        assertEquals("First rider", identity.profile.value.displayName)
    }

    @Test
    fun `profile round trips`() {
        val (identity, kv) = store()
        assertNull(identity.profile.value.displayName)
        identity.setProfile(displayName = "Rider", nip05 = "rider@example.com")
        assertEquals("Rider", identity.profile.value.displayName)
        assertEquals("rider@example.com", identity.profile.value.nip05)

        val reloaded = IdentityStore(kv, FakeKeyVault())
        assertEquals("Rider", reloaded.profile.value.displayName)
        assertEquals("rider@example.com", reloaded.profile.value.nip05)
    }

    @Test
    fun `blank profile fields are stored as absent`() {
        val (identity, _) = store()
        identity.setProfile(displayName = "  ", nip05 = "")
        assertNull(identity.profile.value.displayName)
        assertNull(identity.profile.value.nip05)
    }

    @Test
    fun `kind 0 profile content carries the name and nip05`() {
        val (identity, _) = store()
        identity.setProfile(displayName = "Rider", nip05 = "rider@example.com")
        val unsigned = identity.profileEvent()
        assertEquals(0, unsigned.kind)
        assertTrue(unsigned.content.contains("\"name\":\"Rider\""))
        assertTrue(unsigned.content.contains("\"nip05\":\"rider@example.com\""))
    }

    @Test
    fun `locally saved profile edits survive reopening until they are queued for their owner`() {
        val (identity, kv) = store()
        val owner = "a".repeat(64)
        identity.rememberSignet("bunker://test", owner)
        identity.setProfile("Before", null)
        identity.saveProfileEdits("After", "")
        val reopened = IdentityStore(kv, FakeKeyVault())
        val patch = reopened.pendingProfileChanges.value
        assertEquals(setOf("name", "display_name"), patch.keys)
        reopened.profileEditsQueued("b".repeat(64), patch)
        assertEquals(patch, reopened.pendingProfileChanges.value)
        reopened.profileEditsQueued(owner, patch)
        assertTrue(IdentityStore(kv, FakeKeyVault()).pendingProfileChanges.value.isEmpty())
    }

    @Test
    fun `queue completion preserves a newer draft and account changes discard unsent local edits`() {
        val (identity, _) = store()
        val owner = "a".repeat(64)
        identity.rememberSignet("bunker://test", owner)
        identity.saveProfileEdits("First", "")
        val queued = identity.pendingProfileChanges.value
        identity.saveProfileEdits("Second", "")
        val newer = identity.pendingProfileChanges.value
        identity.profileEditsQueued(owner, queued)
        assertEquals(newer, identity.pendingProfileChanges.value)
        identity.rememberSignet("bunker://other", "b".repeat(64))
        assertTrue(identity.pendingProfileChanges.value.isEmpty())
    }

    @Test
    fun `a stale screen cannot save an edit for the next login`() {
        val (identity, _) = store()
        val first = "a".repeat(64)
        identity.rememberSignet("bunker://first", first)
        identity.rememberSignet("bunker://next", "b".repeat(64))
        identity.setProfile("New rider", null)
        assertFailsWith<NotLoggedIn> { identity.saveProfileEdits("Old draft", "", expectedOwner = first) }
        assertFailsWith<NotLoggedIn> { identity.setProfile("Old draft", null, expectedOwner = first) }
        assertEquals("New rider", identity.profile.value.displayName)
        assertTrue(identity.pendingProfileChanges.value.isEmpty())
    }

    @Test
    fun `a persona name from Sign in with Signet survives a restart and goes on logout`() {
        val (identity, kv) = store()
        val persona = "a".repeat(64)
        identity.rememberSignet("bunker://${"b".repeat(64)}?relay=wss://relay.test", persona, personaName = "TestKid")
        assertEquals("TestKid", identity.signetConnection.value?.personaName)

        // A new store over the same values is the app starting again.
        val restarted = IdentityStore(kv, FakeKeyVault())
        assertEquals("TestKid", restarted.signetConnection.value?.personaName)

        restarted.forgetSignet()
        assertNull(restarted.signetConnection.value)
        assertTrue(kv.values.values.none { it == "TestKid" }, "logging out must not leave the name stored")
    }

    @Test
    fun `a later pairing that carries no name replaces the stored one`() {
        val (identity, _) = store()
        val persona = "a".repeat(64)
        val bunker = "bunker://${"b".repeat(64)}?relay=wss://relay.test"
        identity.rememberSignet(bunker, persona, personaName = "TestKid")
        identity.rememberSignet(bunker, persona)
        assertNull(identity.signetConnection.value?.personaName)
        identity.rememberSignet(bunker, persona, personaName = "Second")
        assertEquals("Second", identity.signetConnection.value?.personaName)
    }

    @Test
    fun `a remembered bunker link keeps its relays but not its spent connect secret`() {
        val endpoint = "ab".repeat(32)
        val identity = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        identity.rememberSignet("bunker://$endpoint?relay=wss%3A%2F%2Fr.test&secret=one-time", "cd".repeat(32))

        val stored = identity.signetConnection.value?.bunkerUri.orEmpty()
        assertFalse(stored.contains("secret"), stored)
        assertEquals(listOf("wss://r.test"), dev.forgesworn.skative.protocol.Nip46.parseBunkerUri(stored)?.relays)
    }
}
