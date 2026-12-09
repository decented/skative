package dev.forgesworn.skative.protocol

/**
 * The NIP-01 filters behind the "Everyone" feed (decisions v0.2 §14).
 *
 * Pure functions over [Filter], deliberately: what the feed asks a relay for
 * is the whole of its content policy, and it should be readable and testable
 * without a relay, a database or a screen.
 *
 * Every function returns a **list** of filters -- one REQ, several filters,
 * OR-ed by the relay. That is not decoration. The feed spans two different
 * kinds of thing:
 *
 * - NIP-71 videos (21, 22) from anybody, which are only ours if they carry one
 *   of the [HASHTAGS]. Without that constraint the feed would be every video
 *   on the relay.
 * - Skative claims (30580), which carry no `t` tags at all -- [SkativeClaim]
 *   does not emit any. For those the *kind* is the identifier; asking for a
 *   hashtag as well would match no claim ever published.
 *
 * A single filter cannot express "these kinds with a tag, and that kind
 * without one", so it is two.
 */
object FeedFilters {

    /** The two NIP-71 video kinds plus Skative's own claim kind. */
    val KINDS: List<Int> = listOf(Nip71Video.KIND_NORMAL, Nip71Video.KIND_SHORT, SkativeKinds.CLAIM)

    /** Just the open video kinds: the ones a hashtag has to narrow. */
    val VIDEO_KINDS: List<Int> = listOf(Nip71Video.KIND_NORMAL, Nip71Video.KIND_SHORT)

    /** The umbrella tag and the three sport tags a Skative clip carries. */
    val HASHTAGS: List<String> = listOf(
        Nip71Video.FEED_HASHTAG,
        "skateboarding",
        "scooter",
        "bmx",
    )

    /** The tag a bail carries. */
    const val BAIL_HASHTAG: String = Nip71Video.BAIL_HASHTAG

    /** The tag a fail carries (§20a). */
    const val FAIL_HASHTAG: String = Nip71Video.FAIL_HASHTAG

    /** The tag a sketchy carries (§30). Its own filter row, not folded into [NOT_LANDED_HASHTAGS]. */
    const val SKETCHY_HASHTAG: String = Nip71Video.SKETCHY_HASHTAG

    /**
     * Both of the "not landed" tags, which is what the Fails & Bails chip asks
     * for.
     *
     * One filter, not two. A relay ORs the values under a single `#t` key --
     * the same property that stops [bails] from also narrowing to `skative` --
     * and here that is exactly the question being asked: either tag will do.
     */
    val NOT_LANDED_HASHTAGS: List<String> = listOf(BAIL_HASHTAG, FAIL_HASHTAG)

    /** The Everyone feed: tagged videos from anybody, and every Skative claim. */
    fun everyone(since: Long? = null, limit: Int? = null): List<Filter> = listOf(
        Filter(kinds = VIDEO_KINDS, tags = mapOf("t" to HASHTAGS), since = since, limit = limit),
        Filter(kinds = listOf(SkativeKinds.CLAIM), since = since, limit = limit),
    )

    /**
     * The Fails & Bails variant: everything tagged `bail` or `fail` (§20a).
     *
     * Not narrowed to Skative's hashtags as well, because it cannot be -- a
     * relay ANDs across different tag names but ORs the values under one, so
     * `#t: ["bail", "skative"]` would ask for either, not both. That same OR
     * is what lets the two not-landed tags share one filter. The caller
     * intersects with [isFeedEvent] on the way in.
     */
    fun bails(since: Long? = null, limit: Int? = null): List<Filter> = listOf(
        Filter(kinds = KINDS, tags = mapOf("t" to NOT_LANDED_HASHTAGS), since = since, limit = limit),
    )

    /**
     * The Sketchy variant: everything tagged `sketchy` (§30).
     *
     * Its own filter, beside [bails] rather than inside it -- the owner's own
     * reason for the row is that a sketchy is not a fail or a bail, and a
     * relay filter that quietly OR-ed it into [NOT_LANDED_HASHTAGS] would
     * widen "Fails & Bails" to mean something it no longer does.
     */
    fun sketchy(since: Long? = null, limit: Int? = null): List<Filter> = listOf(
        Filter(kinds = KINDS, tags = mapOf("t" to listOf(SKETCHY_HASHTAG)), since = since, limit = limit),
    )

    /**
     * Everything of the feed's kinds by these authors, with no hashtag
     * constraint: the Friends and own-claims feeds are unaffected by the
     * Everyone switch (decisions v0.2 §14), and a friend's clip is wanted
     * whether or not they tagged it.
     *
     * An empty author list yields no filters at all. A [Filter] with no
     * `authors` matches the entire relay, which is precisely the feed the
     * caller was trying not to open.
     */
    fun byAuthors(authors: List<String>, since: Long? = null, limit: Int? = null): List<Filter> {
        val pubkeys = normalise(authors)
        return if (pubkeys.isEmpty()) {
            emptyList()
        } else {
            listOf(Filter(kinds = KINDS, authors = pubkeys, since = since, limit = limit))
        }
    }

    /** The same, narrowed to bails, for the Friends feed's Bails filter. */
    fun bailsByAuthors(authors: List<String>, since: Long? = null, limit: Int? = null): List<Filter> {
        val pubkeys = normalise(authors)
        return if (pubkeys.isEmpty()) {
            emptyList()
        } else {
            listOf(
                Filter(
                    kinds = KINDS,
                    authors = pubkeys,
                    tags = mapOf("t" to NOT_LANDED_HASHTAGS),
                    since = since,
                    limit = limit,
                ),
            )
        }
    }

    /** The same, narrowed to sketchy, for the Friends feed's Sketchy filter (§30). */
    fun sketchyByAuthors(authors: List<String>, since: Long? = null, limit: Int? = null): List<Filter> {
        val pubkeys = normalise(authors)
        return if (pubkeys.isEmpty()) {
            emptyList()
        } else {
            listOf(
                Filter(
                    kinds = KINDS,
                    authors = pubkeys,
                    tags = mapOf("t" to listOf(SKETCHY_HASHTAG)),
                    since = since,
                    limit = limit,
                ),
            )
        }
    }

    /**
     * Whether an event belongs in a Skative feed at all: a claim, or a video
     * carrying one of [HASHTAGS].
     *
     * The in-memory half of [bails], and the guard on anything else that has
     * to be narrower than one `#t` key can express.
     */
    fun isFeedEvent(event: NostrEvent): Boolean = when (event.kind) {
        SkativeKinds.CLAIM -> true
        in VIDEO_KINDS -> hashtags(event).any { it in HASHTAGS }
        else -> false
    }

    /** Whether the event is a bail (decisions v0.2 §14). */
    fun isBail(event: NostrEvent): Boolean = outcomeOf(event) == ClaimOutcome.BAIL

    /** Whether the event is a sketchy (§30). */
    fun isSketchy(event: NostrEvent): Boolean = outcomeOf(event) == ClaimOutcome.SKETCHY

    /**
     * How the event says its clip went (§20a).
     *
     * Reads the whole event's tags, so a kind 30580 carrying the explicit
     * `outcome` tag is read from that and a NIP-71 video -- which has nowhere
     * to put one a stranger's client would understand -- from its `t` tags.
     */
    fun outcomeOf(event: NostrEvent): ClaimOutcome = ClaimOutcome.fromTags(event.tags)

    private fun hashtags(event: NostrEvent): List<String> =
        event.tags.filter { it.size >= 2 && it[0] == "t" }.map { it[1].lowercase() }

    private fun normalise(authors: List<String>): List<String> =
        authors.map { it.trim().normaliseHex() }.filter { it.isNotEmpty() }.distinct()
}

/** How the rider's identity is held. Decisions v0.2 §5. */
enum class IdentityKind {
    /** A key in this process, in the app's own encrypted store. */
    LOCAL,

    /** A NIP-46 pairing with My Signet, which may be a guardian's dependant. */
    SIGNET,
}

/** What the Everyone feed's switch is currently set to, and why. */
sealed interface FeedAccess {

    /** Whether the feed may actually be shown. */
    val isOpen: Boolean

    /** On, by the rider's own choice. */
    data object Enabled : FeedAccess {
        override val isOpen: Boolean = true
    }

    /** Off, by the rider's own choice, and they can turn it back on. */
    data object DisabledByUser : FeedAccess {
        override val isOpen: Boolean = false
    }

    /**
     * Off because a guardian's autonomy stage says so. The toggle is shown
     * greyed with "Managed by My Signet"; [stage] is what to explain it with.
     */
    data class ManagedBySignet(val stage: SignetDependantStatus.Stage) : FeedAccess {
        override val isOpen: Boolean = false
    }
}

/**
 * The one place that decides whether the Everyone feed is available.
 *
 * Decisions v0.2 §14: the feed is off by default; a local identity can turn it
 * on in Settings behind a warning; a Signet identity that is a dependant keeps
 * it off unless the guardian's autonomy stage is `full-autonomy`.
 *
 * Two things this deliberately is not:
 *
 * - **It is not a security boundary.** A dependant who wants the open feed can
 *   make a local identity in thirty seconds. This honours what a guardian set
 *   inside the app that knows about it; it does not pretend to enforce it.
 * - **It does not gate the Friends or own-claims feeds**, which are the
 *   rider's own people and are unaffected by this switch.
 */
object FeedGate {

    /**
     * A dependant needs `full-autonomy` before its toggle means anything.
     * [unmanaged] is supplied only after the paired status reader completes
     * an empty query. A null stage alone never opens the gate.
     *
     * [dependantStage] is null when no status record has been read yet, when
     * the one on the relay could not be decrypted, when it was not written by
     * the paired guardian, or when the rider's Signet pairing is not a
     * dependant at all -- see [SignetDependantStatus.parse]. Those look
     * identical without [unmanaged], and the first three are all reachable by a guardian
     * simply being unreachable, so absence is read as managed rather than as
     * free. A dependant whose guardian's relay is down does not get the open
     * feed by default, and the Settings row says who is managing it.
     *
     * A stage on a non-Signet identity is ignored rather than obeyed: only a
     * Signet pairing carries a guardian, and a stage cached against some other
     * identity is stale data, not an instruction.
     */
    fun decide(
        identityKind: IdentityKind,
        userToggle: Boolean,
        dependantStage: SignetDependantStatus.Stage?,
        unmanaged: Boolean = false,
    ): FeedAccess {
        if (identityKind == IdentityKind.SIGNET && !(unmanaged && dependantStage == null) && !SignetDependantStatus.feedAllowed(dependantStage)) {
            return FeedAccess.ManagedBySignet(dependantStage ?: SignetDependantStatus.Stage.UNKNOWN)
        }
        return if (userToggle) FeedAccess.Enabled else FeedAccess.DisabledByUser
    }
}
