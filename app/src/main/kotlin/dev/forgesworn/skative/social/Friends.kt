package dev.forgesworn.skative.social

import dev.forgesworn.skative.contacts.ContactsDirectory
import dev.forgesworn.skative.contacts.contactsAsFriends
import dev.forgesworn.skative.contacts.privateClipRecipients
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.identity.IdentityStore
import dev.forgesworn.skative.identity.PublicFriendProfiles
import dev.forgesworn.skative.identity.PublicFriendName
import dev.forgesworn.skative.protocol.Nip19
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.combine

/** How a friend was added, which is how much they are trusted. */
enum class FriendSource {
    /** The authorised, cached My Signet directory. */
    SIGNET,
    /** Scanned in person. The strongest signal Skative has. */
    QR,

    /** Looked up by NIP-05 and pinned. A domain's word, not a handshake. */
    NIP05,
    ;

    companion object {
        fun fromStored(value: String): FriendSource = entries.firstOrNull { it.name == value } ?: QR
    }
}

data class Friend(
    val pubkey: String,
    val name: String?,
    val nip05: String? = null,
    val addedAt: Long,
    val source: FriendSource,
    val sharedSecret: String? = null,
    /**
     * The rider's own label for this friend (§35 session 3, "Rename friends").
     *
     * Local only: it is never put on the wire, never read back off a QR scan
     * or a NIP-05 lookup, and never resolved into anything published (a train
     * title, a caption). [wireName] is what publishing code must use instead.
     */
    val localName: String? = null,
    val tier: String? = null,
    /** The owner's Signet contact name: display only, never public attribution. */
    val signetName: String? = null,
) {
    val npub: String get() = Nip19.encodeNpub(pubkey)

    /**
     * Presentation order: a private local rename, a meaningful Signet label,
     * a public profile handle, then the same abbreviated identifier everywhere.
     */
    val displayName: String
        get() = localName?.trim()?.takeIf { it.isNotEmpty() }
            ?: meaningfulName(signetName, pubkey)
            ?: wireName

    /**
     * The name this friend goes by on the wire: what they said themselves
     * (QR or NIP-05), or a short npub -- never the rider's local rename.
     *
     * Publishing code (a train title read on the friend's own phone, a
     * credit put on a shared clip) must resolve a name through this, not
     * [displayName], or a rider's private label for someone would leak to
     * that someone.
     */
    val wireName: String
        get() = meaningfulName(name, pubkey)
            ?: meaningfulName(nip05, pubkey)
            ?: shortIdentifier(pubkey)
}

/** One identifier fallback everywhere, retaining both ends to distinguish similar keys. */
fun shortIdentifier(pubkey: String): String {
    val identifier = runCatching { Nip19.encodeNpub(pubkey.lowercase()) }.getOrDefault(pubkey)
    return if (identifier.length <= 19) identifier else identifier.take(12) + "…" + identifier.takeLast(6)
}

/** A generated key label must not outrank an available human name. Explicit local labels are exempt. */
internal fun meaningfulName(value: String?, pubkey: String): String? {
    val name = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val bare = name.removeSuffix("…").removeSuffix("...").lowercase()
    val npub = runCatching { Nip19.encodeNpub(pubkey.lowercase()) }.getOrNull()
    if (name == shortIdentifier(pubkey) ||
        ((name.endsWith("…") || name.endsWith("...")) && bare.matches(Regex("[0-9a-f]{8,64}"))) ||
        (bare.length >= 8 && pubkey.lowercase().startsWith(bare)) ||
        (bare.startsWith("npub1") && (npub?.startsWith(bare) == true || bare.length >= 12)) ||
        bare.matches(Regex("[0-9a-f]{32,64}"))) return null
    return name
}

/** Resolve only for presentation; publishing must continue to use [Friend.wireName]. */
fun displayNameFor(pubkey: String, friends: List<Friend>): String =
    friends.firstOrNull { it.pubkey.equals(pubkey, ignoreCase = true) }?.displayName ?: shortIdentifier(pubkey)

/** Why an add did not happen, in words a rider can act on. */
class FriendAddException(message: String) : Exception(message)

/**
 * The friend list: who can see a Friends claim, and whose claims the feed
 * subscribes to.
 *
 * Production reads the My Signet projection. Legacy Room rows remain an archive
 * for older backups and their clip decryption material, never the active directory.
 */
class FriendsRepository(
    private val db: SkativeDatabase,
    private val identity: IdentityStore,
    private val nip05: Nip05Lookup = Nip05Lookup.overHttp(),
    private val now: () -> Long = System::currentTimeMillis,
    private val contacts: ContactsDirectory? = null,
    private val publicProfiles: PublicFriendProfiles? = null,
) {

    init {
        if (contacts != null && publicProfiles != null) {
            publicProfiles.start(combine(contacts.state, identity.signetConnection) { state, login ->
                login?.remotePubkey to contactsAsFriends(state, login?.remotePubkey)
            })
        }
    }

    fun observeFriends(): Flow<List<Friend>> = contacts?.let { directory ->
        val projected = combine(directory.state, identity.signetConnection) { state, login ->
            contactsAsFriends(state, login?.remotePubkey)
        }
        publicProfiles?.let { profiles ->
            combine(projected, profiles.names) { friends, names -> enrichFriends(friends, names) }
        } ?: projected
    } ?: db.friendDao().observeAll().map { rows -> rows.map { it.toDomain() } }

    fun observeFriend(pubkey: String): Flow<Friend?> =
        observeFriends().map { rows -> rows.firstOrNull { it.pubkey == pubkey } }

    suspend fun friends(): List<Friend> = contacts?.let {
        val projected = contactsAsFriends(it.current(), identity.loggedInPubkey())
        enrichFriends(projected, publicProfiles?.cachedNames(projected.map { friend -> friend.pubkey }.toSet()).orEmpty())
    } ?: db.friendDao().all().map { it.toDomain() }

    /** Only Kin receive private clips; a Kith friendship is not permission to send one. */
    suspend fun privateRecipients(): List<String> {
        if (contacts == null) return friends().map { it.pubkey }
        val owner = identity.loggedInPubkey()
        val snapshot = contacts.refreshForSharing()
        if (identity.loggedInPubkey() != owner) throw dev.forgesworn.skative.identity.NotLoggedIn()
        return privateClipRecipients(snapshot, owner, now() / 1000)
    }

    suspend fun friend(pubkey: String): Friend? = friends().firstOrNull { it.pubkey == pubkey }

    /**
     * Adds a public profile by NIP-05, pinning the key it resolves to.
     *
     * A domain that later answers with a different key is refused rather than
     * silently followed: that is the whole point of pinning.
     */
    suspend fun addByNip05(identifier: String): Friend {
        if (contacts != null) throw FriendAddException("Add contacts in My Signet.")
        when (val result = nip05.resolve(identifier)) {
            is Nip05Result.Malformed ->
                throw FriendAddException("That is not a NIP-05 address. They look like rider@example.com.")
            is Nip05Result.Unreachable ->
                throw FriendAddException("Couldn't reach that domain. Try again when you have signal.")
            is Nip05Result.NotFound ->
                throw FriendAddException("$identifier isn't published on that domain.")
            is Nip05Result.Resolved -> {
                if (result.pubkey.equals(identity.loggedInPubkey(), ignoreCase = true)) {
                    throw FriendAddException("That address is you.")
                }
                val pinnedElsewhere = db.friendDao().all()
                    .firstOrNull { it.nip05.equals(result.identifier, ignoreCase = true) }
                val verdict = Tofu.check(pinnedElsewhere?.pubkey, result.pubkey)
                if (verdict == TofuVerdict.CHANGED) {
                    throw FriendAddException(
                        "${result.identifier} now points at a different key than the one you saved. " +
                            "Remove the old entry first if you are sure.",
                    )
                }
                val existing = db.friendDao().anyByPubkey(result.pubkey)
                val friend = Friend(
                    pubkey = result.pubkey,
                    name = existing?.name ?: result.identifier.substringBefore('@'),
                    nip05 = result.identifier,
                    addedAt = existing?.addedAt ?: now(),
                    source = existing?.let { FriendSource.fromStored(it.source) } ?: FriendSource.NIP05,
                    sharedSecret = existing?.sharedSecret,
                    localName = existing?.localName,
                )
                db.friendDao().upsert(friend.toEntity())
                return friend
            }
        }
    }

    /**
     * Sets the rider's own local label for a friend, or clears it back to
     * their self-reported name when [name] is blank.
     *
     * Only [FriendEntity.localName] is touched. [FriendEntity.name] -- what
     * the friend said about themselves, over QR or NIP-05 -- is left alone,
     * so a rename never gets overwritten by their next scan, and is never
     * itself in anything published (§35 session 3: local only, nothing on
     * the wire).
     */
    suspend fun rename(pubkey: String, name: String) {
        contacts?.let { it.renameLocal(pubkey, name); return }
        val existing = db.friendDao().byPubkey(pubkey) ?: return
        db.friendDao().upsert(existing.copy(localName = name.trim().takeIf { it.isNotEmpty() }))
    }

    /**
     * Removes a friend, keeping what only their row can prove.
     *
     * Deleting the cached `remote_claims` rows used to go with it, and that
     * threw away the content key for every Friends clip they had ever sent --
     * keys that arrive exactly once, in a gift wrap, and cannot be asked for
     * again. A mis-tap, or a falling-out mended a week later, cost the rider
     * every clip that friend had shared with them. So the friendship is
     * tombstoned instead: they stop being a friend, their claims stop showing,
     * and re-adding them brings all of it back.
     */
    suspend fun remove(pubkey: String, at: Long = now()) {
        if (contacts != null) throw FriendAddException("Manage your contacts in My Signet.")
        db.friendDao().markRemoved(pubkey.lowercase(), at)
    }

    // removedAt is not carried: writing a friend is what un-removes them.
    private fun Friend.toEntity() = FriendEntity(
        pubkey = pubkey.lowercase(),
        name = name,
        nip05 = nip05,
        addedAt = addedAt,
        source = source.name,
        sharedSecret = sharedSecret,
        removedAt = null,
        localName = localName,
    )

    private fun FriendEntity.toDomain() = Friend(
        pubkey = pubkey,
        name = name,
        localName = localName,
        nip05 = nip05,
        addedAt = addedAt,
        source = FriendSource.fromStored(source),
        sharedSecret = sharedSecret,
    )
}

internal fun enrichFriends(friends: List<Friend>, names: Map<String, PublicFriendName>): List<Friend> =
    friends.map { friend ->
        names[friend.pubkey.lowercase()]?.let { friend.copy(name = it.name, nip05 = it.nip05) } ?: friend
    }.sortedBy { it.displayName.lowercase() }
