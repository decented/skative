package dev.forgesworn.skative.social

import dev.forgesworn.skative.data.db.RemoteTrainEntity
import dev.forgesworn.skative.data.db.splitModifiers
import dev.forgesworn.skative.protocol.ClipCrypto
import dev.forgesworn.skative.protocol.Nip71Video
import dev.forgesworn.skative.protocol.TrainChapters
import dev.forgesworn.skative.protocol.UnsignedEvent
import dev.forgesworn.skative.protocol.Visibility as WireVisibility

/**
 * A Friends train as it arrives: one NIP-71 video rumor inside a gift wrap,
 * with the content key as its content (decisions-v0.2 §15).
 *
 * The sending side has always built exactly this -- `Publisher.publishTrainClip`
 * wraps the video rumor "exactly as a Friends claim does" -- but nothing on the
 * receiving side knew the kind, so every wrap was opened, found to hold a
 * kind 21 or 22, and dropped. Pure, so the rules about what a friend's wrap may
 * put in the feed are readable and testable without a relay or a database.
 */
object FriendTrains {

    fun withdrawal(blobHash: String, kind: Int, createdAt: Long): UnsignedEvent = UnsignedEvent(
        kind = kind, createdAt = createdAt,
        tags = listOf(listOf("x", blobHash), listOf("deleted", "1")), content = "",
    )

    fun parseWithdrawal(rumor: UnsignedEvent): String? =
        if (rumor.kind in listOf(Nip71Video.KIND_NORMAL, Nip71Video.KIND_SHORT) &&
            rumor.tags.any { it == listOf("deleted", "1") }) {
            rumor.tags.firstOrNull { it.size >= 2 && it[0] == "x" }?.get(1)
                ?.takeIf { Regex("^[0-9a-fA-F]{64}$").matches(it) }?.lowercase()
        } else null

    /** The prefix a train's feed address carries, so it can never parse as a claim coordinate. */
    private const val ADDRESS_PREFIX: String = "train:"

    /**
     * The row a train rumor becomes, or null when it is not one this device
     * will show.
     *
     * [author] is the seal's author: the rumor's own pubkey is whatever the
     * sender typed, and NIP-59 only vouches for the seal. Four checks, each
     * answering a different way this could be wrong:
     *
     * - **It says it is a train.** A bare video rumor is not something the
     *   Friends tier has ever sent, and guessing at what it is for would be
     *   filling in what the wire did not say.
     * - **It carries a key.** A Friends train with no key is a blob nobody can
     *   open, and a card that can never play is not a card.
     * - **The key is for this video.** The key material names a blob hash;
     *   the variant kept is the one whose `x` is that hash, so a rumor cannot
     *   pair one video's key with another video's url.
     * - **The url is https**, the rule every download of somebody else's
     *   blob already follows ([dev.forgesworn.skative.data.RemoteClipCache]).
     */
    fun toRow(rumor: UnsignedEvent, author: String, receivedAt: Long): RemoteTrainEntity? {
        val video = Nip71Video.parse(rumor) ?: return null
        if (video.hashtags.none { it.equals(Publisher.TRAIN_HASHTAG, ignoreCase = true) }) return null
        val key = ClipCrypto.ClipKey.parse(rumor.content) ?: return null
        val variant = video.variants.firstOrNull { variant ->
            variant.sha256.equals(key.blobHash, ignoreCase = true) &&
                variant.isPlayable() &&
                variant.url.startsWith("https://", ignoreCase = true)
        } ?: return null
        val sender = author.lowercase()
        return RemoteTrainEntity(
            id = "$sender:${key.blobHash.lowercase()}",
            authorPubkey = sender,
            title = PublicFeedMapping.clean(video.title).ifBlank { TrainTitle.FALLBACK },
            sports = PublicFeedMapping.sportsOf(video.hashtags),
            clipUrl = variant.url,
            clipHash = key.blobHash.lowercase(),
            imageUrl = (variant.image ?: video.variants.firstNotNullOfOrNull { it.image })
                ?.takeIf { it.startsWith("https://", ignoreCase = true) },
            contentKeyHex = key.keyHex,
            chunkSize = key.chunkSize,
            durationSeconds = variant.durationSeconds,
            brandIds = video.brandIds.joinToString(","),
            eventJson = rumor.toRumorJson(sender).toString(),
            createdAt = rumor.createdAt,
            receivedAt = receivedAt,
            // §42: who is on screen when. A bad chapter costs its banner only.
            chapters = TrainChapters.encode(TrainChapters.parse(rumor.tags)),
        )
    }

    /** The feed address of a train row: never a `kind:pubkey:d` a vouch could name. */
    fun address(id: String): String = ADDRESS_PREFIX + id

    /** The row id behind a feed address, or null when the address is a claim's. */
    fun idOf(address: String): String? = address.takeIf { it.startsWith(ADDRESS_PREFIX) }?.removePrefix(ADDRESS_PREFIX)

    /**
     * A train as the Friends feed and the player show it.
     *
     * The feed, the deck and the clip cache are all written in terms of
     * [RemoteClaim], and a train shown there needs the same four things a
     * Friends claim does -- a title, an author, a blob and its key. It is
     * marked [RemoteClaim.isTrain] so the one thing a claim has and a train
     * does not -- a coordinate to vouch for -- is not offered.
     */
    fun toFeedItem(row: RemoteTrainEntity): RemoteClaim = RemoteClaim(
        address = address(row.id),
        authorPubkey = row.authorPubkey,
        claimId = row.clipHash,
        label = row.title,
        trickId = "",
        sport = splitModifiers(row.sports).firstOrNull().orEmpty(),
        performed = null,
        caption = "",
        visibility = WireVisibility.FRIENDS,
        clipHash = row.clipHash,
        clipUrl = row.clipUrl,
        imageUrl = row.imageUrl,
        contentHash = row.clipHash,
        contentKeyHex = row.contentKeyHex,
        brandIds = splitModifiers(row.brandIds),
        createdAt = row.createdAt,
        isTrain = true,
        chapters = TrainChapters.decode(row.chapters),
    )
}
