package dev.forgesworn.skative.contacts

import dev.forgesworn.signet.contacts.wire.Capability
import dev.forgesworn.signet.contacts.wire.ContactsState
import dev.forgesworn.signet.contacts.wire.PairingV2
import dev.forgesworn.signet.contacts.wire.ProjectedTier
import dev.forgesworn.signet.contacts.wire.emptyContactsState
import dev.forgesworn.signet.contacts.wire.visibleContacts
import dev.forgesworn.skative.social.Friend
import dev.forgesworn.skative.social.FriendSource
import kotlinx.coroutines.flow.StateFlow

data class ContactsDirectoryState(
    val owner: String? = null,
    val pairing: PairingV2? = null,
    val contacts: ContactsState = emptyContactsState(),
    val busy: Boolean = false,
    val blocksAvailable: Boolean = true,
    val localLabels: Map<String, String> = emptyMap(),
    val pairingLink: String? = null,
    val pairingCode: String? = null,
    val inviteLink: String? = null,
    val error: String? = null,
    val message: String? = null,
)

interface ContactsDirectory {
    val state: StateFlow<ContactsDirectoryState>
    suspend fun refreshForSharing(): ContactsDirectoryState
    fun current(): ContactsDirectoryState
    fun renameLocal(pubkey: String, label: String)
}

internal fun contactsAsFriends(state: ContactsDirectoryState, owner: String?): List<Friend> {
    if (owner == null || state.owner != owner || !state.blocksAvailable) return emptyList()
    val projection = state.contacts.projection ?: return emptyList()
    if (Capability.READ_DIRECTORY !in projection.scopes || Capability.READ_TIER !in projection.scopes) return emptyList()
    val blocked = state.contacts.blockedPubkeys.toSet()
    return visibleContacts(state.contacts)
        .filter { it.effectiveTier == ProjectedTier.KIN || it.effectiveTier == ProjectedTier.KITH }
        .flatMap { contact ->
            contact.identities.orEmpty().mapNotNull { identity ->
                if (identity.pubkey == owner || identity.pubkey in blocked) null
                else Friend(
                    pubkey = identity.pubkey, name = null, addedAt = state.contacts.receivedAt * 1000,
                    source = FriendSource.SIGNET,
                    // A Signet label is the owner's private label, never a public wire name.
                    localName = state.localLabels[identity.pubkey]?.takeIf { it.isNotBlank() },
                    signetName = contact.displayName,
                    tier = contact.effectiveTier?.wire,
                )
            }
        }.groupBy { it.pubkey }.values.map { identities ->
            // An ambiguous duplicate never upgrades the sharing permission.
            identities.firstOrNull { it.tier == "kith" } ?: identities.first()
        }.sortedBy { it.displayName.lowercase() }
}

/** Display may use stale contacts; sending private clips may not. */
internal fun privateClipRecipients(state: ContactsDirectoryState, owner: String?, nowSec: Long): List<String> {
    if (owner == null || state.owner != owner || !state.blocksAvailable ||
        !dev.forgesworn.signet.contacts.wire.isFresh(state.contacts, nowSec)) {
        throw dev.forgesworn.skative.social.NoNetworkYet("Refresh My Signet contacts before sharing a private clip.")
    }
    val nonKin = visibleContacts(state.contacts).filter { it.effectiveTier != ProjectedTier.KIN }
        .flatMap { it.identities.orEmpty() }.map { it.pubkey }.toSet()
    return contactsAsFriends(state, owner).filter { it.tier == "kin" && it.pubkey !in nonKin }.map { it.pubkey }
}

/** A partial directory cannot prove someone was unblocked. */
internal fun preserveBlockFloor(previous: ContactsState, next: ContactsState): ContactsState {
    val p = next.projection
    return if (next.revoked || p == null || p.truncated || Capability.BLOCKS_READ !in p.scopes)
        next.copy(blockedPubkeys = (previous.blockedPubkeys + next.blockedPubkeys).distinct())
    else next
}

internal fun hasCompleteBlocks(state: ContactsState): Boolean = state.projection?.let {
    Capability.BLOCKS_READ in it.scopes && !it.truncated
} == true
