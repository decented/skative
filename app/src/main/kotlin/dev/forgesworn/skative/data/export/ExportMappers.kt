package dev.forgesworn.skative.data.export

import dev.forgesworn.skative.protocol.ClaimOutcome
import dev.forgesworn.skative.data.db.ClaimEntity
import dev.forgesworn.skative.data.db.ClipEntity
import dev.forgesworn.skative.data.db.ClipOfferEntity
import dev.forgesworn.skative.data.db.LineEntity
import dev.forgesworn.skative.data.db.LineSegmentEntity
import dev.forgesworn.skative.data.db.DeletedGameEntity
import dev.forgesworn.skative.data.db.TutorialLinkEntity
import dev.forgesworn.skative.data.db.TutorialVideoEntity
import dev.forgesworn.skative.data.db.FriendEntity
import dev.forgesworn.skative.data.db.GameAngleRequestEntity
import dev.forgesworn.skative.data.db.GameBagEntity
import dev.forgesworn.skative.data.db.GameEntity
import dev.forgesworn.skative.data.db.GameMoveEntity
import dev.forgesworn.skative.data.db.RemoteClaimEntity
import dev.forgesworn.skative.data.db.RemoteTrainEntity
import dev.forgesworn.skative.data.db.SessionAttendeeEntity
import dev.forgesworn.skative.data.db.SessionEntity
import dev.forgesworn.skative.data.db.SourceVideoEntity
import dev.forgesworn.skative.data.db.SponsorshipEntity
import dev.forgesworn.skative.data.db.SpotEntity
import dev.forgesworn.skative.data.db.TrainEntity
import dev.forgesworn.skative.data.db.TrainSegmentEntity
import dev.forgesworn.skative.data.db.TrickGoalEntity
import dev.forgesworn.skative.data.db.VouchEntity
import dev.forgesworn.skative.media.MediaStorage

fun SourceVideoEntity.toManifest(): ManifestSourceVideo = ManifestSourceVideo(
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

fun ManifestSourceVideo.toEntity(): SourceVideoEntity = SourceVideoEntity(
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

fun ClipEntity.toManifest(): ManifestClip = ManifestClip(
    id = id,
    sourceVideoId = sourceVideoId,
    trimStartMs = trimStartMs,
    trimEndMs = trimEndMs,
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

/** Paths are re-derived for this install's [MediaStorage] rather than trusting the exporting device's. */
fun ManifestClip.toEntity(mediaStorage: MediaStorage): ClipEntity = ClipEntity(
    id = id,
    sourceVideoId = sourceVideoId,
    trimStartMs = trimStartMs,
    trimEndMs = trimEndMs,
    filePath = mediaStorage.clipFile(id).absolutePath,
    thumbnailPath = mediaStorage.thumbFile(id).absolutePath,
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

fun SessionEntity.toManifest(): ManifestSession = ManifestSession(
    id = id,
    date = date,
    spotId = spotId,
    spotName = spotName,
    createdAt = createdAt,
)

fun ManifestSession.toEntity(): SessionEntity = SessionEntity(
    id = id,
    date = date,
    spotId = spotId,
    spotName = spotName,
    createdAt = createdAt,
)

/**
 * The whole spot row, not the four columns it used to be.
 *
 * A restore that rebuilt a spot from defaults gave the rider back a park at no
 * location with no opening hours -- and `editedLocally = false`, which is the
 * one that bites twice: the next seed upgrade would then treat the rider's own
 * spot as a row it was free to overwrite.
 */
fun SpotEntity.toManifest(): ManifestSpot = ManifestSpot(
    id = id,
    name = name,
    geohash = geohash,
    precision = precision,
    kind = kind,
    latitude = latitude,
    longitude = longitude,
    sports = sports,
    features = features,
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
    prices = prices,
    sessions = sessions,
    calendarUrl = calendarUrl,
    phone = phone,
    brands = brands,
    carries = carries,
    onlineOnly = onlineOnly,
    builtBy = builtBy,
    formats = formats,
    minRiders = minRiders,
    ages = ages,
    covers = covers,
    builtYear = builtYear,
    updatedAt = updatedAt,
    updatedBy = updatedBy,
    seedVersion = seedVersion,
    editedLocally = editedLocally,
)

fun ManifestSpot.toEntity(): SpotEntity = SpotEntity(
    id = id,
    name = name,
    geohash = geohash,
    precision = precision,
    kind = kind,
    latitude = latitude,
    longitude = longitude,
    sports = sports,
    features = features,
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
    prices = prices,
    sessions = sessions,
    calendarUrl = calendarUrl,
    phone = phone,
    brands = brands,
    carries = carries,
    onlineOnly = onlineOnly,
    builtBy = builtBy,
    formats = formats,
    minRiders = minRiders,
    ages = ages,
    covers = covers,
    builtYear = builtYear,
    updatedAt = updatedAt,
    updatedBy = updatedBy,
    seedVersion = seedVersion,
    editedLocally = editedLocally,
)

fun ClaimEntity.toManifest(): ManifestClaim = ManifestClaim(
    id = id,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    variantKey = variantKey,
    label = label,
    clipId = clipId,
    sessionId = sessionId,
    performedAt = performedAt,
    claimedAt = claimedAt,
    publishedAt = publishedAt,
    visibility = visibility,
    spotId = spotId,
    filmedByPubkey = filmedByPubkey,
    caption = caption,
    outcome = outcome,
    performedDate = performedDate,
    nostrEventJson = nostrEventJson,
    nostrEventId = nostrEventId,
    blobSha256 = blobSha256,
    blobUrl = blobUrl,
    stickerUrl = stickerUrl,
    showSpotPublicly = showSpotPublicly,
    notForU18 = notForU18,
    postToNostrFeed = postToNostrFeed,
    trainId = trainId,
    offerId = offerId,
    lineId = lineId,
    videoEventId = videoEventId,
    noteEventId = noteEventId,
    videoKind = videoKind,
    contentKeyHex = contentKeyHex,
    publishedClipSha256 = publishedClipSha256,
    brandIds = brandIds,
    blobServer = blobServer,
    stickerServer = stickerServer,
    videoEventJson = videoEventJson,
    noteEventJson = noteEventJson,
    sharedWith = sharedWith,
)

fun ManifestClaim.toEntity(): ClaimEntity = ClaimEntity(
    id = id,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    variantKey = variantKey,
    label = label,
    clipId = clipId,
    sessionId = sessionId,
    performedAt = performedAt,
    claimedAt = claimedAt,
    publishedAt = publishedAt,
    visibility = visibility,
    spotId = spotId,
    filmedByPubkey = filmedByPubkey,
    caption = caption,
    outcome = outcome,
    performedDate = performedDate,
    nostrEventJson = nostrEventJson,
    nostrEventId = nostrEventId,
    blobSha256 = blobSha256,
    blobUrl = blobUrl,
    stickerUrl = stickerUrl,
    showSpotPublicly = showSpotPublicly,
    notForU18 = notForU18,
    postToNostrFeed = postToNostrFeed,
    trainId = trainId,
    offerId = offerId,
    lineId = lineId,
    videoEventId = videoEventId,
    noteEventId = noteEventId,
    videoKind = videoKind,
    contentKeyHex = contentKeyHex,
    publishedClipSha256 = publishedClipSha256,
    brandIds = brandIds,
    blobServer = blobServer,
    stickerServer = stickerServer,
    videoEventJson = videoEventJson,
    noteEventJson = noteEventJson,
    sharedWith = sharedWith,
)

fun TrainEntity.toManifest(): ManifestTrain = ManifestTrain(
    id = id,
    sourceVideoId = sourceVideoId,
    sport = sport,
    spotId = spotId,
    contextId = contextId,
    sessionId = sessionId,
    createdAt = createdAt,
    clipId = clipId,
    visibility = visibility,
    publishedAt = publishedAt,
    videoEventId = videoEventId,
    videoKind = videoKind,
    brandIds = brandIds,
    blobUrl = blobUrl,
    blobHash = blobHash,
    contentKeyHex = contentKeyHex,
    stickerUrl = stickerUrl,
    stickerHash = stickerHash,
    publishedClipSha256 = publishedClipSha256,
    rotation = rotation,
    blobServer = blobServer,
    stickerServer = stickerServer,
    videoEventJson = videoEventJson,
    sharedWith = sharedWith,
)

fun ManifestTrain.toEntity(): TrainEntity = TrainEntity(
    id = id,
    sourceVideoId = sourceVideoId,
    sport = sport,
    spotId = spotId,
    contextId = contextId,
    sessionId = sessionId,
    createdAt = createdAt,
    clipId = clipId,
    visibility = visibility,
    publishedAt = publishedAt,
    videoEventId = videoEventId,
    videoKind = videoKind,
    brandIds = brandIds,
    blobUrl = blobUrl,
    blobHash = blobHash,
    contentKeyHex = contentKeyHex,
    stickerUrl = stickerUrl,
    stickerHash = stickerHash,
    publishedClipSha256 = publishedClipSha256,
    rotation = rotation,
    blobServer = blobServer,
    stickerServer = stickerServer,
    videoEventJson = videoEventJson,
    sharedWith = sharedWith,
)

fun LineEntity.toManifest(): ManifestLine = ManifestLine(
    id = id,
    sport = sport,
    sourceVideoId = sourceVideoId,
    spotId = spotId,
    sessionId = sessionId,
    createdAt = createdAt,
    rotation = rotation,
)

fun ManifestLine.toEntity(): LineEntity = LineEntity(
    id = id,
    sport = sport,
    sourceVideoId = sourceVideoId,
    spotId = spotId,
    sessionId = sessionId,
    createdAt = createdAt,
    rotation = rotation,
)

fun LineSegmentEntity.toManifest(): ManifestLineSegment = ManifestLineSegment(
    id = id,
    lineId = lineId,
    index = idx,
    startMs = startMs,
    endMs = endMs,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    outcome = outcome,
    claimId = claimId,
    clipId = clipId,
    lastError = lastError,
)

fun ManifestLineSegment.toEntity(): LineSegmentEntity = LineSegmentEntity(
    id = id,
    lineId = lineId,
    idx = index,
    startMs = startMs,
    endMs = endMs,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    outcome = outcome,
    claimId = claimId,
    clipId = clipId,
    lastError = lastError,
)

fun TrainSegmentEntity.toManifest(): ManifestTrainSegment = ManifestTrainSegment(
    id = id,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    riderPubkey = riderPubkey,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    outcome = outcome,
    state = state,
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

fun ManifestTrainSegment.toEntity(): TrainSegmentEntity = TrainSegmentEntity(
    id = id,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    riderPubkey = riderPubkey,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    outcome = outcome,
    state = state,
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

// ---- the game of SKATE by post (decisions-v0.2 §19) -------------------------

fun GameEntity.toManifest(): ManifestGame = ManifestGame(
    id = id,
    challengerPubkey = challengerPubkey,
    opponentPubkey = opponentPubkey,
    sport = sport,
    letters = letters,
    tries = tries,
    mode = mode,
    note = note,
    createdAt = createdAt,
    receivedAt = receivedAt,
    mine = mine,
    hidden = hidden,
    leftByPubkey = leftByPubkey,
    pick = pick,
)

fun ManifestGame.toEntity(): GameEntity = GameEntity(
    id = id,
    challengerPubkey = challengerPubkey,
    opponentPubkey = opponentPubkey,
    sport = sport,
    letters = letters,
    tries = tries,
    mode = mode,
    note = note,
    createdAt = createdAt,
    receivedAt = receivedAt,
    mine = mine,
    hidden = hidden,
    leftByPubkey = leftByPubkey,
    pick = pick,
)

fun GameMoveEntity.toManifest(): ManifestGameMove = ManifestGameMove(
    gameId = gameId,
    claimAddress = claimAddress,
    moveIndex = moveIndex,
    riderPubkey = riderPubkey,
    role = role,
    mode = mode,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    outcome = outcome,
    capturedAt = capturedAt,
    createdAt = createdAt,
    claimId = claimId,
    contentHash = contentHash,
    vouched = vouched,
    clipHash = clipHash,
    blobSha256 = blobSha256,
    blobUrl = blobUrl,
    stickerUrl = stickerUrl,
    contentKeyHex = contentKeyHex,
    publishedClipSha256 = publishedClipSha256,
    blobServer = blobServer,
    stickerServer = stickerServer,
)

fun ManifestGameMove.toEntity(): GameMoveEntity = GameMoveEntity(
    gameId = gameId,
    claimAddress = claimAddress,
    moveIndex = moveIndex,
    riderPubkey = riderPubkey,
    role = role,
    mode = mode,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    outcome = outcome,
    capturedAt = capturedAt,
    createdAt = createdAt,
    claimId = claimId,
    contentHash = contentHash,
    vouched = vouched,
    clipHash = clipHash,
    blobSha256 = blobSha256,
    blobUrl = blobUrl,
    stickerUrl = stickerUrl,
    contentKeyHex = contentKeyHex,
    publishedClipSha256 = publishedClipSha256,
    blobServer = blobServer,
    stickerServer = stickerServer,
)

fun GameBagEntity.toManifest(): ManifestGameBag = ManifestGameBag(
    gameId = gameId,
    ownerPubkey = ownerPubkey,
    variantsJson = variantsJson,
    createdAt = createdAt,
    receivedAt = receivedAt,
    beforeFirstMove = beforeFirstMove,
)

fun ManifestGameBag.toEntity(): GameBagEntity = GameBagEntity(
    gameId = gameId,
    ownerPubkey = ownerPubkey,
    variantsJson = variantsJson,
    createdAt = createdAt,
    receivedAt = receivedAt,
    beforeFirstMove = beforeFirstMove,
)

fun GameAngleRequestEntity.toManifest(): ManifestGameAngleRequest = ManifestGameAngleRequest(
    gameId = gameId,
    moveIndex = moveIndex,
    askerPubkey = askerPubkey,
    note = note,
    createdAt = createdAt,
)

fun ManifestGameAngleRequest.toEntity(): GameAngleRequestEntity = GameAngleRequestEntity(
    gameId = gameId,
    moveIndex = moveIndex,
    askerPubkey = askerPubkey,
    note = note,
    createdAt = createdAt,
)

fun TrickGoalEntity.toManifest(): ManifestGoal = ManifestGoal(
    id = id,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    createdAt = createdAt,
)

fun ManifestGoal.toEntity(): TrickGoalEntity = TrickGoalEntity(
    id = id,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    createdAt = createdAt,
)

// ---- the friends door (decisions-v0.2 §5, §17) ------------------------------

fun FriendEntity.toManifest(): ManifestFriend = ManifestFriend(
    pubkey = pubkey,
    name = name,
    nip05 = nip05,
    addedAt = addedAt,
    source = source,
    sharedSecret = sharedSecret,
    removedAt = removedAt,
    localName = localName,
)

fun ManifestFriend.toEntity(): FriendEntity = FriendEntity(
    pubkey = pubkey,
    name = name,
    nip05 = nip05,
    addedAt = addedAt,
    source = source,
    sharedSecret = sharedSecret,
    removedAt = removedAt,
    localName = localName,
)

fun RemoteTrainEntity.toManifest(): ManifestRemoteTrain = ManifestRemoteTrain(
    id = id,
    authorPubkey = authorPubkey,
    title = title,
    sports = sports,
    clipUrl = clipUrl,
    clipHash = clipHash,
    imageUrl = imageUrl,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    durationSeconds = durationSeconds,
    brandIds = brandIds,
    eventJson = eventJson,
    createdAt = createdAt,
    receivedAt = receivedAt,
    chapters = chapters,
)

fun ManifestRemoteTrain.toEntity(): RemoteTrainEntity = RemoteTrainEntity(
    id = id,
    authorPubkey = authorPubkey,
    title = title,
    sports = sports,
    clipUrl = clipUrl,
    clipHash = clipHash,
    imageUrl = imageUrl,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    durationSeconds = durationSeconds,
    brandIds = brandIds,
    eventJson = eventJson,
    createdAt = createdAt,
    receivedAt = receivedAt,
    chapters = chapters,
)

fun DeletedGameEntity.toManifest(): ManifestDeletedGame = ManifestDeletedGame(
    gameId = gameId,
    deletedAt = deletedAt,
)

fun ManifestDeletedGame.toEntity(): DeletedGameEntity = DeletedGameEntity(
    gameId = gameId,
    deletedAt = deletedAt,
)

fun TutorialLinkEntity.toManifest(): ManifestTutorialLink = ManifestTutorialLink(
    id = id,
    ownerPubkey = ownerPubkey,
    url = url,
    kind = kind,
    title = title,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    shared = shared,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

fun TutorialVideoEntity.toManifest(): ManifestTutorialVideo = ManifestTutorialVideo(
    id = id,
    ownerPubkey = ownerPubkey,
    title = title,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    durationMs = durationMs,
    width = width,
    height = height,
    blobHash = blobHash,
    blobUrl = blobUrl,
    contentKey = contentKey,
    blobServer = blobServer,
    shared = shared,
    notForU18 = notForU18,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

/** Always the rider's own upload: no sender and no mark, whatever else the file says; [filePath] is where this install keeps the video. */
fun ManifestTutorialVideo.toEntity(filePath: String): TutorialVideoEntity = TutorialVideoEntity(
    id = id,
    ownerPubkey = ownerPubkey,
    fromPubkey = "",
    title = title,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    filePath = filePath,
    durationMs = durationMs,
    width = width,
    height = height,
    blobHash = blobHash,
    blobUrl = blobUrl,
    contentKey = contentKey,
    blobServer = blobServer,
    shared = shared,
    notForU18 = notForU18,
    createdAt = createdAt,
    updatedAt = updatedAt,
    workedAt = null,
)

/** Always the rider's own save: [TutorialLinkEntity.fromPubkey] is `''`, whatever else the file says. */
fun ManifestTutorialLink.toEntity(): TutorialLinkEntity = TutorialLinkEntity(
    id = id,
    ownerPubkey = ownerPubkey,
    fromPubkey = "",
    url = url,
    kind = kind,
    title = title,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    shared = shared,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

fun RemoteClaimEntity.toManifest(): ManifestRemoteClaim = ManifestRemoteClaim(
    address = address,
    authorPubkey = authorPubkey,
    claimId = claimId,
    eventId = eventId,
    eventJson = eventJson,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    performed = performed,
    caption = caption,
    visibility = visibility,
    clipHash = clipHash,
    clipUrl = clipUrl,
    imageUrl = imageUrl,
    contentHash = contentHash,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    geohash = geohash,
    spotId = spotId,
    // Both, on the way out: the boolean for a reader from before §20a, the
    // string for one that knows there are three outcomes.
    isBail = outcome == ClaimOutcome.BAIL.tagValue,
    outcome = outcome,
    brandIds = brandIds,
    filmerPubkey = filmerPubkey,
    createdAt = createdAt,
    receivedAt = receivedAt,
)

fun ManifestRemoteClaim.toEntity(): RemoteClaimEntity = RemoteClaimEntity(
    address = address,
    authorPubkey = authorPubkey,
    claimId = claimId,
    eventId = eventId,
    eventJson = eventJson,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    performed = performed,
    caption = caption,
    visibility = visibility,
    clipHash = clipHash,
    clipUrl = clipUrl,
    imageUrl = imageUrl,
    contentHash = contentHash,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    geohash = geohash,
    spotId = spotId,
    // A manifest from before §20a has no `outcome`, only the boolean, and a
    // bail restored as a landed trick is a clip the rider would have to
    // re-tag by hand.
    outcome = outcome ?: if (isBail) ClaimOutcome.BAIL.tagValue else ClaimOutcome.LANDED.tagValue,
    brandIds = brandIds,
    filmerPubkey = filmerPubkey,
    // The tag is in the stored event, so a restore does not lose a child's warning (report abuse v1a).
    contentWarningU18 = dev.forgesworn.skative.social.u18WarningOf(eventJson),
    // Only a signed public claim carries an event id (a gift-wrapped rumor has none): the migration's rule.
    arrivedPublic = eventId != null,
    createdAt = createdAt,
    receivedAt = receivedAt,
)

fun VouchEntity.toManifest(): ManifestVouch = ManifestVouch(
    id = id,
    claimAddress = claimAddress,
    voucherPubkey = voucherPubkey,
    claimantPubkey = claimantPubkey,
    claimContentHash = claimContentHash,
    method = method,
    clean = clean,
    comment = comment,
    createdAt = createdAt,
    eventJson = eventJson,
    role = role,
)

fun ManifestVouch.toEntity(): VouchEntity = VouchEntity(
    id = id,
    claimAddress = claimAddress,
    voucherPubkey = voucherPubkey,
    claimantPubkey = claimantPubkey,
    claimContentHash = claimContentHash,
    method = method,
    clean = clean,
    comment = comment,
    createdAt = createdAt,
    eventJson = eventJson,
    role = role,
)

fun SponsorshipEntity.toManifest(): ManifestSponsorship = ManifestSponsorship(
    riderPubkey = riderPubkey,
    brandId = brandId,
    level = level,
    since = since,
    proof = proof,
    proofEventId = proofEventId,
    verifiedAt = verifiedAt,
)

fun ManifestSponsorship.toEntity(): SponsorshipEntity = SponsorshipEntity(
    riderPubkey = riderPubkey,
    brandId = brandId,
    level = level,
    since = since,
    proof = proof,
    proofEventId = proofEventId,
    verifiedAt = verifiedAt,
)

fun ClipOfferEntity.toManifest(): ManifestClipOffer = ManifestClipOffer(
    id = id,
    filmerPubkey = filmerPubkey,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    performed = performed,
    spotId = spotId,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    blobHash = blobHash,
    blobUrl = blobUrl,
    imageUrl = imageUrl,
    imageHash = imageHash,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    caption = caption,
    outcome = outcome,
    state = state,
    createdAt = createdAt,
    receivedAt = receivedAt,
    claimId = claimId,
    chapters = chapters,
)

/**
 * Back to a row, with no sticker.
 *
 * `stickerPath` named a decrypted copy of the offer's frame in this install's
 * cache directory: not in the zip, and not this install's path anyway. The
 * inbox fetches and decrypts it again the first time the row is on screen.
 */
fun ManifestClipOffer.toEntity(): ClipOfferEntity = ClipOfferEntity(
    id = id,
    filmerPubkey = filmerPubkey,
    sport = sport,
    trickId = trickId,
    contextId = contextId,
    modifierIds = modifierIds,
    label = label,
    performed = performed,
    spotId = spotId,
    trainId = trainId,
    startMs = startMs,
    endMs = endMs,
    blobHash = blobHash,
    blobUrl = blobUrl,
    imageUrl = imageUrl,
    imageHash = imageHash,
    contentKeyHex = contentKeyHex,
    chunkSize = chunkSize,
    caption = caption,
    outcome = outcome,
    state = state,
    createdAt = createdAt,
    receivedAt = receivedAt,
    claimId = claimId,
    stickerPath = null,
    chapters = chapters,
)

fun SessionAttendeeEntity.toManifest(): ManifestSessionAttendee = ManifestSessionAttendee(
    sessionId = sessionId,
    pubkey = pubkey,
    addedAt = addedAt,
)

fun ManifestSessionAttendee.toEntity(): SessionAttendeeEntity = SessionAttendeeEntity(
    sessionId = sessionId,
    pubkey = pubkey,
    addedAt = addedAt,
)
