package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.UnsignedNostrEvent
import dev.forgesworn.skative.identity.*
import dev.forgesworn.skative.protocol.*
import kotlinx.coroutines.test.runTest
import kotlin.test.*

class ContactsSignerTest {
    private fun provider() = SignerProvider(IdentityStore(FakeKeyValueStore(), FakeKeyVault()))
    @Test fun `all SDK operations use the attached Signet session`() = runTest {
        val signers = provider(); val remote = KeyGen.randomSigner()
        signers.useSignet(remote, "bunker://x?relay=wss://relay.example")
        val sdk = Nip46ContactsSigner(signers, remote.pubkeyHex)
        val template = UnsignedNostrEvent(30078, remote.pubkeyHex, 100, listOf(listOf("d", "contacts")), "encrypted")
        val signed = sdk.signEvent(template)
        assertTrue(Events.verify(signed.toSkative()))
        val encrypted = sdk.nip44Encrypt(remote.pubkeyHex, "a private request")
        assertEquals("a private request", sdk.nip44Decrypt(remote.pubkeyHex, encrypted))
    }
    @Test fun `remembered login cannot use contacts crypto while Signet is unavailable`() = runTest {
        val store = IdentityStore(FakeKeyValueStore(), FakeKeyVault())
        store.rememberSignet("bunker://x?relay=wss://relay.example", OWNER)
        val sdk = Nip46ContactsSigner(SignerProvider(store), OWNER)
        assertFailsWith<SignetNotConnected> { sdk.nip44Decrypt(KIN, "anything") }
    }
    @Test fun `a signer pinned to a previous login refuses both reading and writing`() = runTest {
        val signers = provider(); val first = KeyGen.randomSigner()
        signers.useSignet(first, "bunker://x?relay=wss://relay.example")
        val old = Nip46ContactsSigner(signers, first.pubkeyHex)
        signers.useSignet(KeyGen.randomSigner(), "bunker://y?relay=wss://relay.example")
        assertFailsWith<NotLoggedIn> { old.nip44Decrypt(KIN, "anything") }
        assertFailsWith<NotLoggedIn> { old.nip44Encrypt(KIN, "anything") }
    }
    @Test fun `a response arriving after logout is discarded`() = runTest {
        val signers = provider(); val remote = KeyGen.randomSigner()
        val changesLogin = object : Signer by remote {
            override suspend fun nip44Decrypt(peerPubkey: String, ciphertext: String): String {
                signers.disconnect()
                return "private contacts"
            }
        }
        signers.useSignet(changesLogin, "bunker://x?relay=wss://relay.example")
        assertFailsWith<NotLoggedIn> { Nip46ContactsSigner(signers, remote.pubkeyHex).nip44Decrypt(KIN, "anything") }
    }
    @Test fun `signed responses must preserve the entire requested template`() = runTest {
        val signers = provider(); val remote = KeyGen.randomSigner()
        val wrong = object : Signer by remote {
            override suspend fun sign(unsigned: UnsignedEvent) = remote.sign(unsigned.copy(content = "substituted"))
        }
        signers.useSignet(wrong, "bunker://x?relay=wss://relay.example")
        val sdk = Nip46ContactsSigner(signers, remote.pubkeyHex)
        assertFailsWith<IllegalStateException> { sdk.signEvent(UnsignedNostrEvent(30078, remote.pubkeyHex, 100, emptyList(), "original")) }
        assertFailsWith<IllegalArgumentException> { sdk.signEvent(UnsignedNostrEvent(30078, KIN, 100, emptyList(), "original")) }
    }
}
