package dev.forgesworn.skative.data

import androidx.room.withTransaction
import dev.forgesworn.skative.core.EventCancellation
import dev.forgesworn.skative.core.EventCancellations
import dev.forgesworn.skative.core.EventListing
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.RsvpAnswer
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.data.db.EventCancellationEntity
import dev.forgesworn.skative.data.db.EventEntity
import dev.forgesworn.skative.data.db.RsvpEntity
import dev.forgesworn.skative.data.db.SkativeDatabase
import dev.forgesworn.skative.data.db.toDomain
import dev.forgesworn.skative.data.db.toEntity
import dev.forgesworn.skative.identity.SignerProvider
import dev.forgesworn.skative.protocol.EventCancellation as WireCancellation
import dev.forgesworn.skative.protocol.NostrEvent
import dev.forgesworn.skative.protocol.Replaceable
import dev.forgesworn.skative.protocol.SkativeCalendar
import dev.forgesworn.skative.protocol.SkativeEvent
import dev.forgesworn.skative.protocol.SkativeRsvp
import dev.forgesworn.skative.social.EventWire
import dev.forgesworn.skative.social.Publisher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * The `created_at` for the next copy of an addressable event of the rider's own.
 *
 * Newer than the clock says if it has to be: an edit, a cancellation or the
 * picture's republish can leave the row a second or two ahead of the clock,
 * and an addressable event is replaced only by a strictly newer one (NIP-01
 * gives a tie to the lower id, which may be the older copy).
 */
fun nextCreatedAt(nowMillis: Long, currentSeconds: Long): Long = maxOf(nowMillis / 1000, currentSeconds + 1)

/** How many riders answered an event, and how (§13). */
data class EventAttendance(
    val going: Int = 0,
    val maybe: Int = 0,
    val notGoing: Int = 0,
) {
    /** What a list row shows: the head count somebody would order pizza on. */
    val expected: Int get() = going
}

/**
 * The events directory (decisions-v0.2 §13).
 *
 * Two tables and one rule. Events arrive as NIP-52 kind 31922 and 31923 from
 * anybody -- "any rider may publish an event" is the design -- and RSVPs as
 * kind 31925. Nothing here trusts what arrives: the protocol parser has
 * already dropped anything that is not a Skative event, and this drops
 * anything whose spot id would not be safe as a database key or a nav route.
 *
 * Two facts are derived rather than stored. **`official`**: an event is
 * official when its author is a verified owner of the spot it happens at
 * (§13), computed at read time against `spot_owners`, so a park that verifies
 * tomorrow retro-marks the events it has already published and a host cannot
 * mark their own event official by publishing a tag that says so.
 * **`fromCalendar`**: the author is the pinned aggregator key (§18b), which is
 * compiled in and so costs no query at all. Both are facts about the *author*,
 * which is why neither is ever read off the event.
 *
 * A third is derived the same way and for the same reason: **`cancellation`**,
 * §18i's "Cancelled by the venue". A kind 31000 in `event_cancellations`
 * counts only when its attester is a verified owner of the spot the event is
 * at, checked here at read time against `spot_owners`, so a park that verifies
 * tomorrow has last week's cancellation believed and a rider's forgery sits in
 * the table inert for ever.
 *
 * Ordering the list, grouping it by day and deciding what has passed are all
 * [dev.forgesworn.skative.core.EventTimes]' and [EventListing]'s, because they
 * depend on the reader's zone and a database column cannot.
 */
/**
 * What became of an answer to an event (§21c).
 *
 * Two outcomes rather than a boolean because the screen says two different
 * sentences, and because "saved and on its way" and "saved, and staying here"
 * are not degrees of the same thing.
 */
enum class RsvpOutcome {
    /** Written, and queued for the relays the next time there is signal. */
    QUEUED,

    /**
     * Written, and going nowhere: a dependant identity whose guardian has not
     * given full autonomy. §21c: "a child's RSVP is never published".
     */
    KEPT_ON_THIS_PHONE,
}

class EventsRepository(
    private val db: SkativeDatabase,
    private val signers: SignerProvider,
    private val publisher: Publisher,
    private val now: () -> Long = System::currentTimeMillis,
    /**
     * Whether this identity's answers to events may go to the relays (§21c).
     *
     * A flow rather than a value, because a guardian can change the stage
     * while the app is open, and it is read at the moment an answer is given
     * rather than held. Defaults to "yes" for every caller that is not the
     * app's own container: an ordinary local identity has no guardian, and
     * [FeedGateway.rsvpPublishing] is where the rule actually lives.
     */
    private val rsvpPublishing: Flow<Boolean> = flowOf(true),
    /**
     * Whether this identity may publish anything public about an event: the
     * event itself, an edit, a call-off, or a venue's cancellation (§4, §21c).
     *
     * An event names a place and a time exactly as an RSVP does, and a host
     * is going to be there, so a dependant's is gated on the same stage. Read
     * at the tap, here, and again by the publisher at the send. Defaults to
     * "yes" for the same reason [rsvpPublishing] does.
     */
    private val publicPublishing: Flow<Boolean> = flowOf(true),
) {

    /** Refuses before anything is written, so a dependant's screen says why. */
    private suspend fun requirePublicPublishing() {
        if (!publicPublishing.first()) throw IllegalStateException(GUARDIAN_CLOSED_MESSAGE)
    }

    private val ingestLock = Mutex()
    private val tombstones = Tombstones(db, now)

    // ---- reading ---------------------------------------------------------

    /**
     * Every event on the device, upcoming and past.
     *
     * The Events tab needs both -- §13 collapses what has happened rather than
     * hiding it, because a park's past jams are the evidence that it runs jams
     * -- and [EventListing] does the partition in the reader's own zone, which
     * is the only place it can be done correctly.
     */
    fun observeAll(): Flow<List<SpotEvent>> = withOfficial(db.eventDao().observeAll())

    /**
     * Only what has not obviously finished, oldest first.
     *
     * The window starts a day before now because [EventEntity.startsAt] is a
     * UTC sort key and a date-based event's day is the reader's: a rider in
     * Auckland on Saturday morning must still see Saturday's jam.
     */
    fun observeUpcoming(): Flow<List<SpotEvent>> =
        withOfficial(db.eventDao().observeFrom(now() / 1000 - DAY_SECONDS))

    fun observeAtSpot(spotId: String): Flow<List<SpotEvent>> =
        withOfficial(db.eventDao().observeAtSpot(spotId))

    /** Events in a region, by the geohash prefix the subscription already asks for. */
    fun observeNear(geohashPrefix: String): Flow<List<SpotEvent>> =
        withOfficial(db.eventDao().observeNear(geohashPrefix))

    /**
     * What a set of authors has announced (§17's "Events by this brand").
     *
     * An empty list of authors is an empty flow rather than every event on the
     * device: a brand with no verified owner has announced nothing, and a
     * `WHERE authorPubkey IN ()` that quietly matched everything would put a
     * stranger's jam on a brand's page.
     */
    fun observeByAuthors(pubkeys: List<String>): Flow<List<SpotEvent>> =
        if (pubkeys.isEmpty()) {
            kotlinx.coroutines.flow.flowOf(emptyList())
        } else {
            withOfficial(db.eventDao().observeByAuthors(pubkeys.map { it.lowercase() }))
        }

    fun observeEvent(address: String): Flow<SpotEvent?> = combine(
        db.eventDao().observeOne(address),
        db.spotOwnerDao().observeAllOwners(),
        db.eventCancellationDao().observeForEvent(address),
    ) { row, owners, cancellations ->
        val event = row?.toDomain(
            official = row.spotId?.let { spot ->
                owners.any { it.spotId == spot && it.pubkey.equals(row.authorPubkey, ignoreCase = true) }
            } == true,
            fromCalendar = SkativeCalendar.isCalendarKey(row.authorPubkey),
        )
        event?.copy(
            cancellation = EventCancellations.verifiedCancellation(
                event,
                cancellations.map { it.toDomain() },
                owners.groupBy({ it.spotId }, { it.pubkey.lowercase() }),
            ),
        )
    }

    suspend fun event(address: String): SpotEvent? =
        db.eventDao().byAddress(address)?.let { row ->
            val event = row.toDomain(isOfficial(row), SkativeCalendar.isCalendarKey(row.authorPubkey))
            event?.copy(cancellation = verifiedCancellation(event))
        }

    /**
     * Who cancelled [address], or null (§18i.2).
     *
     * "Only if they are a verified owner of the event's spot **at read time**"
     * -- the same rule, asked here and now rather than remembered from when
     * the attestation arrived. That is what makes the answer the same on every
     * device that checks, and what makes a rider's kind 31000 worth nothing.
     */
    suspend fun cancelledBy(address: String): String? =
        event(address)?.cancellation?.attesterPubkey

    /**
     * Whether this rider may offer to call [address] off (§18i.3).
     *
     * Their own event, or an event at a spot they are a verified owner of.
     * Riders never see the action on anybody else's, which is
     * [EventCancellations.mayCancel] rather than a condition written into a
     * screen, so the rule is testable and is the same in all three places the
     * question is asked.
     */
    fun observeMayCancel(address: String): Flow<Boolean> = combine(
        db.eventDao().observeOne(address),
        db.spotOwnerDao().observeAllOwners(),
    ) { row, owners ->
        val event = row?.toDomain() ?: return@combine false
        EventCancellations.mayCancel(
            event,
            signers.activePubkey.value.orEmpty().lowercase(),
            owners.groupBy({ it.spotId }, { it.pubkey.lowercase() }),
        )
    }

    /** How this rider answered, or null while they have not. */
    fun observeMyAnswer(address: String): Flow<RsvpAnswer?> =
        db.rsvpDao().observeMine(address, signers.activePubkey.value.orEmpty().lowercase())
            .map { row -> row?.let { RsvpAnswer.fromTag(it.status) } }

    /** The head count for one event. */
    fun observeAttendance(address: String): Flow<EventAttendance> =
        db.rsvpDao().observeForEvent(address).map { rows -> rows.tally() }

    /**
     * Who has RSVP'd to one event, whichever way they answered (§35 session
     * 3): "which friends are going" reads this and matches it against the
     * friend list, rather than a query of its own -- an RSVP carries no
     * audience of its own (§18a), so any pubkey that answered is here,
     * friend or stranger.
     */
    fun observeRsvps(address: String): Flow<List<RsvpEntity>> = db.rsvpDao().observeForEvent(address)

    /**
     * The addresses of every event this rider has answered "going" to (§35
     * session 3's "Going" filter).
     *
     * Read off [dev.forgesworn.skative.data.db.RsvpDao.observeAll] rather
     * than one query per event: the Events list is already rebuilt from its
     * own `observeAll`, and a second per-row subscription would be one
     * Flow per event on screen for what is, in total, one rider's answers.
     */
    fun observeMyGoingAddresses(): Flow<Set<String>> {
        val me = signers.activePubkey.value.orEmpty().lowercase()
        return db.rsvpDao().observeAll().map { rows ->
            rows.filter { it.authorPubkey.equals(me, ignoreCase = true) && RsvpAnswer.fromTag(it.status) == RsvpAnswer.GOING }
                .map { it.eventAddress }
                .toSet()
        }
    }

    /** The head count for every event this device holds, keyed by address. */
    fun observeAllAttendance(): Flow<Map<String, EventAttendance>> =
        db.rsvpDao().observeAll().map { rows ->
            rows.groupBy { it.eventAddress }.mapValues { (_, theirs) -> theirs.tally() }
        }

    /**
     * The addresses worth asking a relay about with `#a` -- §13's RSVP filter,
     * and §18i's cancellation filter, which is the same question ("what has
     * anybody said about the events I can see") asked of a different kind.
     */
    suspend fun knownAddresses(limit: Int = RSVP_FILTER_LIMIT): List<String> =
        db.eventDao().addresses(limit)

    // ---- writing ---------------------------------------------------------

    /**
     * Saves the rider's event and queues the kind 31922 or 31923 that says so.
     *
     * Written locally first and marked pending, like every other publish in
     * this app: a rider who announces a jam standing in the car park should
     * see it on their own screen whether or not there is signal.
     */
    suspend fun createEvent(draft: SpotEvent): String {
        val author = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        val id = draft.id.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
        val record = EventWire.toRecord(draft.copy(id = id))
        val event = draft.copy(
            id = id,
            address = record.address(author),
            authorPubkey = author,
            createdAt = now() / 1000,
            pending = true,
        )
        db.eventDao().upsert(
            event.toEntity(
                eventId = null,
                eventJson = record.toUnsigned(event.createdAt).toRumorJson(author).toString(),
                receivedAt = now(),
            ),
        )
        publisher.publishEvent(event.address)
        return event.address
    }

    /**
     * Changes an event the rider announced, and queues the replacement.
     *
     * **Only the author's own, and only here as well as on the button.**
     * `mayCancel` is the wrong question: it admits a verified spot owner over
     * other people's events and the calendar key's, and nobody can republish
     * somebody else's addressable event -- it would be a different address
     * under this rider's key. The calendar key's events are refused a second
     * time on `fromCalendar`, though the rider never holds that key.
     *
     * **The row is the existing event with [edited]'s fields copied over**,
     * not [edited] itself. The form cannot show `series`, `source`, a second
     * link, a price in another currency, a cancellation or the stored time
     * zones, and a row rebuilt from the form would quietly drop every one.
     * `id`, kind and address come from the row, and a kind change is refused:
     * the kind is part of the address, so it would orphan every RSVP and
     * cancellation that points at this one.
     *
     * `createdAt` is strictly newer than the stored copy even inside the same
     * second, because an addressable event is replaced only by a newer one
     * and NIP-01 gives a tie to the lower id.
     */
    suspend fun editEvent(address: String, edited: SpotEvent, removeImage: Boolean = false) {
        val me = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        ingestLock.withLock {
            // In a transaction as well as under the lock: the publisher's own
            // writes take no lock, and a read-compute-write that one can land
            // inside would tie with it on created_at.
            db.withTransaction {
                val row = db.eventDao().byAddress(address)
                    ?: throw IllegalStateException("That event is not on this device.")
                val existing = row.toDomain() ?: throw IllegalStateException("That event's dates will not read.")
                if (!row.authorPubkey.equals(me, ignoreCase = true)) {
                    throw IllegalStateException("Only the host can change an event.")
                }
                if (SkativeCalendar.isCalendarKey(row.authorPubkey)) {
                    throw IllegalStateException("Events from the Skative calendar cannot be changed here.")
                }
                if ((edited.whenIs is EventWhen.OnDates) != (existing.whenIs is EventWhen.OnDates)) {
                    throw IllegalStateException(
                        "To switch between all-day and timed, call this one off and add it again.",
                    )
                }
                val createdAt = nextCreatedAt(now(), row.createdAt)
                val event = existing.copy(
                    title = edited.title,
                    whenIs = edited.whenIs,
                    type = edited.type,
                    sports = edited.sports,
                    audiences = edited.audiences,
                    topic = edited.topic,
                    fundedBy = edited.fundedBy,
                    weatherDependent = edited.weatherDependent,
                    spotId = edited.spotId,
                    // The `a` tag belongs to the spot, so it stays while the spot does.
                    spotAddress = edited.spotAddress
                        ?: existing.spotAddress.takeIf { edited.spotId == existing.spotId },
                    geohash = edited.geohash,
                    // The row's own picture, as it is now: the form may have opened
                    // before an upload landed. Only an explicit Remove clears it.
                    image = if (removeImage) null else existing.image,
                    urls = edited.urls,
                    prices = edited.prices,
                    description = edited.description,
                    createdAt = createdAt,
                    pending = true,
                )
                val record = EventWire.toRecord(event)
                db.eventDao().upsert(
                    event.toEntity(
                        eventId = row.eventId,
                        eventJson = record.toUnsigned(createdAt).toRumorJson(me).toString(),
                        receivedAt = row.receivedAt,
                    ),
                )
            }
        }
        publisher.publishEvent(address)
    }

    /**
     * Answers an event, or changes an answer.
     *
     * One row per rider per event, replaced rather than added to, exactly as
     * the addressable `d` tag does on the wire.
     *
     * **A dependant's answer is kept and never sent (§21c).** An RSVP is a
     * signed public statement that a named person will be at a named place at
     * a named time, and §21c is flat about it: "a child's RSVP is never
     * published". So the row is written -- their own diary is their own, and
     * an app that refused to let them say they were going would be answering
     * a question nobody asked -- and nothing leaves the phone. The caller is
     * told which happened so the screen can say so rather than implying an
     * answer is on its way to the relays that never will be.
     */
    suspend fun rsvp(address: String, answer: RsvpAnswer): RsvpOutcome {
        val author = signers.requirePubkey().lowercase()
        val mayPublish = rsvpPublishing.first()
        // Answering again after taking an answer back: the rider's own word
        // now, so the tombstone of the old one has done its work.
        db.replaceableTombstoneDao().delete(Tombstones.rsvp(address, author))
        db.rsvpDao().upsert(
            RsvpEntity(
                eventAddress = address,
                authorPubkey = author,
                identifier = address,
                status = answer.tagValue,
                note = "",
                createdAt = now() / 1000,
                eventId = null,
                // Not pending when nothing is going to happen to it: `pending`
                // means "on its way out", and an answer that is staying here
                // is not on its way anywhere.
                pending = mayPublish,
            ),
        )
        if (!mayPublish) return RsvpOutcome.KEPT_ON_THIS_PHONE
        publisher.publishRsvp(address)
        return RsvpOutcome.QUEUED
    }

    /**
     * Takes the rider's own event back: the row goes and the relays are asked
     * to drop it.
     *
     * Only ever the rider's own -- a NIP-09 request signed by anybody else is
     * an event a relay is entitled to ignore, and pretending otherwise would
     * put a "deleted" event back on the screen at the next sync.
     */
    suspend fun withdrawEvent(address: String) {
        val me = signers.requirePubkey().lowercase()
        val row = db.eventDao().byAddress(address) ?: return
        if (!row.authorPubkey.equals(me, ignoreCase = true)) return
        // The rider's own answer goes with it. An RSVP to an event that no
        // longer exists is litter on every relay that took it, and a host who
        // calls their jam off has plainly stopped going to it.
        val myRsvp = db.rsvpDao().mine(address, me)
        // One transaction, because half of it is not a state anything here can
        // read: an event gone with its answers still in the table shows the
        // rider "going" to a jam the Events segment can no longer name, and
        // nothing ever comes back to clear them.
        db.withTransaction {
            db.eventDao().delete(address)
            db.rsvpDao().deleteForEvent(address)
            // And any cancellation about it. A "cancelled by the venue" row
            // for an event nothing can name is litter that nothing ever comes
            // back to clear, exactly as a stale RSVP would be.
            db.eventCancellationDao().deleteForEvent(address)
            // Remembered, so a relay that has not had the deletion yet cannot
            // hand the event -- or the answer -- straight back.
            val at = maxOf(now() / 1000, row.createdAt)
            tombstones.record(Tombstones.event(address), at, null)
            if (myRsvp != null) tombstones.record(Tombstones.rsvp(address, me), maxOf(at, myRsvp.createdAt), null)
        }
        publisher.withdrawEvent(address, row.kind, row.eventId)
        myRsvp?.eventId?.let { publisher.withdrawRsvp(address, it) }
    }

    /**
     * Takes back the rider's own answer without touching the event.
     *
     * A rider who said they were going and then decided not to normally
     * *replaces* their answer -- addressable semantics make that one row and
     * one event. This is the other case: they would rather not have answered
     * at all, which only a deletion request can say.
     */
    suspend fun withdrawRsvp(address: String) {
        val me = signers.requirePubkey().lowercase()
        val row = db.rsvpDao().mine(address, me) ?: return
        db.withTransaction {
            db.rsvpDao().delete(address, me)
            tombstones.record(Tombstones.rsvp(address, me), maxOf(now() / 1000, row.createdAt), null)
        }
        row.eventId?.let { publisher.withdrawRsvp(address, it) }
    }

    // ---- the wire --------------------------------------------------------

    /** One kind 31922 or 31923 off a relay. Untrusted: what does not parse is dropped. */
    suspend fun ingestEvent(event: NostrEvent) {
        val record = SkativeEvent.parse(event) ?: return
        if (record.spotId != null && !SpotsRepository.isSafeSpotId(record.spotId!!)) return
        val parsed = EventWire.toEvent(record, event.pubkey, event.createdAt)
        ingestLock.withLock {
            val existing = db.eventDao().byAddress(parsed.address)
            // Addressable: a re-delivery of an older copy is not an edit. The
            // rider's own pending row is the exception -- the relay echoing
            // back what we just published is exactly what fills in its id.
            if (existing != null && !Replaceable.mayReplace(event.createdAt, event.id, existing.createdAt, existing.eventId)) {
                return@withLock
            }
            // Withdrawn by its author: an older copy off a relay that missed
            // the deletion is not the event coming back.
            if (!tombstones.stands(Tombstones.event(parsed.address), event.createdAt, event.id)) return@withLock
            db.eventDao().upsert(
                parsed.toEntity(
                    eventId = event.id,
                    eventJson = event.toCompactJson(),
                    receivedAt = now(),
                ),
            )
        }
    }

    /** One kind 31925 off a relay. */
    suspend fun ingestRsvp(event: NostrEvent) {
        val rsvp = SkativeRsvp.parse(event) ?: return
        ingestLock.withLock {
            val existing = db.rsvpDao().mine(rsvp.eventAddress, event.pubkey.lowercase())
            if (existing != null && !Replaceable.mayReplace(event.createdAt, event.id, existing.createdAt, existing.eventId)) {
                return@withLock
            }
            if (!tombstones.stands(Tombstones.rsvp(rsvp.eventAddress, event.pubkey), event.createdAt, event.id)) return@withLock
            db.rsvpDao().upsert(
                RsvpEntity(
                    eventAddress = rsvp.eventAddress,
                    authorPubkey = event.pubkey.lowercase(),
                    identifier = rsvp.id,
                    status = rsvp.status.tagValue,
                    note = rsvp.note,
                    createdAt = event.createdAt,
                    eventId = event.id,
                    pending = false,
                ),
            )
        }
    }

    /**
     * One kind 31000 off a relay, if it is a cancellation (§18i.2).
     *
     * Stored without asking whether the attester may say it. That check is
     * [EventCancellations.verifiedCancellation]'s, at read time, because a
     * park verifies its claim on its own schedule and an attestation thrown
     * away on arrival could never be believed later. A rider's forgery is
     * kept too, and is shown to nobody.
     */
    suspend fun ingestCancellation(event: NostrEvent) {
        val record = WireCancellation.parse(event) ?: return
        val attester = event.pubkey.lowercase()
        ingestLock.withLock {
            // Addressable, so an older copy of the slot is never news --
            // whichever way it points. A relay replaying last week's
            // revocation after this morning's cancellation used to delete the
            // cancellation, and the event went back to reading as on when the
            // park had just called it off.
            val existing = db.eventCancellationDao().byAttester(record.eventAddress, attester)
            if (existing != null && existing.createdAt > event.createdAt) return@withLock
            // NIP-VA revokes by replacement: `status` = `revoked` in the same
            // slot means the venue put it back on, so the row goes.
            // And the revocation is remembered: with the row simply gone, the
            // next relay to replay the cancellation it answered put the event
            // back to "called off".
            if (record.revoked) {
                db.eventCancellationDao().delete(record.eventAddress, attester)
                tombstones.record(Tombstones.cancellation(record.eventAddress, attester), event.createdAt, event.id)
                return@withLock
            }
            if (!tombstones.stands(Tombstones.cancellation(record.eventAddress, attester), event.createdAt, event.id)) {
                return@withLock
            }
            db.eventCancellationDao().upsert(
                EventCancellationEntity(
                    eventAddress = record.eventAddress,
                    attesterPubkey = attester,
                    reason = record.reason,
                    createdAt = event.createdAt,
                ),
            )
        }
    }

    /**
     * Calls an event off (decisions-v0.2 §18i.2), by whichever of its two
     * paths this rider is entitled to.
     *
     * **Their own event**: republished with `status` = `cancelled`, which
     * §18i chose over a deletion on purpose -- it "keeps the event visible
     * rather than gone", so a rider who already has it on their screen is told
     * it is off instead of watching it disappear. A fresh `created_at`,
     * because an addressable event is only replaced by a newer one.
     *
     * **Somebody else's event at a spot this rider verifiably owns**: a kind
     * 31000 beside it, which never touches the calendar key's signature.
     *
     * **Anything else**: refused here rather than hidden in the UI. §18i.3 --
     * "Riders never cancel" -- is a rule about what may be published, not a
     * rule about which button is drawn.
     */
    suspend fun cancelEvent(address: String, reason: String = "") {
        val me = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        val row = db.eventDao().byAddress(address) ?: throw IllegalStateException("That event is not on this device.")
        val event = row.toDomain() ?: throw IllegalStateException("That event's dates will not read.")
        val ownersBySpot = db.spotOwnerDao().allOwners().groupBy({ it.spotId }, { it.pubkey.lowercase() })
        if (!EventCancellations.mayCancel(event, me, ownersBySpot)) {
            throw IllegalStateException(
                "Only the host, or a verified owner of the spot this is at, can call an event off.",
            )
        }
        val trimmed = reason.trim().takeIf { it.isNotEmpty() }
        if (event.authorPubkey.equals(me, ignoreCase = true)) {
            db.eventDao().upsert(
                row.copy(
                    status = SpotEvent.STATUS_CANCELLED,
                    cancelReason = trimmed,
                    createdAt = nextCreatedAt(now(), row.createdAt),
                    pending = true,
                ),
            )
            publisher.publishEvent(address)
        } else {
            // Written locally first, like every other publish here: the owner
            // who just tapped it should see the listing struck through whether
            // or not there is signal in the car park.
            db.eventCancellationDao().upsert(
                EventCancellationEntity(
                    eventAddress = address,
                    attesterPubkey = me,
                    reason = trimmed,
                    createdAt = now() / 1000,
                ),
            )
            publisher.publishEventCancellation(address, trimmed.orEmpty(), me)
        }
    }

    /**
     * Puts a cancelled event back on (decisions-v0.2 §35 review): the organiser's
     * missing other half of [cancelEvent].
     *
     * Same entitlement, same two paths, run in reverse. A host's own event
     * clears the `status` it was republished with; a verified owner's kind
     * 31000 is revoked by republishing its own slot with `status` = `revoked`
     * (NIP-VA's replacement, not a delete -- see
     * [dev.forgesworn.skative.protocol.EventCancellation.revoked]). Both run
     * when both apply -- an event this rider both hosts and separately
     * attested a cancellation for, one identity acting in both roles -- so
     * "put it back on" undoes everything *this* identity did to call it off.
     *
     * What it cannot undo is somebody *else's* word: a verified co-owner's
     * standing attestation is theirs to take back, not this rider's, exactly
     * as §18i.3 already refuses this rider cancelling somebody else's event.
     */
    suspend fun uncancelEvent(address: String) {
        val me = signers.requirePubkey().lowercase()
        requirePublicPublishing()
        val row = db.eventDao().byAddress(address) ?: throw IllegalStateException("That event is not on this device.")
        val event = row.toDomain() ?: throw IllegalStateException("That event's dates will not read.")
        val ownersBySpot = db.spotOwnerDao().allOwners().groupBy({ it.spotId }, { it.pubkey.lowercase() })
        if (!EventCancellations.mayCancel(event, me, ownersBySpot)) {
            throw IllegalStateException(
                "Only the host, or a verified owner of the spot this is at, can put an event back on.",
            )
        }
        var undidSomething = false
        if (event.authorPubkey.equals(me, ignoreCase = true) &&
            row.status.equals(SpotEvent.STATUS_CANCELLED, ignoreCase = true)
        ) {
            db.eventDao().upsert(
                row.copy(
                    status = null,
                    cancelReason = null,
                    createdAt = nextCreatedAt(now(), row.createdAt),
                    pending = true,
                ),
            )
            publisher.publishEvent(address)
            undidSomething = true
        }
        val myAttestation = db.eventCancellationDao().byAttester(address, me)
        if (myAttestation != null) {
            // Written locally first, like the cancellation it takes back: the
            // owner who just tapped it should see the listing come good
            // whether or not there is signal in the car park.
            // And remembered, as [ingestCancellation] remembers a revocation
            // off a relay: with the row simply gone, a relay that has not had
            // the revocation yet hands the cancellation straight back.
            db.withTransaction {
                db.eventCancellationDao().delete(address, me)
                tombstones.record(
                    Tombstones.cancellation(address, me),
                    maxOf(now() / 1000, myAttestation.createdAt),
                    null,
                )
            }
            publisher.publishEventCancellation(address, myAttestation.reason.orEmpty(), me, revoked = true)
            undidSomething = true
        }
        if (!undidSomething) {
            throw IllegalStateException("This was cancelled by somebody else; only they can put it back on.")
        }
    }

    /** Records that an event of the rider's has actually gone out. */
    suspend fun markPublished(address: String, eventId: String, eventJson: String) {
        val row = db.eventDao().byAddress(address) ?: return
        db.eventDao().upsert(row.copy(eventId = eventId, eventJson = eventJson, pending = false))
    }

    suspend fun markRsvpPublished(address: String, pubkey: String, eventId: String) {
        val row = db.rsvpDao().mine(address, pubkey.lowercase()) ?: return
        db.rsvpDao().upsert(row.copy(eventId = eventId, pending = false))
    }

    // ---- helpers ---------------------------------------------------------

    /**
     * The rows as domain events, each told whether its author owns the spot
     * and whether it came off the aggregator (§18b).
     *
     * One query for the owners rather than one per event: a park with a dozen
     * events would otherwise be a dozen round trips to answer one question
     * about one pubkey. `fromCalendar` costs no query at all -- the calendar
     * key is compiled in -- and is derived here for the same reason `official`
     * is: both are facts about the author, and an event that carried either as
     * a tag would be a claim anybody could make about themselves.
     */
    private fun withOfficial(rows: Flow<List<EventEntity>>): Flow<List<SpotEvent>> = combine(
        rows,
        db.spotOwnerDao().observeAllOwners(),
        db.eventCancellationDao().observeAll(),
    ) { events, owners, cancellations ->
        val ownersBySpot = owners.groupBy({ it.spotId }, { it.pubkey.lowercase() })
        val byEvent = cancellations.map { it.toDomain() }.groupBy { it.eventAddress.lowercase() }
        events.mapNotNull { row ->
            val official = row.spotId?.let { spot ->
                ownersBySpot[spot]?.contains(row.authorPubkey.lowercase())
            } == true
            val event = row.toDomain(official, SkativeCalendar.isCalendarKey(row.authorPubkey))
            event?.copy(
                cancellation = EventCancellations.verifiedCancellation(
                    event,
                    byEvent[row.address.lowercase()].orEmpty(),
                    ownersBySpot,
                ),
            )
        }
    }

    private suspend fun isOfficial(row: EventEntity): Boolean {
        val spotId = row.spotId ?: return false
        return db.spotOwnerDao().forSpot(spotId).any { it.pubkey.equals(row.authorPubkey, ignoreCase = true) }
    }

    /** §18i.2's derive-at-read rule, for the one-shot reads. */
    private suspend fun verifiedCancellation(event: SpotEvent): EventCancellation? {
        val spotId = event.spotId ?: return null
        val owners = db.spotOwnerDao().forSpot(spotId).map { it.pubkey.lowercase() }
        return EventCancellations.verifiedCancellation(
            event,
            db.eventCancellationDao().forEvent(event.address).map { it.toDomain() },
            mapOf(spotId to owners),
        )
    }

    private fun EventCancellationEntity.toDomain(): EventCancellation = EventCancellation(
        eventAddress = eventAddress,
        attesterPubkey = attesterPubkey,
        reason = reason,
        createdAt = createdAt,
    )

    private fun List<RsvpEntity>.tally(): EventAttendance = EventAttendance(
        going = count { it.status == RsvpAnswer.GOING.tagValue },
        maybe = count { it.status == RsvpAnswer.MAYBE.tagValue },
        notGoing = count { it.status == RsvpAnswer.NOT_GOING.tagValue },
    )

    companion object {
        private const val DAY_SECONDS = 24L * 60 * 60

        /** As many event addresses as one `#a` filter should carry. */
        const val RSVP_FILTER_LIMIT: Int = 100

        /** What a dependant is told when a public post is refused (§4, §21c). */
        const val GUARDIAN_CLOSED_MESSAGE: String =
            "Your guardian has not turned on public posting in Signet yet, so this cannot be published."
    }
}
