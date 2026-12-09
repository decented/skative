package dev.forgesworn.skative.data.export

import java.security.MessageDigest

/**
 * A stand-in for "has anything the next automatic backup would write
 * changed since the last one" (decisions-v0.2 §35 session 4, decision 2):
 * a sha256 of the serialized export manifest -- the actual database content
 * [ScrapbookExporter] writes -- plus everything else that changes what the
 * zip would contain without changing the manifest itself: which folder it is
 * going to, whether the identity is included, which sports are enabled, and
 * the manifest's own schema version (review round 1, P1-1 and P1-2).
 *
 * A row count and a recency column (the original design) missed an *edit* to
 * an existing row outright -- a caption fixed, a spot's opening hours
 * corrected -- since neither changes the count and not every table has an
 * `updatedAt`. Media files are not hashed directly: every row that names one
 * carries its own content hash (a clip's sha256, a blob's), so a manifest
 * that has not changed means no media a restore would care about has either.
 */
object BackupFingerprint {

    /** The export timestamp is not a fact about the scrapbook, and must not move the hash. */
    private const val FIXED_EXPORTED_AT = 0L

    suspend fun compute(
        exporter: ScrapbookExporter,
        enabledSports: Set<String>,
        folderId: String,
        includeIdentity: Boolean,
    ): String {
        val manifest = exporter.buildManifest(enabledSports, exportedAt = FIXED_EXPORTED_AT)
        val manifestJson = ScrapbookZip.json.encodeToString(ScrapbookManifest.serializer(), manifest)
        val input = buildString {
            append(MANIFEST_SCHEMA_VERSION)
            append('|')
            append(folderId)
            append('|')
            append(includeIdentity)
            append('|')
            append(enabledSports.sorted().joinToString(","))
            append('|')
            append(manifestJson)
        }
        return sha256Hex(input)
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
