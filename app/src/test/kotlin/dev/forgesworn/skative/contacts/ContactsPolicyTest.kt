package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.*
import dev.forgesworn.skative.identity.FakeKeyValueStore
import dev.forgesworn.skative.identity.FakeKeyVault
import java.net.URI
import java.net.URLDecoder
import kotlin.test.*

internal val OWNER = "a".repeat(64)
internal val KIN = "b".repeat(64)
internal val KITH = "c".repeat(64)
internal val BLOCKED = "d".repeat(64)
internal val GRANT = "e".repeat(32)
internal val CAPS = SignetContactsRepository.REQUESTED
internal fun pairing() = PairingV2(GRANT, "f".repeat(64), projectionTag(GRANT), proposalTag(GRANT, OWNER), "wss://relay.example/", CAPS, 604800, 100)
internal fun contact(id: String, key: String, tier: ProjectedTier, blocked: Boolean = false) = ProjectedContact(
    contactId = id.repeat(32), effectiveTier = tier, tierSource = ProjectedTierSource.DIRECT,
    blocked = blocked, identities = listOf(ProjectedIdentity(key)), displayName = "Private label " + id,
)
internal fun projection() = ContactProjectionV2(GRANT, CAPS, ProjectionFrontier(4, 4, 100, "3".repeat(32)), 100, 21600,
    listOf(contact("4", KIN, ProjectedTier.KIN), contact("5", KITH, ProjectedTier.KITH),
        contact("6", BLOCKED, ProjectedTier.KIN, true), contact("7", "9".repeat(64), ProjectedTier.KEN)))
internal fun directory() = ContactsDirectoryState(owner = OWNER, pairing = pairing(), contacts = applyProjection(emptyContactsState(), projection(), 101))

class ContactsPolicyTest {
    @Test fun `local override and Signet label stay separate and blank override restores the Signet name`() {
        val labeled = contactsAsFriends(directory().copy(localLabels = mapOf(KIN to "My mate")), OWNER).first { it.pubkey == KIN }
        assertEquals("My mate", labeled.localName)
        assertEquals("Private label 4", labeled.signetName)
        assertEquals("My mate", labeled.displayName)
        assertFalse(labeled.wireName.contains("My mate"))
        assertFalse(labeled.wireName.contains("Private label"))
        val cleared = contactsAsFriends(directory().copy(localLabels = mapOf(KIN to "  ")), OWNER).first { it.pubkey == KIN }
        assertNull(cleared.localName)
        assertEquals("Private label 4", cleared.displayName)
    }
    @Test fun `only Kin and Kith become friends and Signet labels stay off the wire`() {
        val friends = contactsAsFriends(directory(), OWNER)
        assertEquals(setOf(KIN, KITH), friends.map { it.pubkey }.toSet())
        assertEquals(setOf("kin", "kith"), friends.map { it.tier }.toSet())
        assertTrue(friends.all { it.name == null && it.sharedSecret == null })
        assertTrue(friends.all { it.displayName.startsWith("Private label") && !it.wireName.contains("Private label") })
    }
    @Test fun `private sharing is Kin only and waits on stale revoked or unreadable authorization`() {
        assertEquals(listOf(KIN), privateClipRecipients(directory(), OWNER, 101))
        assertFailsWith<dev.forgesworn.skative.social.NoNetworkYet> { privateClipRecipients(directory(), OWNER, 21601) }
        assertFailsWith<dev.forgesworn.skative.social.NoNetworkYet> { privateClipRecipients(directory().copy(blocksAvailable = false), OWNER, 101) }
        assertFailsWith<dev.forgesworn.skative.social.NoNetworkYet> { privateClipRecipients(directory(), KIN, 101) }
    }
    @Test fun `a duplicate identity in Kin and Kith never upgrades to a private recipient`() {
        val state = directory()
        val p = state.contacts.projection!!
        val ambiguous = p.copy(contacts = p.contacts + contact("8", KIN, ProjectedTier.KITH))
        assertTrue(privateClipRecipients(state.copy(contacts = state.contacts.copy(projection = ambiguous)), OWNER, 101).isEmpty())
        val lower = p.copy(contacts = p.contacts + contact("8", KIN, ProjectedTier.KEN))
        assertTrue(privateClipRecipients(state.copy(contacts = state.contacts.copy(projection = lower)), OWNER, 101).isEmpty())
    }
    @Test fun `other accounts and missing tier consent never yield recipients`() {
        assertTrue(contactsAsFriends(directory(), KIN).isEmpty())
        assertTrue(contactsAsFriends(directory(), null).isEmpty())
        val state = directory()
        val withoutTier = state.contacts.projection!!.copy(scopes = listOf(Capability.READ_DIRECTORY))
        assertTrue(contactsAsFriends(state.copy(contacts = state.contacts.copy(projection = withoutTier)), OWNER).isEmpty())
    }
    @Test fun `revocation hides contacts but keeps saved blocks through encrypted restoration`() {
        val state = directory()
        val revoked = applyProjection(state.contacts, projection().copy(revoked = true, contacts = emptyList()), 102)
        val cache = ContactsCache(FakeKeyValueStore(), FakeKeyVault())
        cache.write(OWNER, "snapshot", revoked.toJson().stringify())
        val restored = cache.restore(OWNER, pairing())
        assertTrue(restored.revoked)
        assertEquals(listOf(BLOCKED), restored.blockedPubkeys)
        assertTrue(contactsAsFriends(state.copy(contacts = restored), OWNER).isEmpty())
    }
    @Test fun `expired projection retains the deny list and rejects a stale unblock after restart`() {
        val restored = parseCachedState(directory().contacts.toJson().stringify(), pairing())
        assertEquals(listOf(BLOCKED), restored.blockedPubkeys)
        val stale = projection().copy(frontier = projection().frontier.copy(publishedAt = 99), contacts = emptyList())
        assertSame(restored, applyProjection(restored, stale, 999999))
    }
    @Test fun `cache is encrypted and scoped to the account`() {
        val kv = FakeKeyValueStore(); val vault = FakeKeyVault(); val cache = ContactsCache(kv, vault)
        cache.write(OWNER, "label", "Only on my phone")
        assertEquals("Only on my phone", cache.read(OWNER, "label"))
        assertNull(cache.read(KIN, "label"))
        assertFalse(kv.values.values.any { it.contains("Only on my phone") })
        assertEquals(1, vault.wrapCount)
    }
    @Test fun `corrupted projection, widened scope, foreign grant and malformed blocks fail closed`() {
        val json = directory().contacts.toJson().stringify()
        assertFails { parseCachedState(json.replace("\"v\":2", "\"v\":99"), pairing()) }
        assertFails { parseCachedState(json, pairing().copy(grantId = "0".repeat(32))) }
        assertFails { parseCachedState(json, pairing().copy(grantedCapabilities = listOf(Capability.READ_DIRECTORY))) }
        assertFails { parseCachedState(json.replace(BLOCKED, "invalid"), pairing()) }
    }
    @Test fun `partial or narrowed snapshots never forget a saved block`() {
        val before = directory().contacts
        val partial = applyProjection(before, projection().copy(contacts = emptyList(), truncated = true,
            frontier = projection().frontier.copy(publishedAt = 102)), 103)
        assertEquals(listOf(BLOCKED), preserveBlockFloor(before, partial).blockedPubkeys)
        assertFalse(hasCompleteBlocks(partial))
        val narrow = partial.copy(projection = partial.projection!!.copy(truncated = false, scopes = listOf(Capability.READ_DIRECTORY)))
        assertEquals(listOf(BLOCKED), preserveBlockFloor(before, narrow).blockedPubkeys)
        assertFalse(hasCompleteBlocks(narrow))
        val complete = partial.copy(projection = partial.projection!!.copy(truncated = false))
        assertTrue(preserveBlockFloor(before, complete).blockedPubkeys.isEmpty())
    }
    @Test fun `invite capability goes in the fragment and round trips with expiry enforced`() {
        val invite = ContactInvite(recipient = KIN, secret = "8".repeat(64), relays = listOf("wss://relay.example/"), expiresAt = 200)
        val link = contactInviteLink(invite)
        assertNull(URI(link).rawQuery)
        assertEquals(invite, parseInviteText(link, 100))
        assertEquals(invite, parseInviteText(encodeContactInvite(invite), 100))
        assertNull(parseInviteText(link, 200))
        val fragment = URI(link).rawFragment
        assertNull(parseInviteText(link + "&" + fragment, 100))
        assertNull(parseInviteText("https://mysignet.app/?" + fragment, 100))
        assertNull(parseInviteText("x".repeat(8193), 100))
        assertNull(parseInviteText("{\"pubkey\":\"$KIN\",\"name\":\"Old code\"}", 100))
    }
}
