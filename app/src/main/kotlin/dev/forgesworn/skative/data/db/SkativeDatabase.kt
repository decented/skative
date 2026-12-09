package dev.forgesworn.skative.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * The schema version, as a top-level constant rather than only inside the
 * `@Database` annotation: Room's `@Database` is class-retention only (invisible
 * to reflection at runtime), so a test that wants to check every version has a
 * migration needs a plain value to read. Bump this and [SkativeDatabase.MIGRATIONS]
 * together -- [SkativeDatabaseMigrationsTest] fails loudly if one moves without
 * the other, which is the point now that `build` no longer falls back to
 * wiping the database when a migration is missing.
 */
const val SKATIVE_DATABASE_VERSION: Int = 54

@Database(
    entities = [
        SourceVideoEntity::class,
        ClipEntity::class,
        SessionEntity::class,
        SpotEntity::class,
        SpotRecordEntity::class,
        SpotFlagEntity::class,
        MyReportEntity::class,
        TrickSuggestionEntity::class,
        TutorialLinkEntity::class,
        TutorialLinkTombstoneEntity::class,
        TutorialVideoEntity::class,
        TutorialVideoTombstoneEntity::class,
        TutorialMarkEntity::class,
        SpotPhotoEntity::class,
        SpotOwnerEntity::class,
        SpotFlagReplyEntity::class,
        EventEntity::class,
        RsvpEntity::class,
        SupporterEntity::class,
        PublicFeedEntity::class,
        ProfileEntity::class,
        ClaimEntity::class,
        TrickGoalEntity::class,
        FriendEntity::class,
        RemoteClaimEntity::class,
        RemoteTrainEntity::class,
        RemoteWithdrawalEntity::class,
        PartEntity::class,
        RemotePartEntity::class,
        VouchEntity::class,
        OutboxEntity::class,
        SessionAttendeeEntity::class,
        TrainEntity::class,
        TrainSegmentEntity::class,
        LineEntity::class,
        LineSegmentEntity::class,
        ClipOfferEntity::class,
        SponsorshipEntity::class,
        SponsorAttestationEntity::class,
        BrandWellKnownEntity::class,
        SponsorRequestEntity::class,
        EventCancellationEntity::class,
        CoachAttestationEntity::class,
        GameEntity::class,
        GameMoveEntity::class,
        GameAngleRequestEntity::class,
        GameBagEntity::class,
        DeletedGameEntity::class,
        DeletedClaimEntity::class,
        HeldGiftWrapEntity::class,
        ReportSeenEntity::class,
        SeenPubkeyEntity::class,
        ReportOverrideEntity::class,
        ReporterStrikeEntity::class,
        ReplaceableTombstoneEntity::class,
    ],
    version = SKATIVE_DATABASE_VERSION,
    // Written to app/schemas and committed: the JSON is the only reviewable
    // record of what a version's tables actually look like, and what
    // [SkativeSchemaMigrationTest] has to be able to disagree with.
    exportSchema = true,
)
abstract class SkativeDatabase : RoomDatabase() {

    abstract fun partDao(): PartDao
    abstract fun remotePartDao(): RemotePartDao

    abstract fun sourceVideoDao(): SourceVideoDao

    abstract fun clipDao(): ClipDao

    abstract fun sessionDao(): SessionDao

    abstract fun spotDao(): SpotDao

    abstract fun spotRecordDao(): SpotRecordDao

    abstract fun spotFlagDao(): SpotFlagDao

    abstract fun myReportDao(): MyReportDao

    abstract fun trickSuggestionDao(): TrickSuggestionDao

    abstract fun tutorialLinkDao(): TutorialLinkDao

    abstract fun tutorialVideoDao(): TutorialVideoDao

    abstract fun spotPhotoDao(): SpotPhotoDao

    abstract fun spotOwnerDao(): SpotOwnerDao

    abstract fun spotFlagReplyDao(): SpotFlagReplyDao

    abstract fun eventDao(): EventDao

    abstract fun rsvpDao(): RsvpDao

    abstract fun supporterDao(): SupporterDao

    abstract fun publicFeedDao(): PublicFeedDao

    abstract fun profileDao(): ProfileDao

    abstract fun claimDao(): ClaimDao

    abstract fun trickGoalDao(): TrickGoalDao

    abstract fun friendDao(): FriendDao

    abstract fun remoteClaimDao(): RemoteClaimDao

    abstract fun remoteTrainDao(): RemoteTrainDao

    abstract fun remoteWithdrawalDao(): RemoteWithdrawalDao

    abstract fun vouchDao(): VouchDao

    abstract fun outboxDao(): OutboxDao

    abstract fun claimPublicationDao(): ClaimPublicationDao

    abstract fun sessionAttendeeDao(): SessionAttendeeDao

    abstract fun trainDao(): TrainDao

    abstract fun trainSegmentDao(): TrainSegmentDao

    abstract fun lineDao(): LineDao

    abstract fun lineSegmentDao(): LineSegmentDao

    abstract fun clipOfferDao(): ClipOfferDao

    abstract fun sponsorshipDao(): SponsorshipDao

    abstract fun brandWellKnownDao(): BrandWellKnownDao

    abstract fun sponsorAttestationDao(): SponsorAttestationDao

    abstract fun sponsorRequestDao(): SponsorRequestDao

    abstract fun eventCancellationDao(): EventCancellationDao

    abstract fun coachAttestationDao(): CoachAttestationDao

    abstract fun gameDao(): GameDao

    abstract fun gameMoveDao(): GameMoveDao

    abstract fun gameAngleRequestDao(): GameAngleRequestDao

    abstract fun gameBagDao(): GameBagDao

    abstract fun deletedGameDao(): DeletedGameDao

    abstract fun deletedClaimDao(): DeletedClaimDao

    abstract fun heldGiftWrapDao(): HeldGiftWrapDao

    abstract fun reportSeenDao(): ReportSeenDao

    abstract fun seenPubkeyDao(): SeenPubkeyDao

    abstract fun reportOverrideDao(): ReportOverrideDao

    abstract fun reporterStrikeDao(): ReporterStrikeDao

    abstract fun replaceableTombstoneDao(): ReplaceableTombstoneDao

    companion object {
        internal const val NAME = "skative.db"

        /** Adds `trick_goals` (Phase 2 §3 "working on it" markers) without touching existing rows. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trick_goals` (
                        `id` TEXT NOT NULL,
                        `sport` TEXT NOT NULL,
                        `trickId` TEXT NOT NULL,
                        `contextId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trick_goals_sport` ON `trick_goals` (`sport`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trick_goals_trickId` ON `trick_goals` (`trickId`)")
            }
        }

        /**
         * Phase 3: friends, the feed, vouches and the outbox, plus the columns
         * that record where a published claim went.
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf(
                    "nostrEventJson TEXT",
                    "nostrEventId TEXT",
                    "blobSha256 TEXT",
                    "blobUrl TEXT",
                    "stickerUrl TEXT",
                ).forEach { column -> db.execSQL("ALTER TABLE `claims` ADD COLUMN $column") }

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `friends` (
                        `pubkey` TEXT NOT NULL,
                        `name` TEXT,
                        `nip05` TEXT,
                        `addedAt` INTEGER NOT NULL,
                        `source` TEXT NOT NULL,
                        `sharedSecret` TEXT,
                        PRIMARY KEY(`pubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_friends_addedAt` ON `friends` (`addedAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `remote_claims` (
                        `address` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `claimId` TEXT NOT NULL,
                        `eventId` TEXT,
                        `eventJson` TEXT NOT NULL,
                        `sport` TEXT NOT NULL,
                        `trickId` TEXT NOT NULL,
                        `contextId` TEXT,
                        `modifierIds` TEXT NOT NULL,
                        `label` TEXT,
                        `performed` TEXT,
                        `caption` TEXT NOT NULL,
                        `visibility` TEXT NOT NULL,
                        `clipHash` TEXT,
                        `clipUrl` TEXT,
                        `imageUrl` TEXT,
                        `contentHash` TEXT NOT NULL,
                        `contentKeyHex` TEXT,
                        `chunkSize` INTEGER,
                        `createdAt` INTEGER NOT NULL,
                        `receivedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`address`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_claims_authorPubkey` ON `remote_claims` (`authorPubkey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_claims_address` ON `remote_claims` (`address`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_claims_createdAt` ON `remote_claims` (`createdAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `vouches` (
                        `id` TEXT NOT NULL,
                        `claimAddress` TEXT NOT NULL,
                        `voucherPubkey` TEXT NOT NULL,
                        `claimantPubkey` TEXT NOT NULL,
                        `claimContentHash` TEXT NOT NULL,
                        `method` TEXT NOT NULL,
                        `clean` INTEGER NOT NULL,
                        `comment` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `eventJson` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_vouches_claimAddress` ON `vouches` (`claimAddress`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_vouches_voucherPubkey` ON `vouches` (`voucherPubkey`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `outbox` (
                        `id` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `claimId` TEXT,
                        `payload` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `attempts` INTEGER NOT NULL,
                        `lastError` TEXT,
                        `progress` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_state` ON `outbox` (`state`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_outbox_claimId` ON `outbox` (`claimId`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `session_attendees` (
                        `sessionId` TEXT NOT NULL,
                        `pubkey` TEXT NOT NULL,
                        `addedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`sessionId`, `pubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_session_attendees_pubkey` ON `session_attendees` (`pubkey`)")
            }
        }

        /**
         * Removing a friend keeps their row, so the content keys in
         * `remote_claims` survive a re-add.
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `friends` ADD COLUMN `removedAt` INTEGER")
            }
        }

        /**
         * A Friends clip's content key and the clip sha256 it was uploaded
         * under, so re-publishing an unchanged clip reuses the blob instead of
         * minting a new one and orphaning its vouches.
         */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `contentKeyHex` TEXT")
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `publishedClipSha256` TEXT")
            }
        }

        /**
         * The spots and parks directory (decisions-v0.2 §12).
         *
         * `spots` grows from four columns to a whole record, and gains the two
         * that make a seed upgrade safe: `seedVersion`, so a newer asset file
         * can tell which rows it has already written, and `editedLocally`, so
         * it knows to leave the rider's own edits alone.
         *
         * The added columns are all either nullable or carry a SQL default,
         * because every existing row -- a spot the rider typed into the
         * add-clip flow -- has to survive this untouched. Those rows default
         * to `kind = 'street'` rather than the entity's own `park`: a name
         * typed on the tag screen is far more often a kerb than a skatepark,
         * and the rider can change it in one tap.
         */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf(
                    "kind TEXT NOT NULL DEFAULT 'street'",
                    "latitude REAL",
                    "longitude REAL",
                    "sports TEXT NOT NULL DEFAULT ''",
                    "features TEXT NOT NULL DEFAULT ''",
                    "surface TEXT",
                    "areaM2 INTEGER",
                    "indoor INTEGER",
                    "lit INTEGER",
                    "access TEXT",
                    "hours TEXT",
                    "website TEXT",
                    "description TEXT",
                    "status TEXT NOT NULL DEFAULT 'unknown'",
                    "source TEXT NOT NULL DEFAULT 'user'",
                    "sourceRef TEXT",
                    "updatedAt INTEGER NOT NULL DEFAULT 0",
                    "updatedBy TEXT",
                    "seedVersion INTEGER",
                    "editedLocally INTEGER NOT NULL DEFAULT 0",
                ).forEach { column -> db.execSQL("ALTER TABLE `spots` ADD COLUMN $column") }
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spots_geohash` ON `spots` (`geohash`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spots_kind` ON `spots` (`kind`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spot_records` (
                        `spotId` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `eventId` TEXT,
                        `eventJson` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `receivedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`spotId`, `authorPubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_records_spotId` ON `spot_records` (`spotId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_records_createdAt` ON `spot_records` (`createdAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spot_flags` (
                        `id` TEXT NOT NULL,
                        `spotId` TEXT NOT NULL,
                        `spotAddress` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `reason` TEXT NOT NULL,
                        `note` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `eventId` TEXT,
                        `eventJson` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_flags_spotId` ON `spot_flags` (`spotId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_flags_createdAt` ON `spot_flags` (`createdAt`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spot_photos` (
                        `spotId` TEXT NOT NULL,
                        `url` TEXT NOT NULL,
                        `sha256` TEXT,
                        `authorPubkey` TEXT,
                        `addedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`spotId`, `url`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_photos_spotId` ON `spot_photos` (`spotId`)")

                // A friend's claim carries a precision-5 geohash. Pulled out of
                // the event JSON so "clips near this spot" is one query; null
                // on rows that arrived before this, which the next sync fills.
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `geohash` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_claims_geohash` ON `remote_claims` (`geohash`)")
            }
        }

        /**
         * The exact spot on a claim, by tier (§4, extended): a Friends claim
         * may carry the precise spot id and name because it is delivered
         * gift-wrapped to trusted friends only; a Public claim carries it only
         * when the rider opted in per claim on the share sheet. `remote_claims`
         * gets the matching column so a friend's claim can be matched to a
         * spot exactly rather than only by the 5 km geohash prefix.
         */
        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `showSpotPublicly` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `spotId` TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_claims_spotId` ON `remote_claims` (`spotId`)")
            }
        }

        /**
         * The indoor-park and shop columns of §12: prices, a weekly
         * timetable, a calendar feed, a phone number, a brand list and the
         * online-only flag.
         *
         * All nullable with no default, because "this park has never said what
         * it charges" and "this park is free" are different facts and a
         * migration is not entitled to invent the second.
         */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `prices` TEXT")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `sessions` TEXT")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `calendarUrl` TEXT")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `phone` TEXT")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `brands` TEXT")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `onlineOnly` INTEGER")
            }
        }

        /**
         * `spot_owners`: who has proved a spot is theirs (§12's ownership
         * claims), and how.
         *
         * A table rather than a column on `spots`, because verification is per
         * pubkey and more than one party can prove a stake in the same place.
         */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spot_owners` (
                        `spotId` TEXT NOT NULL,
                        `pubkey` TEXT NOT NULL,
                        `method` TEXT NOT NULL,
                        `domain` TEXT,
                        `verifiedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`spotId`, `pubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_owners_spotId` ON `spot_owners` (`spotId`)")
            }
        }

        /**
         * `spot_flag_replies`: an owner's answer to a flag (§12).
         *
         * Its own table rather than a nullable column on `spot_flags`, because
         * a reply is not a flag: putting it there would have every reader that
         * counts flags counting the answers as complaints too.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `spot_flag_replies` (
                        `id` TEXT NOT NULL,
                        `spotId` TEXT NOT NULL,
                        `flagEventId` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `note` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `eventId` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_spot_flag_replies_spotId` ON `spot_flag_replies` (`spotId`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_spot_flag_replies_flagEventId` " +
                        "ON `spot_flag_replies` (`flagEventId`)",
                )
            }
        }

        /**
         * Everything decisions-v0.2 §13 adds, in one bump.
         *
         * One migration rather than three, because 11 is the version this pass
         * ships and a rider upgrading from 10 gets all of it at once: the
         * builders and suppliers of §13 are only useful with the events those
         * businesses run and the supporter badge they earn, and three
         * consecutive bumps between two releases would be three chances to
         * leave a device on a version no build ever shipped.
         *
         * `builtBy` is `NOT NULL DEFAULT ''` and `builtYear` is nullable, and
         * the difference is the usual one: every park has a (possibly empty)
         * list of builders, and "nobody has said what year this opened" is a
         * fact a migration is not entitled to invent a value for.
         *
         * `events`, `rsvps` and `supporters` are created rather than altered,
         * so nothing a rider already has can be lost by them; the Events tab
         * simply starts empty, which is where §13 says the directory starts,
         * and `supporters` is a cache that refills itself from the relays.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `builtBy` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `builtYear` INTEGER")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `events` (
                        `address` TEXT NOT NULL,
                        `eventId` TEXT,
                        `eventJson` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `identifier` TEXT NOT NULL,
                        `kind` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `summary` TEXT,
                        `description` TEXT NOT NULL,
                        `image` TEXT,
                        `location` TEXT,
                        `startText` TEXT NOT NULL,
                        `endText` TEXT,
                        `startTzid` TEXT,
                        `endTzid` TEXT,
                        `startsAt` INTEGER NOT NULL,
                        `endsAt` INTEGER,
                        `type` TEXT,
                        `sports` TEXT NOT NULL,
                        `spotId` TEXT,
                        `spotAddress` TEXT,
                        `geohash` TEXT,
                        `urls` TEXT NOT NULL,
                        `prices` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `receivedAt` INTEGER NOT NULL,
                        `pending` INTEGER NOT NULL,
                        PRIMARY KEY(`address`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_events_startsAt` ON `events` (`startsAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_events_spotId` ON `events` (`spotId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_events_geohash` ON `events` (`geohash`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_events_authorPubkey` ON `events` (`authorPubkey`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `rsvps` (
                        `eventAddress` TEXT NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `identifier` TEXT NOT NULL,
                        `status` TEXT NOT NULL,
                        `note` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `eventId` TEXT,
                        `pending` INTEGER NOT NULL,
                        PRIMARY KEY(`eventAddress`, `authorPubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_rsvps_eventAddress` ON `rsvps` (`eventAddress`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `supporters` (
                        `pubkey` TEXT NOT NULL,
                        `receiptIds` TEXT NOT NULL,
                        `receiptSats` INTEGER NOT NULL,
                        `attested` INTEGER NOT NULL,
                        `revoked` INTEGER NOT NULL,
                        `attestedSats` INTEGER,
                        `attestationAt` INTEGER,
                        `lastSupportedAt` INTEGER,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`pubkey`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * Everything decisions-v0.2 §14 adds, in one bump.
         *
         * `videoEventId` and `videoKind` on `claims`: a Public claim is now
         * published twice, and the second event -- the NIP-71 video every
         * other client actually shows -- has to be withdrawable. Both are
         * nullable, because every claim already on the device was published
         * once and a migration is not entitled to invent an event id.
         *
         * `remote_claims.isBail` is the Friends feed's half of the same
         * feature: a friend's bail is marked inside their gift wrap, where
         * only the people it was sent to can read it.
         *
         * `public_feed` and `profiles` are created, not altered, and both are
         * caches: the Everyone feed starts empty and fills from the relays,
         * and dropping either loses nothing a rider made.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `videoEventId` TEXT")
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `videoKind` INTEGER")
                // Friends' bails. NOT NULL DEFAULT 0 rather than nullable:
                // every claim already mirrored was published before the tag
                // existed, and "it did not say" and "it said no" are the same
                // fact here -- unlike a date, which a migration may not invent.
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `isBail` INTEGER NOT NULL DEFAULT 0")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `public_feed` (
                        `id` TEXT NOT NULL,
                        `kind` INTEGER NOT NULL,
                        `authorPubkey` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `title` TEXT NOT NULL,
                        `videoUrl` TEXT,
                        `imageUrl` TEXT,
                        `dim` TEXT,
                        `durationSeconds` REAL,
                        `sports` TEXT NOT NULL,
                        `isBail` INTEGER NOT NULL,
                        `claimAddress` TEXT,
                        `receivedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_public_feed_createdAt` ON `public_feed` (`createdAt`)")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_public_feed_authorPubkey` ON `public_feed` (`authorPubkey`)",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_public_feed_isBail` ON `public_feed` (`isBail`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `profiles` (
                        `pubkey` TEXT NOT NULL,
                        `displayName` TEXT,
                        `pictureUrl` TEXT,
                        `nip05` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`pubkey`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * Trains: one clip, several riders (decisions-v0.2 §15).
         *
         * Three new tables and three new columns, and the columns are the
         * interesting half. `claims.trainId` and `claims.offerId` are nullable
         * because every claim already on the device was made one at a time,
         * and a migration is not entitled to invent a train that never
         * happened. `vouches.role` is nullable for the same reason: every
         * vouch already stored was somebody tapping a button, and none of them
         * was a filmer's automatic witness.
         *
         * `train_segments` has no foreign key declared in SQL beyond the one
         * Room writes from the entity -- the cascade is on the train, so
         * deleting a train takes its segments and leaves the claims those
         * segments became, which is the right way round: a train is the
         * filmer's record of an afternoon, and the claims outlive it.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `trainId` TEXT")
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `offerId` TEXT")
                db.execSQL("ALTER TABLE `vouches` ADD COLUMN `role` TEXT")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `trains` (
                        `id` TEXT NOT NULL,
                        `sourceVideoId` TEXT NOT NULL,
                        `sport` TEXT NOT NULL,
                        `spotId` TEXT,
                        `contextId` TEXT NOT NULL,
                        `sessionId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `clipId` TEXT,
                        `visibility` TEXT NOT NULL DEFAULT 'PRIVATE',
                        `publishedAt` INTEGER,
                        `videoEventId` TEXT,
                        `videoKind` INTEGER,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trains_sourceVideoId` ON `trains` (`sourceVideoId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trains_createdAt` ON `trains` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_trains_sessionId` ON `trains` (`sessionId`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `train_segments` (
                        `id` TEXT NOT NULL,
                        `trainId` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `riderPubkey` TEXT,
                        `trickId` TEXT NOT NULL,
                        `contextId` TEXT NOT NULL,
                        `modifierIds` TEXT NOT NULL,
                        `outcome` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `claimId` TEXT,
                        `offerId` TEXT,
                        `clipId` TEXT,
                        `claimAddress` TEXT,
                        `lastError` TEXT,
                        PRIMARY KEY(`id`),
                        FOREIGN KEY(`trainId`) REFERENCES `trains`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_train_segments_trainId` ON `train_segments` (`trainId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_train_segments_offerId` ON `train_segments` (`offerId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_train_segments_claimId` ON `train_segments` (`claimId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_train_segments_startMs` ON `train_segments` (`startMs`)")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `clip_offers` (
                        `id` TEXT NOT NULL,
                        `filmerPubkey` TEXT NOT NULL,
                        `sport` TEXT NOT NULL,
                        `trickId` TEXT NOT NULL,
                        `contextId` TEXT,
                        `modifierIds` TEXT NOT NULL,
                        `label` TEXT,
                        `performed` TEXT,
                        `spotId` TEXT,
                        `trainId` TEXT NOT NULL,
                        `startMs` INTEGER NOT NULL,
                        `endMs` INTEGER NOT NULL,
                        `blobHash` TEXT NOT NULL,
                        `blobUrl` TEXT,
                        `imageUrl` TEXT,
                        `contentKeyHex` TEXT,
                        `chunkSize` INTEGER,
                        `caption` TEXT NOT NULL,
                        `state` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `receivedAt` INTEGER NOT NULL,
                        `claimId` TEXT,
                        `stickerPath` TEXT,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_clip_offers_filmerPubkey` ON `clip_offers` (`filmerPubkey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_clip_offers_createdAt` ON `clip_offers` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_clip_offers_state` ON `clip_offers` (`state`)")
            }
        }

        /**
         * The sticker's own hash on a clip offer (review round 2).
         *
         * §15 gave the clip an `x` and the sticker nothing, so a rider's phone
         * was fetching a picture from a url a stranger signed with no way to
         * tell whether it got the picture the filmer sent. Nullable, because
         * every offer already in the inbox arrived without one.
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clip_offers` ADD COLUMN `imageHash` TEXT")
            }
        }

        /**
         * What the offer predicted, and what the acceptance reported (review
         * round 2).
         *
         * §15's automatic filmer vouch was issued against whatever hash came
         * back, so a rider who re-tagged before accepting got the filmer's
         * signed statement about a trick the filmer never saw. Both hashes are
         * kept now, and the vouch waits for the filmer's own tap when they
         * differ. Null for everything already offered or accepted, which reads
         * as "unknown" and never as "as offered".
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerContentHash` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `acceptedContentHash` TEXT")
            }
        }

        /**
         * The blob a clip offer already uploaded (review round 2).
         *
         * Without it every retry re-encrypted the segment, and since the
         * encryption uses a fresh nonce, that left a second copy of a friend's
         * riding on a public blob store -- uploaded again over the same signal
         * that had just failed.
         */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerBlobUrl` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerBlobHash` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerStickerUrl` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerStickerHash` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerContentKeyHex` TEXT")
                db.execSQL("ALTER TABLE `train_segments` ADD COLUMN `offerClipSha256` TEXT")
            }
        }

        /**
         * A spot's own time zone (review round 2).
         *
         * `opening_hours` has no zone in it, so "open now" was answered in the
         * *rider's* -- wrong for anybody who has travelled, and at the edges
         * of a day the difference between "Open now" and a wasted journey.
         * Null falls back to Europe/London, which is where §12's seed is.
         */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `tz` TEXT")
            }
        }

        /**
         * Where a source video came from (§16).
         *
         * Every row that exists when this runs was picked out of the camera
         * roll, which is exactly what the default says; the roll recorder is
         * the first thing that writes anything else, and the "Your rolls"
         * shelf is this column read back.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `source_videos` ADD COLUMN `origin` TEXT NOT NULL DEFAULT 'import'")
            }
        }

        /**
         * Brands and sponsorship (decisions-v0.2 §17).
         *
         * One migration for the whole of it, because the feature is one
         * feature: the brand ids a rider tags on a clip, the brands a shop
         * says it stocks, and the proofs that put "Rides for" on a screen all
         * arrive together and a phone that had half of them would show a
         * chip with nothing behind it.
         *
         * Every new column is `NOT NULL DEFAULT ''`, so every existing row is
         * already correct the moment the statement returns: a claim published
         * before brands existed is a claim tagged with no brands, which is
         * exactly what the empty string means. The three new tables start
         * empty and are filled by [dev.forgesworn.skative.data.SponsorshipSync]
         * -- a cache of a computation over events, so nothing is lost by them
         * being empty until the first sync.
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spots` ADD COLUMN `carries` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `brandIds` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `trains` ADD COLUMN `brandIds` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `brandIds` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `public_feed` ADD COLUMN `brandIds` TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sponsorships` (
                        `riderPubkey` TEXT NOT NULL,
                        `brandId` TEXT NOT NULL,
                        `level` TEXT,
                        `since` TEXT,
                        `proof` TEXT NOT NULL,
                        `proofEventId` TEXT,
                        `verifiedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`riderPubkey`, `brandId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sponsorships_brandId` ON `sponsorships` (`brandId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sponsorships_riderPubkey` ON `sponsorships` (`riderPubkey`)")
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `brand_wellknown` (
                        `brandId` TEXT NOT NULL,
                        `fetchedAt` INTEGER NOT NULL,
                        `json` TEXT NOT NULL,
                        PRIMARY KEY(`brandId`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sponsor_requests` (
                        `id` TEXT NOT NULL,
                        `brandId` TEXT NOT NULL,
                        `riderPubkey` TEXT NOT NULL,
                        `note` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `state` TEXT NOT NULL,
                        `receivedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sponsor_requests_brandId` ON `sponsor_requests` (`brandId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_sponsor_requests_createdAt` ON `sponsor_requests` (`createdAt`)")
            }
        }

        /**
         * Every migration this build knows, in the one place both [build] and
         * [SkativeDatabaseMigrationsTest] read from. A schema bump that adds a
         * new version without adding its migration here now fails the build
         * loudly at that test rather than at a rider's next launch.
         */
        /**
         * §17's evidence, made durable.
         *
         * The `sponsorships` rows were surviving a restart while the
         * attestations that proved them were not, so a revoked or expired
         * sponsorship went on being displayed until a relay happened to send
         * the correction again. Nothing is back-filled: the subscription
         * refills this table on the next launch, and until it does the rows it
         * cannot vouch for are cleared by `SponsorshipRepository.load`.
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `sponsor_attestations` (
                        `slot` TEXT NOT NULL,
                        `eventId` TEXT,
                        `issuerPubkey` TEXT NOT NULL,
                        `riderPubkey` TEXT NOT NULL,
                        `brandId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `tagsJson` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        PRIMARY KEY(`slot`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_sponsor_attestations_riderPubkey` " +
                        "ON `sponsor_attestations` (`riderPubkey`)",
                )
            }
        }

        /**
         * What a published train already uploaded, and how big a clip is.
         *
         * `trains` gains the blob, the sticker, the key and the clip hash a
         * claim has carried since version 5, and for the same reason: a train
         * republished from an unchanged clip must reuse what is already on
         * Blossom rather than encrypt and upload a second copy of a run
         * several people are in. Every column is nullable, because every train
         * already on the device was published (or not) before any of this was
         * recorded, and "unknown" must not read as "nothing to reuse... but
         * here is a url".
         *
         * `clips` gains its own `width` and `height`, nullable for the same
         * reason and filled by whatever next measures a clip: a clip is a
         * re-encode, so taking the source video's numbers for its NIP-71 `dim`
         * is how a landscape clip ends up letterboxed in somebody else's
         * client.
         */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf(
                    "blobUrl TEXT",
                    "blobHash TEXT",
                    "contentKeyHex TEXT",
                    "stickerUrl TEXT",
                    "stickerHash TEXT",
                    "publishedClipSha256 TEXT",
                ).forEach { column -> db.execSQL("ALTER TABLE `trains` ADD COLUMN $column") }
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `width` INTEGER")
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `height` INTEGER")
            }
        }

        /**
         * The quarter turn a rider put on a clip the camera mislabelled.
         *
         * Nullable and not defaulted to 0, because "nobody turned this one"
         * and "somebody turned it and chose upright" are the same picture and
         * a null says the honest thing about a clip cut before the button
         * existed. Nothing displays it: the frames in the file are already
         * turned. It is here so a re-cut and a re-extracted sticker agree with
         * the file that was written.
         */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `rotation` INTEGER")
            }
        }

        /**
         * The three tags §18a adds to a calendar event.
         *
         * Nullable and undefaulted, because an event already on the device was
         * published by a rider or an owner and carried none of them: a blank
         * `source` would say "we read this somewhere" about an event somebody
         * typed in themselves. `audiences` is the exception and defaults to
         * the empty string, matching every other comma-joined list column --
         * "nobody said who this is for", which §18a reads as mixed.
         */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `events` ADD COLUMN `audiences` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `events` ADD COLUMN `source` TEXT")
                db.execSQL("ALTER TABLE `events` ADD COLUMN `series` TEXT")
            }
        }

        /**
         * §20a's third outcome, on the two tables that cached a boolean.
         *
         * A bail was `isBail INTEGER` on `remote_claims` and `public_feed`,
         * and a boolean cannot carry three outcomes. The column becomes the
         * wire's own word -- `landed`, `bail`, `fail` -- so a row read back on
         * a build that has never heard of a fourth outcome falls back to
         * landed rather than to whatever is next in an enum.
         *
         * Rebuilt rather than added-to, because SQLite could only drop a
         * column from 3.35 (Android 12 and later) and leaving a stale
         * `isBail` beside `outcome` is exactly the pair that disagree later.
         * `remote_claims` is copied across: it holds friends' claims and the
         * content keys their clips are useless without. `public_feed` is a
         * cache of whatever the open relays happened to send, so it is simply
         * recreated empty and refills on the next sync.
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_23_24_SQL.forEach(db::execSQL)
            }
        }

        /**
         * The statements [MIGRATION_23_24] runs, as a list so a test can read
         * them and so the two table rebuilds sit side by side.
         */
        internal val MIGRATION_23_24_SQL: List<String> = listOf(
            // remote_claims: rebuilt with the rows carried across, because a
            // friend's clip is undecryptable without the content key on it.
            """
            CREATE TABLE IF NOT EXISTS `remote_claims_new` (
                `address` TEXT NOT NULL, `authorPubkey` TEXT NOT NULL, `claimId` TEXT NOT NULL,
                `eventId` TEXT, `eventJson` TEXT NOT NULL, `sport` TEXT NOT NULL,
                `trickId` TEXT NOT NULL, `contextId` TEXT, `modifierIds` TEXT NOT NULL,
                `label` TEXT, `performed` TEXT, `caption` TEXT NOT NULL, `visibility` TEXT NOT NULL,
                `clipHash` TEXT, `clipUrl` TEXT, `imageUrl` TEXT, `contentHash` TEXT NOT NULL,
                `contentKeyHex` TEXT, `chunkSize` INTEGER, `geohash` TEXT, `spotId` TEXT,
                `outcome` TEXT NOT NULL DEFAULT 'landed', `brandIds` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL,
                PRIMARY KEY(`address`)
            )
            """.trimIndent(),
            """
            INSERT INTO `remote_claims_new` (
                `address`, `authorPubkey`, `claimId`, `eventId`, `eventJson`, `sport`, `trickId`,
                `contextId`, `modifierIds`, `label`, `performed`, `caption`, `visibility`,
                `clipHash`, `clipUrl`, `imageUrl`, `contentHash`, `contentKeyHex`, `chunkSize`,
                `geohash`, `spotId`, `outcome`, `brandIds`, `createdAt`, `receivedAt`
            )
            SELECT `address`, `authorPubkey`, `claimId`, `eventId`, `eventJson`, `sport`, `trickId`,
                   `contextId`, `modifierIds`, `label`, `performed`, `caption`, `visibility`,
                   `clipHash`, `clipUrl`, `imageUrl`, `contentHash`, `contentKeyHex`, `chunkSize`,
                   `geohash`, `spotId`,
                   CASE WHEN `isBail` = 1 THEN 'bail' ELSE 'landed' END,
                   `brandIds`, `createdAt`, `receivedAt`
            FROM `remote_claims`
            """.trimIndent(),
            "DROP TABLE `remote_claims`",
            "ALTER TABLE `remote_claims_new` RENAME TO `remote_claims`",
            "CREATE INDEX IF NOT EXISTS `index_remote_claims_authorPubkey` ON `remote_claims` (`authorPubkey`)",
            "CREATE INDEX IF NOT EXISTS `index_remote_claims_address` ON `remote_claims` (`address`)",
            "CREATE INDEX IF NOT EXISTS `index_remote_claims_createdAt` ON `remote_claims` (`createdAt`)",
            "CREATE INDEX IF NOT EXISTS `index_remote_claims_geohash` ON `remote_claims` (`geohash`)",
            "CREATE INDEX IF NOT EXISTS `index_remote_claims_spotId` ON `remote_claims` (`spotId`)",
            // public_feed: dropped and recreated. It is a cache of strangers'
            // events, refilled by the next sync, and nothing in the Bag, the
            // Timeline or the progression rules reads it.
            "DROP TABLE IF EXISTS `public_feed`",
            """
            CREATE TABLE IF NOT EXISTS `public_feed` (
                `id` TEXT NOT NULL, `kind` INTEGER NOT NULL, `authorPubkey` TEXT NOT NULL,
                `createdAt` INTEGER NOT NULL, `title` TEXT NOT NULL, `videoUrl` TEXT,
                `imageUrl` TEXT, `dim` TEXT, `durationSeconds` REAL, `sports` TEXT NOT NULL,
                `outcome` TEXT NOT NULL DEFAULT 'landed', `claimAddress` TEXT,
                `brandIds` TEXT NOT NULL, `receivedAt` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_public_feed_createdAt` ON `public_feed` (`createdAt`)",
            "CREATE INDEX IF NOT EXISTS `index_public_feed_authorPubkey` ON `public_feed` (`authorPubkey`)",
            "CREATE INDEX IF NOT EXISTS `index_public_feed_outcome` ON `public_feed` (`outcome`)",
        )

        /**
         * §18i's cancellations, on two tables and for two reasons.
         *
         * `event_cancellations` is a verified owner's kind 31000 about
         * somebody else's listing -- a table of its own, because it is a
         * separate record signed by a separate key and writing it into the
         * event's row would be editing what the calendar key signed.
         *
         * `events` gains `status` and `cancelReason`, which is the *other*
         * path: "for the venue's own events, a republish with `status` =
         * `cancelled` does the same and keeps the event visible rather than
         * gone". That one belongs on the event because only its author can
         * write it, which is exactly what makes it trustworthy without any
         * derivation at all.
         *
         * Both added, nothing rebuilt: a rider's events table is a cache of
         * what the relays sent and every existing row is simply not cancelled.
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `event_cancellations` (
                        `eventAddress` TEXT NOT NULL, `attesterPubkey` TEXT NOT NULL,
                        `reason` TEXT, `createdAt` INTEGER NOT NULL,
                        PRIMARY KEY(`eventAddress`, `attesterPubkey`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_event_cancellations_eventAddress` " +
                        "ON `event_cancellations` (`eventAddress`)",
                )
                db.execSQL("ALTER TABLE `events` ADD COLUMN `status` TEXT")
                db.execSQL("ALTER TABLE `events` ADD COLUMN `cancelReason` TEXT")
            }
        }

        /**
         * §15's clip offer gains the outcome the filmer tagged (§20a).
         *
         * The offer said nothing about how the segment went, so a bail a
         * filmer had marked on the timeline became a landed claim the moment
         * the rider accepted it -- the app disagreeing with the person who was
         * holding the camera. One column, defaulted to `landed`: an offer that
         * arrived before the tag existed genuinely said nothing, and that is
         * what a claim saying nothing has always meant.
         */
        val MIGRATION_25_26 = object : Migration(25, 26) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clip_offers` ADD COLUMN `outcome` TEXT NOT NULL DEFAULT 'landed'")
            }
        }

        /**
         * Coaches (decisions-v0.2 §21).
         *
         * Four columns on `spots` for §21a's listing -- how they teach, the
         * minimum a group needs, the ages they take and the spots they cover
         * -- all defaulted or nullable so every existing row survives
         * untouched. Then `coach_attestations` for §21d: the four things
         * somebody else can say about a coach, stored whether or not this
         * device will ever display them, because whether one counts is a fact
         * about the signer at read time.
         */
        val MIGRATION_26_27 = object : Migration(26, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                listOf(
                    "formats TEXT NOT NULL DEFAULT ''",
                    "minRiders INTEGER",
                    "ages TEXT NOT NULL DEFAULT ''",
                    "covers TEXT NOT NULL DEFAULT ''",
                ).forEach { column -> db.execSQL("ALTER TABLE `spots` ADD COLUMN $column") }

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `coach_attestations` (
                        `slot` TEXT NOT NULL,
                        `eventId` TEXT,
                        `issuerPubkey` TEXT NOT NULL,
                        `type` TEXT NOT NULL,
                        `coachPubkey` TEXT NOT NULL,
                        `spotId` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `tagsJson` TEXT NOT NULL,
                        `content` TEXT NOT NULL,
                        PRIMARY KEY(`slot`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_coach_attestations_coachPubkey` " +
                        "ON `coach_attestations` (`coachPubkey`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_coach_attestations_spotId` ON `coach_attestations` (`spotId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_coach_attestations_createdAt` " +
                        "ON `coach_attestations` (`createdAt`)",
                )
            }
        }

        /**
         * The game of SKATE by post (decisions-v0.2 §19).
         *
         * Three new tables and not a single column on an existing one, which
         * is the shape §19 asked for: a move is an ordinary claim and the
         * `claims` table has nothing to learn about games. `games` holds the
         * terms the challenge set, `game_moves` holds the part of each claim
         * the game needs -- keyed by the claim's address, because that is the
         * one name both riders have for the same move -- and
         * `game_angle_requests` holds the only disagreement the app allows.
         */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                MIGRATION_27_28_SQL.forEach(db::execSQL)
            }
        }

        /** The statements [MIGRATION_27_28] runs, so a test can read them without a device. */
        internal val MIGRATION_27_28_SQL: List<String> = listOf(
            """
            CREATE TABLE IF NOT EXISTS `games` (
                `id` TEXT NOT NULL, `challengerPubkey` TEXT NOT NULL, `opponentPubkey` TEXT NOT NULL,
                `sport` TEXT NOT NULL, `letters` TEXT NOT NULL, `tries` INTEGER NOT NULL,
                `mode` TEXT NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                `receivedAt` INTEGER NOT NULL, `mine` INTEGER NOT NULL, `hidden` INTEGER NOT NULL,
                PRIMARY KEY(`id`)
            )
            """.trimIndent(),
            """
            CREATE TABLE IF NOT EXISTS `game_moves` (
                `gameId` TEXT NOT NULL, `claimAddress` TEXT NOT NULL, `moveIndex` INTEGER NOT NULL,
                `riderPubkey` TEXT NOT NULL, `role` TEXT NOT NULL, `mode` TEXT NOT NULL,
                `sport` TEXT NOT NULL, `trickId` TEXT NOT NULL, `contextId` TEXT NOT NULL,
                `modifierIds` TEXT NOT NULL, `label` TEXT NOT NULL, `outcome` TEXT NOT NULL,
                `capturedAt` INTEGER, `createdAt` INTEGER NOT NULL, `claimId` TEXT,
                `contentHash` TEXT, `vouched` INTEGER NOT NULL,
                PRIMARY KEY(`gameId`, `claimAddress`)
            )
            """.trimIndent(),
            "CREATE INDEX IF NOT EXISTS `index_game_moves_gameId` ON `game_moves` (`gameId`)",
            "CREATE INDEX IF NOT EXISTS `index_game_moves_claimId` ON `game_moves` (`claimId`)",
            """
            CREATE TABLE IF NOT EXISTS `game_angle_requests` (
                `gameId` TEXT NOT NULL, `moveIndex` INTEGER NOT NULL, `askerPubkey` TEXT NOT NULL,
                `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL,
                PRIMARY KEY(`gameId`, `moveIndex`, `askerPubkey`)
            )
            """.trimIndent(),
        )

        /**
         * Weather-dependent events (decisions-v0.2 §21b).
         *
         * One column, defaulted false, because that is what every event
         * already on the device means: nobody had said otherwise, and an
         * unsaid warning is not a warning.
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `events` ADD COLUMN `weatherDependent` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * Workshops (decisions-v0.2 §22).
         *
         * Two nullable columns: what a workshop is about, and who paid for it.
         * Both null on every event already on the device, which is the truth
         * -- nobody had a word for either until now.
         */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `events` ADD COLUMN `topic` TEXT")
                db.execSQL("ALTER TABLE `events` ADD COLUMN `fundedBy` TEXT")
            }
        }

        /**
         * When an owner claimed their spot, so an old revocation cannot
         * unseat a newer claim (decisions-v0.2 §12).
         *
         * One column, defaulted 0, which reads as "we do not know when they
         * claimed it" -- and lets any revocation through, exactly as the code
         * did before the column existed. The next claim that arrives writes
         * the real value.
         */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `spot_owners` ADD COLUMN `claimedAt` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * A friend's claim says who filmed it (§3, §6).
         *
         * Nullable and backfilled with nothing: a claim that arrived before
         * the `filmer` tag existed named nobody, and guessing one from the
         * vouches under it would put a credit in the rider's mouth. The
         * column fills itself as the claims are re-delivered.
         */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `filmerPubkey` TEXT")
            }
        }

        /**
         * Friends' trains get a table of their own (§15, §35 item 2).
         *
         * A Friends train used to be dropped on arrival, so there is nothing
         * on any device to carry across: the table starts empty and fills as
         * the wraps are re-delivered.
         */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `remote_trains` (
                        `id` TEXT NOT NULL, `authorPubkey` TEXT NOT NULL, `title` TEXT NOT NULL,
                        `sports` TEXT NOT NULL, `clipUrl` TEXT NOT NULL, `clipHash` TEXT NOT NULL,
                        `imageUrl` TEXT, `contentKeyHex` TEXT NOT NULL, `chunkSize` INTEGER,
                        `durationSeconds` REAL, `brandIds` TEXT NOT NULL, `eventJson` TEXT NOT NULL,
                        `createdAt` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_trains_authorPubkey` ON `remote_trains` (`authorPubkey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_remote_trains_createdAt` ON `remote_trains` (`createdAt`)")
            }
        }

        /**
         * The rider's own local label for a friend (§35 session 3, "Rename
         * friends").
         *
         * Nullable and starts empty: nothing to backfill, every friend simply
         * shows their self-reported name (as `name` already held) until the
         * rider renames one.
         */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `friends` ADD COLUMN `localName` TEXT")
            }
        }

        /**
         * The opponent's forfeit, when they delete their copy of a still-running
         * game (§40, §35 session 3).
         *
         * Nullable and starts empty: nothing on the phone before this session
         * could have left a game this way, so every existing row is simply not
         * left.
         */
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `games` ADD COLUMN `leftByPubkey` TEXT")
            }
        }

        /**
         * Tombstones for a game deleted outright (§40 P1 fix, review
         * 2026-09-23): without this, a relay re-delivering the challenge (or
         * a move already answered) brought a deleted game back to life,
         * re-filing the opponent's moves and their cached videos.
         *
         * Starts empty: nothing on the phone before this fix could hold a
         * tombstone, so nothing here needs backfilling, and every game
         * already deleted before today simply risks being re-delivered once
         * more -- the first delete after this migration is what actually
         * closes the door on it.
         */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `deleted_games` (
                        `gameId` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`gameId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        /**
         * The roll a quick keep was kept in (decisions-v0.2 §38). Null for
         * every row already on the phone: nothing before §38 was a quick
         * keep, so nothing is waiting to be sorted.
         */
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `source_videos` ADD COLUMN `quickKeepRoll` TEXT")
            }
        }

        /**
         * A train offer sends the whole train (§42).
         *
         * An offer and a friend's train keep the chapters they arrived with,
         * and a clip can be a whole train with the claim a range inside it.
         * All nullable and backfilled with nothing: everything already on a
         * device is a pre-§42 segment-only offer or an ordinary clip.
         */
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `clip_offers` ADD COLUMN `chapters` TEXT")
                db.execSQL("ALTER TABLE `remote_trains` ADD COLUMN `chapters` TEXT")
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `fileStartMs` INTEGER")
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `chapters` TEXT")
                db.execSQL("ALTER TABLE `clips` ADD COLUMN `sourceBlobSha256` TEXT")
            }
        }

        /**
         * Each outbox job records who queued it (§45), and runs only while
         * that pubkey is logged in.
         *
         * A job still waiting from before this version is dropped rather than
         * kept: it was queued as whoever the phone was then -- almost always
         * the local key §45 retired, which nothing can sign as any more -- and
         * the one thing it must not do is go out signed by the Signet login
         * that happens to be here now. Finished rows stay, as the log the clip
         * screen reads; with no pubkey nothing will run them.
         */
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `outbox` ADD COLUMN `pubkey` TEXT")
                db.execSQL("DELETE FROM `outbox` WHERE `state` != 'DONE'")
            }
        }

        /** Gift wraps kept until My Signet can open them (§45). New and empty. */
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `held_gift_wraps` (
                        `id` TEXT NOT NULL, `recipientPubkey` TEXT NOT NULL, `eventJson` TEXT NOT NULL,
                        `heldAt` INTEGER NOT NULL,
                        PRIMARY KEY(`id`)
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_held_gift_wraps_recipientPubkey` " +
                        "ON `held_gift_wraps` (`recipientPubkey`)",
                )
            }
        }

        /**
         * Counts of My Signet's silences: per outbox job, and per held gift
         * wrap. Without them one job or wrap Signet never answers for times
         * out first in every batch, for ever.
         */
        val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `outbox` ADD COLUMN `signerTimeouts` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `held_gift_wraps` ADD COLUMN `decryptTimeouts` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** A report the rider has made, kept so it can be listed and withdrawn (§35 session 7). */
        val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `my_reports` (`id` TEXT NOT NULL, `authorPubkey` TEXT NOT NULL, " +
                        "`targetPubkey` TEXT NOT NULL, `targetEventId` TEXT, `type` TEXT NOT NULL, " +
                        "`note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `eventId` TEXT, PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_my_reports_authorPubkey` ON `my_reports` (`authorPubkey`)")
            }
        }

        /** Friends' trick suggestions, in both directions (§36b, §35 session 10). */
        val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `trick_suggestions` (`id` TEXT NOT NULL, `direction` TEXT NOT NULL, " +
                        "`ownerPubkey` TEXT NOT NULL, `otherPubkey` TEXT NOT NULL, `sport` TEXT NOT NULL, " +
                        "`trickId` TEXT NOT NULL, `contextId` TEXT NOT NULL, `modifierIds` TEXT NOT NULL, " +
                        "`note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL, " +
                        "`state` TEXT NOT NULL, `landedAt` INTEGER, PRIMARY KEY(`ownerPubkey`, `direction`, `id`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_trick_suggestions_ownerPubkey_direction_state` " +
                        "ON `trick_suggestions` (`ownerPubkey`, `direction`, `state`)",
                )
            }
        }

        /**
         * A random trick from both bags (§19a, §35 session 10 part 3): the
         * game's pick rule, every move's clip hash (the seed), and the two
         * riders' bag snapshots. Every game already here is setter's choice.
         */
        val MIGRATION_43_44 = object : Migration(43, 44) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `games` ADD COLUMN `pick` TEXT NOT NULL DEFAULT 'setters-choice'")
                db.execSQL("ALTER TABLE `game_moves` ADD COLUMN `clipHash` TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `game_bags` (`gameId` TEXT NOT NULL, `ownerPubkey` TEXT NOT NULL, " +
                        "`variantsJson` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `receivedAt` INTEGER NOT NULL, " +
                        "`beforeFirstMove` INTEGER NOT NULL, PRIMARY KEY(`gameId`, `ownerPubkey`))",
                )
            }
        }

        /**
         * Saved YouTube tutorial links, the rider's own and friends', and the
         * tombstones of the ones friends withdrew (§32, §35 session 11).
         * Written as 44 -> 45; this val, the `MIGRATIONS` entry below and
         * `schemas/.../45.json` are the whole of it.
         */
        val MIGRATION_44_45 = object : Migration(44, 45) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tutorial_links` (`id` TEXT NOT NULL, `ownerPubkey` TEXT NOT NULL, " +
                        "`fromPubkey` TEXT NOT NULL, `url` TEXT NOT NULL, `kind` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`sport` TEXT NOT NULL, `trickId` TEXT NOT NULL, `contextId` TEXT NOT NULL, " +
                        "`modifierIds` TEXT NOT NULL, `shared` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, PRIMARY KEY(`ownerPubkey`, `fromPubkey`, `id`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tutorial_links_ownerPubkey_sport_trickId` " +
                        "ON `tutorial_links` (`ownerPubkey`, `sport`, `trickId`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tutorial_link_tombstones` (`id` TEXT NOT NULL, " +
                        "`ownerPubkey` TEXT NOT NULL, `fromPubkey` TEXT NOT NULL, `withdrawnAt` INTEGER NOT NULL, " +
                        "`recordedAt` INTEGER NOT NULL, PRIMARY KEY(`ownerPubkey`, `fromPubkey`, `id`))",
                )
            }
        }

        /**
         * Lines: the same rider, several tricks, one take (§25o, §35 session 12).
         * Two new tables, and `claims.lineId` so a trick's clip sheet can find
         * its way back. The column is nullable and unindexed like
         * `claims.trainId`: every claim already here is not part of a line.
         * Written as 45 -> 46, on top of tutorials' 44 -> 45; the `MIGRATIONS`
         * entry below and `schemas/.../46.json` are the rest of it.
         */
        val MIGRATION_45_46 = object : Migration(45, 46) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `lineId` TEXT")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `lines` (`id` TEXT NOT NULL, `sport` TEXT NOT NULL, " +
                        "`sourceVideoId` TEXT NOT NULL, `spotId` TEXT, `sessionId` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lines_sourceVideoId` ON `lines` (`sourceVideoId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lines_createdAt` ON `lines` (`createdAt`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_lines_sessionId` ON `lines` (`sessionId`)")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `line_segments` (`id` TEXT NOT NULL, `lineId` TEXT NOT NULL, " +
                        "`idx` INTEGER NOT NULL, `startMs` INTEGER NOT NULL, `endMs` INTEGER NOT NULL, " +
                        "`trickId` TEXT NOT NULL, `contextId` TEXT NOT NULL, `modifierIds` TEXT NOT NULL, " +
                        "`outcome` TEXT NOT NULL, `claimId` TEXT, `clipId` TEXT, `lastError` TEXT, " +
                        "PRIMARY KEY(`id`), FOREIGN KEY(`lineId`) REFERENCES `lines`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_line_segments_lineId` ON `line_segments` (`lineId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_line_segments_claimId` ON `line_segments` (`claimId`)")
            }
        }

        /**
         * The filmer's quarter turn on a line and on a train, so a retry after
         * a save that died before its first cut still turns the rest (the
         * turn used to be read off a cut sibling, and there was none).
         * Nullable and unindexed: every row already here has no turn kept, and
         * reads as "look at a cut clip" as before. Written as 46 -> 47; the
         * `MIGRATIONS` entry below and `schemas/.../47.json` are the rest of it.
         */
        val MIGRATION_46_47 = object : Migration(46, 47) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `lines` ADD COLUMN `rotation` INTEGER")
                db.execSQL("ALTER TABLE `trains` ADD COLUMN `rotation` INTEGER")
            }
        }

        /**
         * Report abuse v1a (§35 session 13): the reports the app has seen, the
         * pubkeys it has seen, the rider's "It's fine" overrides and the strikes
         * they give; `my_reports` learns what it was about, whether it went
         * private and whether a second look was asked for; a claim, a remote
         * claim and a public-feed row carry the author's "Not for under-18s";
         * and a remote claim records whether it **arrived as a signed public
         * 30580**, which is what lets a report about it go public (decision 3).
         * Rows already there: a remote claim with an event id was a signed
         * public claim (only those carry one; a gift-wrapped rumor has none), so
         * it is marked; everything else defaults to the safe side (private,
         * untagged). Written as 47 -> 48; the `MIGRATIONS` entry below and
         * `schemas/.../48.json` are the rest of it.
         */
        val MIGRATION_47_48 = object : Migration(47, 48) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `claims` ADD COLUMN `notForU18` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `contentWarningU18` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `remote_claims` ADD COLUMN `arrivedPublic` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("UPDATE `remote_claims` SET `arrivedPublic` = 1 WHERE `eventId` IS NOT NULL")
                db.execSQL("ALTER TABLE `public_feed` ADD COLUMN `contentWarningU18` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `my_reports` ADD COLUMN `targetAddress` TEXT")
                db.execSQL("ALTER TABLE `my_reports` ADD COLUMN `skativeType` TEXT")
                db.execSQL("ALTER TABLE `my_reports` ADD COLUMN `isPrivate` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `my_reports` ADD COLUMN `secondLookAt` INTEGER")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `reports_seen` (`id` TEXT NOT NULL, `owner` TEXT NOT NULL, " +
                        "`reporterPubkey` TEXT NOT NULL, `authorPubkey` TEXT NOT NULL, `itemKey` TEXT, " +
                        "`nipType` TEXT NOT NULL, `skativeType` TEXT, `isPrivate` INTEGER NOT NULL, " +
                        "`withdrawn` INTEGER NOT NULL, `note` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`receivedAt` INTEGER NOT NULL, PRIMARY KEY(`owner`, `id`))",
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reports_seen_owner_itemKey` ON `reports_seen` (`owner`, `itemKey`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_reports_seen_owner_authorPubkey` ON `reports_seen` (`owner`, `authorPubkey`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `seen_pubkeys` (`pubkey` TEXT NOT NULL, `firstSeenAt` INTEGER NOT NULL, PRIMARY KEY(`pubkey`))")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `report_overrides` (`owner` TEXT NOT NULL, `itemKey` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, PRIMARY KEY(`owner`, `itemKey`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `reporter_strikes` (`owner` TEXT NOT NULL, `reporterPubkey` TEXT NOT NULL, " +
                        "`strikes` INTEGER NOT NULL, PRIMARY KEY(`owner`, `reporterPubkey`))",
                )
            }
        }

        /**
         * Uploaded tutorial videos (§29a, §35 session 14): the rider's own and
         * the ones friends shared, the tombstones of the ones friends withdrew,
         * and the "it worked for me" marks friends made on the rider's own.
         * Three new tables and nothing existing changes. Written as 48 -> 49;
         * this val, the `MIGRATIONS` entry below and `schemas/.../49.json` are
         * the whole of it.
         */
        val MIGRATION_48_49 = object : Migration(48, 49) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tutorial_videos` (`id` TEXT NOT NULL, `ownerPubkey` TEXT NOT NULL, " +
                        "`fromPubkey` TEXT NOT NULL, `title` TEXT NOT NULL, `sport` TEXT NOT NULL, `trickId` TEXT NOT NULL, " +
                        "`contextId` TEXT, `modifierIds` TEXT NOT NULL, `filePath` TEXT, `durationMs` INTEGER NOT NULL, " +
                        "`width` INTEGER, `height` INTEGER, `blobHash` TEXT, `blobUrl` TEXT, `contentKey` TEXT, `blobServer` TEXT, " +
                        "`shared` INTEGER NOT NULL, `notForU18` INTEGER NOT NULL, `createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, `workedAt` INTEGER, PRIMARY KEY(`ownerPubkey`, `fromPubkey`, `id`))",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_tutorial_videos_ownerPubkey_sport_trickId` " +
                        "ON `tutorial_videos` (`ownerPubkey`, `sport`, `trickId`)",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tutorial_video_tombstones` (`id` TEXT NOT NULL, " +
                        "`ownerPubkey` TEXT NOT NULL, `fromPubkey` TEXT NOT NULL, `withdrawnAt` INTEGER NOT NULL, " +
                        "`recordedAt` INTEGER NOT NULL, PRIMARY KEY(`ownerPubkey`, `fromPubkey`, `id`))",
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tutorial_marks` (`ownerPubkey` TEXT NOT NULL, `tutorialId` TEXT NOT NULL, " +
                        "`fromPubkey` TEXT NOT NULL, `at` INTEGER NOT NULL, `withdrawn` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`ownerPubkey`, `tutorialId`, `fromPubkey`))",
                )
            }
        }

        val MIGRATION_49_50 = object : Migration(49, 50) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS remote_withdrawals (owner TEXT NOT NULL, address TEXT NOT NULL, withdrawnAt INTEGER NOT NULL, recordedAt INTEGER NOT NULL, PRIMARY KEY(owner, address))")
            }
        }

        val MIGRATION_50_51 = object : Migration(50, 51) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE claims ADD COLUMN postToNostrFeed INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE claims ADD COLUMN noteEventId TEXT")
            }
        }

        val MIGRATION_51_52 = object : Migration(51, 52) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS parts (id TEXT NOT NULL PRIMARY KEY, ownerPubkey TEXT NOT NULL, title TEXT NOT NULL, sport TEXT NOT NULL, filePath TEXT NOT NULL, posterPath TEXT, durationMs INTEGER NOT NULL, width INTEGER NOT NULL, height INTEGER NOT NULL, chapters TEXT NOT NULL, renderSha256 TEXT NOT NULL, hasMusic INTEGER NOT NULL, notForU18 INTEGER NOT NULL, visibility TEXT NOT NULL, createdAt INTEGER NOT NULL, revision INTEGER NOT NULL, lastEventAt INTEGER NOT NULL, publishedAt INTEGER, publishedTier TEXT, blobHash TEXT, blobUrl TEXT, posterHash TEXT, posterUrl TEXT, contentKeyHex TEXT, blobServer TEXT, blobReady INTEGER NOT NULL, posterReady INTEGER NOT NULL, manifestEventId TEXT, videoEventIds TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_parts_ownerPubkey_createdAt ON parts(ownerPubkey, createdAt)")
                db.execSQL("CREATE TABLE IF NOT EXISTS remote_parts (address TEXT NOT NULL PRIMARY KEY, authorPubkey TEXT NOT NULL, partId TEXT NOT NULL, title TEXT NOT NULL, sport TEXT NOT NULL, clipHash TEXT NOT NULL, clipUrl TEXT NOT NULL, imageUrl TEXT, contentKeyHex TEXT, chunkSize INTEGER, chapters TEXT NOT NULL, durationMs INTEGER NOT NULL, notForU18 INTEGER NOT NULL, arrivedPublic INTEGER NOT NULL, createdAt INTEGER NOT NULL, receivedAt INTEGER NOT NULL, eventId TEXT, eventJson TEXT NOT NULL)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_remote_parts_authorPubkey ON remote_parts(authorPubkey)")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_remote_parts_createdAt ON remote_parts(createdAt)")
                db.execSQL("ALTER TABLE public_feed ADD COLUMN partChapters TEXT")
            }
        }

        /**
         * Tombstones for revoked and withdrawn addressable slots (coach
         * attestations, spot owners, events, RSVPs, cancellations, vouches),
         * so a relay replaying an older copy cannot undo a revocation. Also
         * collapses vouches to one per voucher per claim -- the newest -- and
         * drops self-vouches, which ingest now refuses.
         */
        val MIGRATION_52_53 = object : Migration(52, 53) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("CREATE TABLE IF NOT EXISTS replaceable_tombstones (slot TEXT NOT NULL PRIMARY KEY, createdAt INTEGER NOT NULL, eventId TEXT, recordedAt INTEGER NOT NULL)")
                db.execSQL("DELETE FROM vouches WHERE lower(voucherPubkey) = lower(claimantPubkey)")
                db.execSQL(
                    "DELETE FROM vouches WHERE EXISTS (SELECT 1 FROM vouches AS newer " +
                        "WHERE newer.claimAddress = vouches.claimAddress " +
                        "AND lower(newer.voucherPubkey) = lower(vouches.voucherPubkey) " +
                        "AND (newer.createdAt > vouches.createdAt OR " +
                        "(newer.createdAt = vouches.createdAt AND lower(newer.id) < lower(vouches.id))))",
                )
            }
        }

        /**
         * Review 0.5.2: a claim's local performed date (M25), and a game move's
         * own encrypted blob (H2).
         *
         * The date is back-filled in the phone's zone as it is now, which is
         * the zone every earlier publish of these claims already used unless
         * the rider has moved since: the best this phone can know.
         */
        val MIGRATION_53_54 = object : Migration(53, 54) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE claims ADD COLUMN performedDate TEXT")
                db.query("SELECT id, performedAt FROM claims").use { rows ->
                    while (rows.moveToNext()) {
                        db.execSQL(
                            "UPDATE claims SET performedDate = ? WHERE id = ?",
                            arrayOf<Any?>(
                                dev.forgesworn.skative.core.SessionGrouper.localDate(rows.getLong(1)),
                                rows.getString(0),
                            ),
                        )
                    }
                }
                db.execSQL("ALTER TABLE game_moves ADD COLUMN blobSha256 TEXT")
                db.execSQL("ALTER TABLE game_moves ADD COLUMN blobUrl TEXT")
                db.execSQL("ALTER TABLE game_moves ADD COLUMN stickerUrl TEXT")
                db.execSQL("ALTER TABLE game_moves ADD COLUMN contentKeyHex TEXT")
                db.execSQL("ALTER TABLE game_moves ADD COLUMN publishedClipSha256 TEXT")
                // Review 0.5.2, M8: the server each blob was uploaded to, so a
                // delete goes there rather than to the url's host. Null on the
                // rows already here, which keep falling back to that host.
                for (table in listOf("claims", "trains", "game_moves")) {
                    db.execSQL("ALTER TABLE $table ADD COLUMN blobServer TEXT")
                    db.execSQL("ALTER TABLE $table ADD COLUMN stickerServer TEXT")
                }
                // Review 0.5.2, M7: a Public video or note signed and not yet
                // acknowledged, so a retry re-sends it instead of signing anew.
                db.execSQL("ALTER TABLE claims ADD COLUMN videoEventJson TEXT")
                db.execSQL("ALTER TABLE claims ADD COLUMN noteEventJson TEXT")
                db.execSQL("ALTER TABLE trains ADD COLUMN videoEventJson TEXT")
                // Review 0.5.2, M9: who a Friends share went to, so its
                // withdrawal reaches them all. Null on rows shared before.
                db.execSQL("ALTER TABLE claims ADD COLUMN sharedWith TEXT")
                db.execSQL("ALTER TABLE trains ADD COLUMN sharedWith TEXT")
                // Claims the rider deleted, which a merge restore skips.
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `deleted_claims` (
                        `claimId` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`claimId`)
                    )
                    """.trimIndent(),
                )
            }
        }

        val MIGRATIONS: List<Migration> = listOf(
            MIGRATION_1_2,
            MIGRATION_2_3,
            MIGRATION_3_4,
            MIGRATION_4_5,
            MIGRATION_5_6,
            MIGRATION_6_7,
            MIGRATION_7_8,
            MIGRATION_8_9,
            MIGRATION_9_10,
            MIGRATION_10_11,
            MIGRATION_11_12,
            MIGRATION_12_13,
            MIGRATION_13_14,
            MIGRATION_14_15,
            MIGRATION_15_16,
            MIGRATION_16_17,
            MIGRATION_17_18,
            MIGRATION_18_19,
            MIGRATION_19_20,
            MIGRATION_20_21,
            MIGRATION_21_22,
            MIGRATION_22_23,
            MIGRATION_23_24,
            MIGRATION_24_25,
            MIGRATION_25_26,
            MIGRATION_26_27,
            MIGRATION_27_28,
            MIGRATION_28_29,
            MIGRATION_29_30,
            MIGRATION_30_31,
            MIGRATION_31_32,
            MIGRATION_32_33,
            MIGRATION_33_34,
            MIGRATION_34_35,
            MIGRATION_35_36,
            MIGRATION_36_37,
            MIGRATION_37_38,
            MIGRATION_38_39,
            MIGRATION_39_40,
            MIGRATION_40_41,
            MIGRATION_41_42,
            MIGRATION_42_43,
            MIGRATION_43_44,
            MIGRATION_44_45,
            MIGRATION_45_46,
            MIGRATION_46_47,
            MIGRATION_47_48,
            MIGRATION_48_49,
            MIGRATION_49_50,
            MIGRATION_50_51,
            MIGRATION_51_52,
            MIGRATION_52_53,
            MIGRATION_53_54,
        )

        @OptIn(androidx.room.ExperimentalRoomApi::class)
        fun build(context: Context, name: String = NAME): SkativeDatabase =
            Room.databaseBuilder(context.applicationContext, SkativeDatabase::class.java, name)
                .setAutoCloseTimeout(2, java.util.concurrent.TimeUnit.MINUTES)
                .addMigrations(*MIGRATIONS.toTypedArray())
                // No fallbackToDestructiveMigration: every migration 1->23
                // exists (MIGRATIONS, enforced by SkativeDatabaseMigrationsTest),
                // so a schema bump that forgets one now fails the build loudly
                // instead of silently wiping a rider's scrapbook on their next
                // launch, which is what the fallback used to do.
                .build()
    }
}
