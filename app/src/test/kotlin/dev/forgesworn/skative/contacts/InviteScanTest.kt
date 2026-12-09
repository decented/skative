package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.ContactInvite
import kotlin.test.Test
import kotlin.test.assertEquals

class InviteScanTest {
    private val invite = ContactInvite(recipient = KIN, secret = "8".repeat(64), relays = listOf("wss://relay.example/"), expiresAt = 200)
    private val link = contactInviteLink(invite)

    @Test fun `a usable invite with contacts connected is forwarded whole`() {
        assertEquals(InviteScan.Forward(invite), scanInvite(link, 100, OWNER, directory()))
    }

    @Test fun `without contacts connected the rider is told and the invite is refused`() {
        val refused = InviteScan.Refuse(CONTACTS_NOT_CONNECTED)
        assertEquals("Connect My Signet contacts first.", CONTACTS_NOT_CONNECTED)
        assertEquals(refused, scanInvite(link, 100, OWNER, ContactsDirectoryState(owner = OWNER)))
        assertEquals(refused, scanInvite(link, 100, OWNER, directory().copy(pairingCode = "123456")), "still waiting for the code")
        val revoked = directory().let { it.copy(contacts = it.contacts.copy(revoked = true)) }
        assertEquals(refused, scanInvite(link, 100, OWNER, revoked))
    }

    @Test fun `a broken or expired invite and the rider's own invite keep their messages`() {
        assertEquals(InviteScan.Refuse(INVITE_UNUSABLE), scanInvite("{\"nope\":1}", 100, OWNER, directory()))
        assertEquals(InviteScan.Refuse(INVITE_UNUSABLE), scanInvite(link, 200, OWNER, directory()))
        assertEquals(InviteScan.Refuse(INVITE_OWN), scanInvite(link, 100, KIN, directory()))
    }

    @Test fun `a profile code is called a profile code, not a broken invite`() {
        val npub = dev.forgesworn.skative.protocol.Nip19.encodeNpub(KIN)
        val message = "That's a profile code, not a friend invite. Ask them for their friend code."
        assertEquals(message, PROFILE_CODE_NOT_INVITE)
        for (text in listOf(npub, "  $npub\n", "nostr:$npub", npub.uppercase(), "https://mysignet.app/$npub", KIN)) {
            assertEquals(InviteScan.Refuse(message), scanInvite(text, 100, OWNER, directory()), text)
        }
        // Not connected makes no difference to what was scanned.
        assertEquals(InviteScan.Refuse(message), scanInvite(npub, 100, OWNER, ContactsDirectoryState(owner = OWNER)))
    }

    @Test fun `text that is neither an invite nor a profile code keeps the broken-invite message`() {
        for (text in listOf("", "hello", "npub1", "https://mysignet.app/", "{\"pubkey\":\"$KIN\",\"name\":\"Old code\"}")) {
            assertEquals(InviteScan.Refuse(INVITE_UNUSABLE), scanInvite(text, 100, OWNER, directory()), text)
        }
    }
}
