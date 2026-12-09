package dev.forgesworn.skative.data.db

import dev.forgesworn.skative.core.Claim
import dev.forgesworn.skative.core.Clip
import dev.forgesworn.skative.core.Line
import dev.forgesworn.skative.core.LineSegment
import dev.forgesworn.skative.core.EventCancellation
import dev.forgesworn.skative.core.EventTimes
import dev.forgesworn.skative.core.EventWhen
import dev.forgesworn.skative.core.SpotEvent
import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.protocol.SkativeKinds
import dev.forgesworn.skative.core.Outcome
import dev.forgesworn.skative.core.Session
import dev.forgesworn.skative.core.SessionGrouper
import dev.forgesworn.skative.core.SourceVideo
import dev.forgesworn.skative.core.Train
import dev.forgesworn.skative.core.TrainSegment
import dev.forgesworn.skative.core.TrainSegmentState
import dev.forgesworn.skative.core.Sport
import dev.forgesworn.skative.core.Spot
import dev.forgesworn.skative.core.SpotPrice
import dev.forgesworn.skative.core.SpotSession
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import dev.forgesworn.skative.core.TrickVariantKey
import dev.forgesworn.skative.core.Visibility

/** The storage form of a variant key: `sport|trick|context|sorted,mods`. */
fun TrickVariantKey.storageKey(): String =
    listOf(sport.id, trickId, contextId, modifierIds.joinToString(",")).joinToString("|")

fun Claim.toEntity(): ClaimEntity {
    val key = variantKey
    return ClaimEntity(
        id = id,
        sport = sport.id,
        trickId = trickId,
        contextId = contextId,
        modifierIds = key.modifierIds.joinToString(","),
        variantKey = key.storageKey(),
        label = label,
        clipId = clipId,
        sessionId = sessionId,
        performedAt = performedAt,
        // Fixed the first time the claim is written, in the zone the rider is
        // in when they make it; every later write carries the stored one.
        performedDate = performedDate ?: SessionGrouper.localDate(performedAt),
        claimedAt = claimedAt,
        publishedAt = publishedAt,
        visibility = visibility.name,
        spotId = spotId,
        filmedByPubkey = filmedByPubkey,
        caption = caption,
        outcome = outcome.name,
        showSpotPublicly = showSpotPublicly,
        notForU18 = notForU18,
        postToNostrFeed = postToNostrFeed,
        trainId = trainId,
        offerId = offerId,
        lineId = lineId,
        brandIds = brandIds.joinToString(","),
    )
}

/**
 * A claim row as the app's own model, or null if this build cannot read it.
 *
 * Read defensively, because a `claims` row is not necessarily one this build
 * wrote: `ScrapbookZip`'s own doc says an incoming zip "need not be one
 * Skative wrote", and a manifest's `sport`, `visibility` and `outcome` are
 * plain strings. `valueOf` and `Sport.fromId` throw on anything they have not
 * heard of, so one hand-edited row used to take down every read of the whole
 * table -- the Bag, the Timeline and the player -- with no way to delete it
 * from inside the app.
 *
 * The two the row can survive without fall back, as §20a's storage note
 * always said they did: an unknown outcome is LANDED, an unknown visibility is
 * PRIVATE, which is the safe way round for a privacy setting. A sport it does
 * not know is not a fallback -- there is no honest answer -- so the row is
 * skipped, and [RestorePlan] refuses to insert one in the first place.
 */
fun ClaimEntity.toDomainOrNull(): Claim? {
    val readSport = Sport.fromIdOrNull(sport) ?: return null
    return Claim(
        id = id,
        sport = readSport,
        trickId = trickId,
        contextId = contextId,
        modifierIds = splitModifiers(modifierIds),
        label = label,
        clipId = clipId,
        sessionId = sessionId,
        performedAt = performedAt,
        performedDate = performedDate,
        claimedAt = claimedAt,
        publishedAt = publishedAt,
        visibility = Visibility.entries.firstOrNull { it.name == visibility } ?: Visibility.PRIVATE,
        spotId = spotId,
        filmedByPubkey = filmedByPubkey,
        caption = caption,
        outcome = Outcome.entries.firstOrNull { it.name == outcome } ?: Outcome.LANDED,
        showSpotPublicly = showSpotPublicly,
        notForU18 = notForU18,
        postToNostrFeed = postToNostrFeed,
        trainId = trainId,
        offerId = offerId,
        lineId = lineId,
        brandIds = splitModifiers(brandIds),
    )
}

/**
 * The same, for a row this app itself just wrote.
 *
 * [Sport.fromId] to [Sport.fromIdOrNull]'s [toDomainOrNull]: anything reading
 * a row that came off the wire or out of a zip asks the nullable one.
 */
fun ClaimEntity.toDomain(): Claim =
    toDomainOrNull() ?: error("a claim row this build cannot read: sport=$sport")

/**
 * A train and its segments, both ways (decisions-v0.2 §15).
 *
 * The state is stored as its own name and read back defensively: a row written
 * by a later version of the app with a state this one has never heard of is
 * shown as OWN rather than crashing the screen -- the same forgiveness the
 * spot vocabulary gets, for the same reason.
 */
fun Train.toEntity(): TrainEntity = TrainEntity(
    id = id,
    sourceVideoId = sourceVideoId,
    sport = sport.id,
    spotId = spotId,
    contextId = contextId,
    sessionId = sessionId,
    createdAt = createdAt,
    clipId = clipId,
    visibility = visibility.name,
    publishedAt = publishedAt,
    videoEventId = videoEventId,
    videoKind = videoKind,
    brandIds = brandIds.joinToString(","),
    rotation = rotation,
)

fun TrainEntity.toDomain(): Train = Train(
    id = id,
    sourceVideoId = sourceVideoId,
    // Unknown sports are refused at the door by [RestorePlan], because there
    // is no honest fallback for one -- see [toDomainOrNull].
    sport = Sport.fromId(sport),
    spotId = spotId,
    contextId = contextId,
    sessionId = sessionId,
    createdAt = createdAt,
    clipId = clipId,
    visibility = Visibility.entries.firstOrNull { it.name == visibility } ?: Visibility.PRIVATE,
    publishedAt = publishedAt,
    videoEventId = videoEventId,
    videoKind = videoKind,
    brandIds = splitModifiers(brandIds),
    rotation = rotation,
)

/**
 * A line and its segments, both ways (decisions-v0.2 §25o). The segments are
 * written by their own mapper because they are their own table; reading puts
 * them back in time order, which is the line's order.
 */
fun Line.toEntity(): LineEntity = LineEntity(
    id = id,
    sport = sport.id,
    sourceVideoId = sourceVideoId,
    spotId = spotId,
    sessionId = sessionId,
    createdAt = createdAt,
    rotation = rotation,
)

fun LineSegment.toEntity(lineId: String): LineSegmentEntity = LineSegmentEntity(
    id = id,
    lineId = lineId,
    idx = index,
    startMs = startMs,
    endMs = endMs,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds.distinct().sorted().joinToString(","),
    outcome = outcome.name,
    claimId = claimId,
    clipId = clipId,
    lastError = lastError,
)

fun LineSegmentEntity.toDomain(): LineSegment = LineSegment(
    id = id,
    index = idx,
    startMs = startMs,
    endMs = endMs,
    trickId = trickId,
    contextId = contextId,
    modifierIds = splitModifiers(modifierIds),
    outcome = runCatching { Outcome.valueOf(outcome) }.getOrDefault(Outcome.LANDED),
    claimId = claimId,
    clipId = clipId,
    lastError = lastError,
)

/** Null for a line whose sport this build does not know, as [toDomainOrNull] is for a claim. */
fun LineWithSegments.toDomainOrNull(): Line? {
    val readSport = Sport.fromIdOrNull(line.sport) ?: return null
    return Line(
        id = line.id,
        sport = readSport,
        sourceVideoId = line.sourceVideoId,
        spotId = line.spotId,
        sessionId = line.sessionId,
        createdAt = line.createdAt,
        segments = segments.map { it.toDomain() }
            .sortedWith(compareBy({ it.startMs }, { it.endMs }, { it.index }, { it.id })),
        rotation = line.rotation,
    )
}

fun TrainSegment.toEntity(): TrainSegmentEntity = TrainSegmentEntity(
    id = id,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    riderPubkey = riderPubkey,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds.distinct().sorted().joinToString(","),
    outcome = outcome.name,
    state = state.name,
    claimId = claimId,
    offerId = offerId,
    offerContentHash = offerContentHash,
    acceptedContentHash = acceptedContentHash,
    offerBlobUrl = offerBlobUrl,
    offerBlobHash = offerBlobHash,
    offerStickerUrl = offerStickerUrl,
    offerStickerHash = offerStickerHash,
    offerContentKeyHex = offerContentKeyHex,
    offerClipSha256 = offerClipSha256,
    clipId = clipId,
    claimAddress = claimAddress,
    lastError = lastError,
)

fun TrainSegmentEntity.toDomain(): TrainSegment = TrainSegment(
    id = id,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    riderPubkey = riderPubkey,
    trickId = trickId,
    contextId = contextId,
    modifierIds = splitModifiers(modifierIds),
    outcome = runCatching { Outcome.valueOf(outcome) }.getOrDefault(Outcome.LANDED),
    state = TrainSegmentState.entries.firstOrNull { it.name == state } ?: TrainSegmentState.OWN,
    claimId = claimId,
    offerId = offerId,
    offerContentHash = offerContentHash,
    acceptedContentHash = acceptedContentHash,
    offerBlobUrl = offerBlobUrl,
    offerBlobHash = offerBlobHash,
    offerStickerUrl = offerStickerUrl,
    offerStickerHash = offerStickerHash,
    offerContentKeyHex = offerContentKeyHex,
    offerClipSha256 = offerClipSha256,
    clipId = clipId,
    claimAddress = claimAddress,
    lastError = lastError,
)

fun splitModifiers(joined: String): List<String> =
    joined.split(",").filter { it.isNotBlank() }

fun Clip.toEntity(): ClipEntity = ClipEntity(
    id = id,
    sourceVideoId = sourceVideoId,
    trimStartMs = trimStartMs,
    trimEndMs = trimEndMs,
    filePath = filePath,
    thumbnailPath = thumbnailPath,
    stickerFrameMs = stickerFrameMs,
    stickerCropX = stickerCropX,
    stickerCropY = stickerCropY,
    stickerCropSize = stickerCropSize,
    sha256 = sha256,
    createdAt = createdAt,
    width = width,
    height = height,
    rotation = rotation,
    fileStartMs = fileStartMs,
    chapters = chapters,
    sourceBlobSha256 = sourceBlobSha256,
)

fun ClipEntity.toDomain(): Clip = Clip(
    id = id,
    sourceVideoId = sourceVideoId,
    trimStartMs = trimStartMs,
    trimEndMs = trimEndMs,
    filePath = filePath,
    thumbnailPath = thumbnailPath,
    stickerFrameMs = stickerFrameMs,
    stickerCropX = stickerCropX,
    stickerCropY = stickerCropY,
    stickerCropSize = stickerCropSize,
    sha256 = sha256,
    createdAt = createdAt,
    width = width,
    height = height,
    rotation = rotation,
    fileStartMs = fileStartMs,
    chapters = chapters,
    sourceBlobSha256 = sourceBlobSha256,
)

fun SourceVideo.toEntity(): SourceVideoEntity = SourceVideoEntity(
    id = id,
    sha256 = sha256,
    capturedAt = capturedAt,
    durationMs = durationMs,
    width = width,
    height = height,
    deviceMake = deviceMake,
    deviceModel = deviceModel,
    contentUri = contentUri,
    origin = origin,
)

fun SourceVideoEntity.toDomain(): SourceVideo = SourceVideo(
    id = id,
    sha256 = sha256,
    capturedAt = capturedAt,
    durationMs = durationMs,
    width = width,
    height = height,
    deviceMake = deviceMake,
    deviceModel = deviceModel,
    contentUri = contentUri,
    origin = origin,
)

fun Session.toEntity(): SessionEntity = SessionEntity(
    id = id,
    date = date,
    spotId = spotId,
    spotName = spotName,
    createdAt = createdAt,
)

fun SessionEntity.toDomain(): Session = Session(
    id = id,
    date = date,
    spotId = spotId,
    spotName = spotName,
    createdAt = createdAt,
)

/**
 * [seedVersion] and [editedLocally] are storage concerns, not domain ones: the
 * domain [Spot] does not know or care which asset file it came from, so a
 * caller that is rewriting a row has to say what they should become. The
 * defaults preserve the "the rider made this" case, which is every call from
 * the UI.
 */
fun Spot.toEntity(seedVersion: Int? = null, editedLocally: Boolean = false): SpotEntity = SpotEntity(
    id = id,
    name = name,
    geohash = geohash,
    precision = precision,
    kind = kind,
    latitude = latitude,
    longitude = longitude,
    sports = sports.joinToString(","),
    features = features.joinToString(","),
    surface = surface,
    areaM2 = areaM2,
    indoor = indoor,
    lit = lit,
    access = access,
    hours = hours,
    tz = tz,
    website = website,
    description = description,
    status = status,
    source = source,
    sourceRef = sourceRef,
    prices = encodeSpotPrices(prices),
    sessions = encodeSpotSessions(sessions),
    calendarUrl = calendarUrl,
    phone = phone,
    brands = brands,
    carries = carries.joinToString(","),
    onlineOnly = onlineOnly,
    builtBy = builtBy.joinToString(","),
    builtYear = builtYear,
    formats = formats.joinToString(","),
    minRiders = minRiders,
    ages = ages.joinToString(","),
    covers = covers.joinToString(","),
    updatedAt = updatedAt,
    updatedBy = updatedBy,
    seedVersion = seedVersion,
    editedLocally = editedLocally,
)

fun SpotEntity.toDomain(photos: List<String> = emptyList()): Spot = Spot(
    id = id,
    name = name,
    geohash = geohash,
    precision = precision,
    kind = kind,
    latitude = latitude,
    longitude = longitude,
    sports = splitModifiers(sports),
    features = splitModifiers(features),
    surface = surface,
    areaM2 = areaM2,
    indoor = indoor,
    lit = lit,
    access = access,
    hours = hours,
    tz = tz,
    website = website,
    description = description,
    photos = photos,
    status = status,
    source = source,
    sourceRef = sourceRef,
    prices = decodeSpotPrices(prices),
    sessions = decodeSpotSessions(sessions),
    calendarUrl = calendarUrl,
    phone = phone,
    brands = brands,
    carries = splitModifiers(carries),
    onlineOnly = onlineOnly,
    builtBy = splitModifiers(builtBy),
    builtYear = builtYear,
    formats = splitModifiers(formats),
    minRiders = minRiders,
    ages = splitModifiers(ages),
    covers = splitModifiers(covers),
    updatedAt = updatedAt,
    updatedBy = updatedBy,
)

/**
 * A calendar event's row as the domain type, and back (decisions-v0.2 §13).
 *
 * The schedule is stored twice on purpose: [EventEntity.startText] is the
 * `start` tag *verbatim*, which is the only thing that can rebuild the right
 * [EventWhen] without guessing, and [EventEntity.startsAt] is the derived sort
 * key SQLite orders on. Writing only the key would lose the difference between
 * "Saturday" and "Saturday at midnight UTC", which is the whole distinction
 * NIP-52 draws.
 */
fun SpotEvent.toEntity(
    eventId: String?,
    eventJson: String,
    receivedAt: Long,
): EventEntity {
    val schedule = whenIs
    return EventEntity(
        address = address,
        eventId = eventId,
        eventJson = eventJson,
        authorPubkey = authorPubkey.lowercase(),
        identifier = id,
        kind = if (schedule is EventWhen.OnDates) SkativeKinds.EVENT_DATE else SkativeKinds.EVENT_TIME,
        title = title,
        summary = summary,
        description = description,
        image = image,
        location = location,
        startText = when (schedule) {
            is EventWhen.OnDates -> schedule.start.toString()
            is EventWhen.AtTimes -> schedule.start.epochSecond.toString()
        },
        endText = when (schedule) {
            is EventWhen.OnDates -> schedule.end?.toString()
            is EventWhen.AtTimes -> schedule.end?.epochSecond?.toString()
        },
        startTzid = (schedule as? EventWhen.AtTimes)?.startZone,
        endTzid = (schedule as? EventWhen.AtTimes)?.endZone,
        startsAt = EventTimes.sortKey(schedule),
        endsAt = EventTimes.endSortKey(schedule),
        type = type,
        sports = sports.joinToString(","),
        spotId = spotId,
        spotAddress = spotAddress,
        geohash = geohash,
        urls = urls.joinToString("\n"),
        prices = encodeSpotPrices(prices),
        // Commas stripped, not escaped: this column is comma-joined like
        // `sports` and lives under the same rule, and a comma in a value
        // would come back out of [splitModifiers] as two. §18a's vocabulary
        // has no commas in it, so nothing real is lost -- and the record as
        // it arrived is still in `eventJson` either way.
        audiences = audiences.joinToString(",") { it.replace(",", "") },
        source = source,
        series = series,
        topic = topic,
        fundedBy = fundedBy,
        weatherDependent = weatherDependent,
        status = status,
        cancelReason = statusReason,
        createdAt = createdAt,
        receivedAt = receivedAt,
        pending = pending,
    )
}

/**
 * The row back as a [SpotEvent].
 *
 * A row whose stored `startText` will not parse is dropped rather than shown
 * on some default day: an event on the wrong date is worse than an event
 * nobody can see, because somebody would turn up.
 */
fun EventEntity.toDomain(
    official: Boolean = false,
    fromCalendar: Boolean = false,
    /**
     * The verified owner's cancellation for this event, already checked
     * (§18i.2). Derived by the repository against `spot_owners`, never read
     * off the row: a cancellation stored beside an event would be a claim
     * anybody could make about anybody's jam.
     */
    cancellation: EventCancellation? = null,
): SpotEvent? {
    val schedule = runCatching {
        if (kind == SkativeKinds.EVENT_DATE) {
            EventWhen.OnDates(java.time.LocalDate.parse(startText), endText?.let { java.time.LocalDate.parse(it) })
        } else {
            EventWhen.AtTimes(
                start = java.time.Instant.ofEpochSecond(startText.toLong()),
                end = endText?.toLongOrNull()?.let { java.time.Instant.ofEpochSecond(it) },
                startZone = startTzid,
                endZone = endTzid,
            )
        }
    }.getOrNull() ?: return null
    return SpotEvent(
        address = address,
        id = identifier,
        authorPubkey = authorPubkey,
        title = title,
        whenIs = schedule,
        type = type,
        sports = splitModifiers(sports),
        spotId = spotId,
        spotAddress = spotAddress,
        geohash = geohash,
        location = location,
        summary = summary,
        image = image,
        urls = urls.split('\n').filter { it.isNotBlank() },
        prices = decodeSpotPrices(prices),
        audiences = splitModifiers(audiences),
        source = source,
        series = series,
        topic = topic,
        fundedBy = fundedBy,
        weatherDependent = weatherDependent,
        description = description,
        createdAt = createdAt,
        pending = pending,
        official = official,
        fromCalendar = fromCalendar,
        status = status,
        statusReason = cancelReason,
        cancellation = cancellation,
    )
}

/**
 * Prices and sessions as one JSON column each.
 *
 * A column that will not parse reads back as an empty list rather than
 * throwing: the alternative is a spot row that cannot be shown at all because
 * one optional field was written by a version of the app that is not this one.
 */
private val spotJson = Json { ignoreUnknownKeys = true }

fun encodeSpotPrices(prices: List<SpotPrice>): String? =
    prices.takeIf { it.isNotEmpty() }?.let { spotJson.encodeToString(ListSerializer(SpotPrice.serializer()), it) }

fun decodeSpotPrices(stored: String?): List<SpotPrice> =
    stored?.takeIf { it.isNotBlank() }
        ?.let { runCatching { spotJson.decodeFromString(ListSerializer(SpotPrice.serializer()), it) }.getOrNull() }
        .orEmpty()

fun encodeSpotSessions(sessions: List<SpotSession>): String? =
    sessions.takeIf { it.isNotEmpty() }?.let { spotJson.encodeToString(ListSerializer(SpotSession.serializer()), it) }

fun decodeSpotSessions(stored: String?): List<SpotSession> =
    stored?.takeIf { it.isNotBlank() }
        ?.let { runCatching { spotJson.decodeFromString(ListSerializer(SpotSession.serializer()), it) }.getOrNull() }
        .orEmpty()

/**
 * The outcome a cached feed row carries (§20a).
 *
 * An extension rather than a member of [PublicFeedEntity], because the Room
 * entities deliberately import nothing but Room: they are rows, stored as
 * strings, and the vocabulary that reads them lives out here.
 */
fun PublicFeedEntity.outcome(): ClaimOutcome = ClaimOutcome.fromTag(outcome) ?: ClaimOutcome.LANDED

/** Whether the Fails & Bails chip keeps this row: a bail or a fail (§30: not a sketchy). */
fun PublicFeedEntity.isNotLanded(): Boolean = outcome() == ClaimOutcome.BAIL || outcome() == ClaimOutcome.FAIL
