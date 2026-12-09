package dev.forgesworn.skative.social

import androidx.room.withTransaction
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.data.ScrapbookRepository
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.TrickSuggestionEntity
import dev.forgesworn.skative.data.db.storageKey
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.SuggestionLanded
import dev.forgesworn.skative.protocol.TrickSuggestion
import dev.forgesworn.skative.protocol.UnsignedEvent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import java.util.UUID

/** Which way a row in `trick_suggestions` went. */
enum class SuggestionDirection { IN, OUT }

/**
 * Where a suggestion has got to: NEW, TAKEN, DISMISSED or LANDED for one a
 * friend sent; SENT, LANDED or FAILED for one the rider sent.
 */
enum class SuggestionState { NEW, TAKEN, DISMISSED, LANDED, SENT, FAILED }

/** A trick a friend suggested to the rider, still open (NEW or TAKEN). */
data class IncomingSuggestion(
    val id: String,
    /** The friend who suggested it. */
    val fromPubkey: String,
    val sport: Sport,
    val trickId: String,
    /** Blank for none, as a claim stores it. */
    val contextId: String,
    /** Sorted. */
    val modifierIds: List<String>,
    /** At most 140 characters; blank for none. */
    val note: String,
    /** [SuggestionState.NEW] or [SuggestionState.TAKEN]. */
    val state: SuggestionState,
    /** Seconds, from the rumor. */
    val createdAt: Long,
)

/** A trick the rider suggested to a friend. */
data class SentSuggestion(
    val id: String,
    val toPubkey: String,
    val sport: Sport,
    val trickId: String,
    val contextId: String,
    val modifierIds: List<String>,
    val note: String,
    /** [SuggestionState.SENT] ("Waiting"), [SuggestionState.LANDED] or [SuggestionState.FAILED]. */
    val state: SuggestionState,
    /** Seconds. */
    val createdAt: Long,
    /** Milliseconds, once the friend said they landed it. */
    val landedAt: Long?,
    /**
     * Still [SuggestionState.SENT] after [SuggestionsRepository.STALE_AFTER_DAYS] days: no word yet,
     * and it no longer counts toward the waiting limit. The row stays listed.
     */
    val stale: Boolean = false,
)

/** What came of [SuggestionsRepository.send]. */
sealed interface SendResult {
    data class Sent(val id: String) : SendResult

    /** The person is not a My Signet contact at Kin or Kith (or is the rider). */
    data object NotAFriend : SendResult

    /** [waiting] suggestions are already waiting with this friend. */
    data class LimitReached(val waiting: Int) : SendResult
}

/** Who the rider has muted for trick suggestions. Kept per logged-in rider. */
interface SuggestionMutes {
    fun mutedSuggesters(ownerPubkey: String): Flow<Set<String>>
    suspend fun muteSuggester(ownerPubkey: String, suggesterPubkey: String)
    suspend fun unmuteSuggester(ownerPubkey: String, suggesterPubkey: String)
}

/** The two rumors a friend's suggestion is made of (§36b), as [FeedSync] hands them over. */
interface SuggestionInbox {
    /** A suggestion, kind 30590, from [sender], opened by [me]. */
    suspend fun onSuggestion(rumor: UnsignedEvent, sender: String, me: String)

    /** "I landed it", kind 30591. */
    suspend fun onSuggestionLanded(rumor: UnsignedEvent, sender: String, me: String)
}

/**
 * Friends suggesting tricks to each other (§36b, §35 session 10).
 *
 * One table holds both directions. Everything the rider sees is filtered to
 * the logged-in rider, so a second login on the phone sees none of it.
 *
 * Nothing here decides what is a trick or who is a friend: the friend check
 * is [FriendsRepository.friend] (Kin and Kith), the variant is whatever the
 * catalogue says, and a landed variant is whatever the scrapbook says.
 */
class SuggestionsRepository(
    private val db: SkativeDatabase,
    private val friends: FriendsRepository,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    private val scrapbook: ScrapbookRepository,
    private val mutes: SuggestionMutes,
    private val now: () -> Long = System::currentTimeMillis,
    /** Wake the outbox after queueing something; the poll would get there in seconds anyway. */
    private val kick: () -> Unit = {},
) : SuggestionInbox {

    private val dao get() = db.trickSuggestionDao()

    // ---- reading -------------------------------------------------------------

    /**
     * What friends have suggested for [sport], open and newest first, for
     * Up next: at most [limit] (the plan's two), and nothing from a friend
     * muted for suggestions.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeIncoming(sport: Sport, limit: Int = CARDS_PER_SPORT): Flow<List<IncomingSuggestion>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                val me = pubkey.lowercase()
                combine(dao.observeOpenIncoming(me, sport.id), mutes.mutedSuggesters(me)) { rows, muted ->
                    val oldest = now() / 1000 - INCOMING_EXPIRES_AFTER_DAYS * DAY_SECONDS
                    rows.filter { it.otherPubkey !in muted && it.createdAt >= oldest }.take(limit).map { it.toIncoming() }
                }
            }
        }

    /** What the rider has suggested to [friendPubkey], newest first, in any state. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeSentTo(friendPubkey: String): Flow<List<SentSuggestion>> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) {
                flowOf(emptyList())
            } else {
                dao.observeSentTo(pubkey.lowercase(), friendPubkey.lowercase()).map { rows ->
                    val staleBefore = staleBefore()
                    rows.map { it.toSent(staleBefore) }
                }
            }
        }

    /** How many suggestions are waiting with [friendPubkey]: at [MAX_WAITING_PER_FRIEND] Send is refused. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeWaitingCount(friendPubkey: String): Flow<Int> =
        signers.activePubkey.flatMapLatest { pubkey ->
            if (pubkey == null) flowOf(0) else dao.observeWaitingCount(pubkey.lowercase(), friendPubkey.lowercase(), staleBefore())
        }

    /** The friends the logged-in rider has muted for suggestions, for Settings. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeMuted(): Flow<Set<String>> = signers.activePubkey.flatMapLatest { pubkey ->
        if (pubkey == null) flowOf(emptySet()) else mutes.mutedSuggesters(pubkey.lowercase())
    }

    // ---- sending -------------------------------------------------------------

    /**
     * Suggests a trick to a friend: stores an OUT row as SENT and queues the
     * rumor. Refused, with nothing stored, when [toPubkey] is not a Kin or
     * Kith contact, or when [MAX_WAITING_PER_FRIEND] are already waiting.
     */
    suspend fun send(
        toPubkey: String,
        sport: Sport,
        trickId: String,
        contextId: String,
        modifierIds: List<String>,
        note: String = "",
    ): SendResult {
        require(trickId.isNotBlank()) { "a suggestion names a trick" }
        val me = signers.requirePubkey().lowercase()
        val to = toPubkey.lowercase()
        if (to == me || friends.friend(to) == null) return SendResult.NotAFriend

        val result = db.withTransaction {
            // The same trick to the same friend is already on its way: a second tap is not a second suggestion.
            dao.waitingFor(me, to, sport.id, trickId, contextId, modifierIds.joined(), staleBefore())
                ?.let { return@withTransaction SendResult.Sent(it.id) }
            val waiting = dao.waitingCount(me, to, staleBefore())
            if (waiting >= MAX_WAITING_PER_FRIEND) return@withTransaction SendResult.LimitReached(waiting)
            val id = UUID.randomUUID().toString()
            dao.insert(
                TrickSuggestionEntity(
                    id = id,
                    direction = SuggestionDirection.OUT.name,
                    ownerPubkey = me,
                    otherPubkey = to,
                    sport = sport.id,
                    trickId = trickId,
                    contextId = contextId,
                    modifierIds = modifierIds.joined(),
                    note = cutNote(note),
                    createdAt = now() / 1000,
                    receivedAt = now(),
                    state = SuggestionState.SENT.name,
                ),
            )
            publisher.publishTrickSuggestion(id)
            SendResult.Sent(id)
        }
        if (result is SendResult.Sent) kick()
        return result
    }

    /**
     * Takes one of the rider's own suggestions off their list. It does not
     * un-send one that has gone, and a late "landed it" for it is ignored.
     */
    suspend fun removeSent(id: String) {
        val me = signers.requirePubkey().lowercase()
        dao.delete(me, SuggestionDirection.OUT.name, id)
    }

    // ---- receiving -----------------------------------------------------------

    override suspend fun onSuggestion(rumor: UnsignedEvent, sender: String, me: String) {
        ingestSuggestion(rumor, sender, me)
    }

    override suspend fun onSuggestionLanded(rumor: UnsignedEvent, sender: String, me: String) {
        ingestLanded(rumor, sender, me)
    }

    /**
     * Stores a friend's suggestion as an IN row, NEW. Returns whether it was
     * stored. Dropped when: it is not for [me]; the sender is not a Kin or
     * Kith contact; the sport is unknown; the id is already here (including
     * one the rider dismissed); the sender is muted for suggestions; or the
     * rider has already landed that exact variant.
     */
    suspend fun ingestSuggestion(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val suggestion = TrickSuggestion.parse(rumor) ?: return false
        val owner = me.lowercase()
        val from = sender.lowercase()
        if (suggestion.riderPubkey != owner || from == owner) return false
        if (friends.friend(from) == null) return false
        val sport = Sport.fromIdOrNull(suggestion.sport) ?: return false
        if (dao.byKey(owner, SuggestionDirection.IN.name, suggestion.id) != null) return false
        if (from in mutes.mutedSuggesters(owner).first()) return false

        val contextId = suggestion.context.orEmpty()
        val modifiers = suggestion.modifiers.joined()
        val variant = TrickVariantKey.of(sport, suggestion.trick, contextId, suggestion.modifiers)
        if (db.claimDao().landedCount(variant.storageKey()) > 0) return false

        return dao.insert(
            TrickSuggestionEntity(
                id = suggestion.id,
                direction = SuggestionDirection.IN.name,
                ownerPubkey = owner,
                otherPubkey = from,
                sport = sport.id,
                trickId = suggestion.trick,
                contextId = contextId,
                modifierIds = modifiers,
                note = suggestion.note,
                // Never later than now: a far-future time would pin it to the top for good.
                createdAt = minOf(rumor.createdAt, now() / 1000),
                receivedAt = now(),
                state = SuggestionState.NEW.name,
            ),
        ) != -1L
    }

    /**
     * A friend saying they landed what the rider suggested: marks the OUT row
     * LANDED. Only from the friend it was sent to, only for a row of [me]'s.
     */
    suspend fun ingestLanded(rumor: UnsignedEvent, sender: String, me: String): Boolean {
        val landed = SuggestionLanded.parse(rumor) ?: return false
        val owner = me.lowercase()
        if (landed.suggesterPubkey != owner) return false
        val row = dao.byKey(owner, SuggestionDirection.OUT.name, landed.suggestionId) ?: return false
        if (row.otherPubkey != sender.lowercase()) return false
        // The rumor's own time is the friend's claim about when; never later than now.
        val at = minOf(rumor.createdAt * 1000, now())
        return dao.markLanded(owner, row.direction, row.id, listOf(SuggestionState.SENT.name, SuggestionState.FAILED.name), at) > 0
    }

    // ---- the rider's side ----------------------------------------------------

    /**
     * "Take it on": sets the goal (the variant's trick and context; goals
     * carry no modifiers) and marks the suggestion TAKEN. False when it is not
     * an open suggestion of the logged-in rider's.
     */
    suspend fun takeOn(id: String): Boolean {
        val row = ownOpenIncoming(id) ?: return false
        scrapbook.setGoal(Sport.fromId(row.sport), row.trickId, row.contextId, now())
        dao.move(row.ownerPubkey, row.direction, id, listOf(SuggestionState.NEW.name), SuggestionState.TAKEN.name)
        return true
    }

    /**
     * Marks the suggestion TAKEN without a goal: for "Make it a game", which
     * is how the rider is taking it on. Idempotent.
     */
    suspend fun markTaken(id: String): Boolean {
        val row = ownOpenIncoming(id) ?: return false
        dao.move(row.ownerPubkey, row.direction, id, listOf(SuggestionState.NEW.name), SuggestionState.TAKEN.name)
        return true
    }

    /** Dismisses it, quietly: nothing is sent, and the goal (if any) stays. */
    suspend fun dismiss(id: String): Boolean {
        val row = ownOpenIncoming(id) ?: return false
        return dao.move(
            row.ownerPubkey, row.direction, id,
            listOf(SuggestionState.NEW.name, SuggestionState.TAKEN.name), SuggestionState.DISMISSED.name,
        ) > 0
    }

    /** Mutes [friendPubkey] for suggestions: hides their open ones and drops their next on arrival. */
    suspend fun mute(friendPubkey: String) {
        mutes.muteSuggester(signers.requirePubkey().lowercase(), friendPubkey.lowercase())
    }

    suspend fun unmute(friendPubkey: String) {
        mutes.unmuteSuggester(signers.requirePubkey().lowercase(), friendPubkey.lowercase())
    }

    /**
     * The rider landed this variant (called by the scrapbook once a landed
     * claim is committed, never when they merely stop working on it): every
     * open suggestion for exactly it, NEW or TAKEN, becomes LANDED and one
     * "landed it" is queued per row, to whoever suggested it. A friend muted
     * for suggestions is not told (their row is closed all the same, so
     * unmuting does not bring back a card for a trick already landed).
     */
    suspend fun onLanded(sport: Sport, trickId: String, contextId: String, modifierIds: List<String>) {
        val me = signers.activePubkey.value?.lowercase() ?: return
        val muted = mutes.mutedSuggesters(me).first()
        val at = now()
        var queued = false
        db.withTransaction {
            val open = listOf(SuggestionState.NEW.name, SuggestionState.TAKEN.name)
            dao.openIncomingFor(me, sport.id, trickId, contextId, modifierIds.joined()).forEach { row ->
                if (dao.markLanded(me, row.direction, row.id, open, at) > 0 && row.otherPubkey !in muted) {
                    publisher.publishSuggestionLanded(
                        landedId = UUID.randomUUID().toString(),
                        suggestionId = row.id,
                        suggesterPubkey = row.otherPubkey,
                        sport = row.sport,
                        createdAt = at / 1000,
                        expectedOwner = me,
                    )
                    queued = true
                }
            }
        }
        if (queued) kick()
    }

    private suspend fun ownOpenIncoming(id: String): TrickSuggestionEntity? {
        val me = signers.requirePubkey().lowercase()
        val row = dao.byKey(me, SuggestionDirection.IN.name, id) ?: return null
        return row.takeIf { it.state == SuggestionState.NEW.name || it.state == SuggestionState.TAKEN.name }
    }

    // ---- mapping -------------------------------------------------------------

    private fun List<String>.joined(): String = distinct().sorted().joinToString(",")

    private fun cutNote(note: String): String {
        val trimmed = note.trim()
        return if (trimmed.codePointCount(0, trimmed.length) <= TrickSuggestion.MAX_NOTE) trimmed
        else trimmed.substring(0, trimmed.offsetByCodePoints(0, TrickSuggestion.MAX_NOTE))
    }

    private fun String.modifierList(): List<String> = split(',').filter { it.isNotBlank() }

    private fun TrickSuggestionEntity.toIncoming() = IncomingSuggestion(
        id = id,
        fromPubkey = otherPubkey,
        sport = Sport.fromId(sport),
        trickId = trickId,
        contextId = contextId,
        modifierIds = modifierIds.modifierList(),
        note = note,
        state = SuggestionState.valueOf(state),
        createdAt = createdAt,
    )

    private fun TrickSuggestionEntity.toSent(staleBefore: Long) = SentSuggestion(
        id = id,
        toPubkey = otherPubkey,
        sport = Sport.fromId(sport),
        trickId = trickId,
        contextId = contextId,
        modifierIds = modifierIds.modifierList(),
        note = note,
        state = SuggestionState.valueOf(state),
        createdAt = createdAt,
        landedAt = landedAt,
        stale = state == SuggestionState.SENT.name && createdAt < staleBefore,
    )

    /** Seconds: a waiting suggestion made before this has had no word for [STALE_AFTER_DAYS] days. */
    private fun staleBefore(): Long = now() / 1000 - STALE_AFTER_DAYS * DAY_SECONDS

    companion object {
        /** At most this many suggestions waiting (SENT) with one friend at a time. */
        const val MAX_WAITING_PER_FRIEND: Int = 3

        /** Incoming suggestions shown per sport in Up next. */
        const val CARDS_PER_SPORT: Int = 2

        /** A SENT suggestion this old reads "No word yet" and stops counting toward the limit. */
        const val STALE_AFTER_DAYS: Long = 30

        /** An open incoming suggestion this old drops out of Up next. */
        const val INCOMING_EXPIRES_AFTER_DAYS: Long = 60

        private const val DAY_SECONDS: Long = 86_400
    }
}
