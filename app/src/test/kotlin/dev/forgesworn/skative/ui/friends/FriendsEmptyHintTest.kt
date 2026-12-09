package dev.forgesworn.skative.ui.friends

import dev.forgesworn.skative.contacts.ContactsDirectoryState
import dev.forgesworn.skative.contacts.contactsConnected
import dev.forgesworn.skative.contacts.directory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FriendsEmptyHintTest {
    @Test fun `before contacts are connected the hint says to connect`() {
        assertEquals("Connect your contacts above, then use the code buttons.", friendsEmptyHint(false))
    }

    @Test fun `once connected the hint no longer says to connect`() {
        assertEquals("No friends yet. Use Show my code or Scan a friend.", friendsEmptyHint(true))
    }

    @Test fun `the hint follows the directory state`() {
        assertEquals(friendsEmptyHint(false), friendsEmptyHint(contactsConnected(ContactsDirectoryState())))
        assertTrue(contactsConnected(directory()))
        assertEquals(friendsEmptyHint(true), friendsEmptyHint(contactsConnected(directory())))
        assertFalse(contactsConnected(directory().copy(pairingCode = "123456")))
        assertEquals(friendsEmptyHint(false), friendsEmptyHint(contactsConnected(directory().copy(pairingCode = "123456"))))
    }
}

class ContactsPanelNoteTest {
    @Test fun `the connect dialog tells a child's phone a guardian approves`() {
        assertEquals("On a child's phone, a guardian approves this from their own My Signet.", CHILD_PHONE_CONTACTS_NOTE)
    }
}
