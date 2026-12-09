package dev.forgesworn.skative.data.db

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

/** A durable render, independent of its source claims. Paths and keys never go on the public wire. */
@Serializable
@Entity(tableName = "parts", indices = [Index(value = ["ownerPubkey", "createdAt"])])
data class PartEntity(
    @PrimaryKey val id: String,
    val ownerPubkey: String,
    val title: String,
    val sport: String,
    val filePath: String,
    val posterPath: String?,
    val durationMs: Long,
    val width: Int,
    val height: Int,
    val chapters: String,
    val renderSha256: String = "",
    val hasMusic: Boolean,
    val notForU18: Boolean,
    val visibility: String,
    val createdAt: Long,
    val revision: Long = 0,
    val lastEventAt: Long = 0,
    val publishedAt: Long? = null,
    val publishedTier: String? = null,
    val blobHash: String? = null,
    val blobUrl: String? = null,
    val posterHash: String? = null,
    val posterUrl: String? = null,
    val contentKeyHex: String? = null,
    val blobServer: String? = null,
    val blobReady: Boolean = false,
    val posterReady: Boolean = false,
    val manifestEventId: String? = null,
    /** Every signed public video trace, retained until its accepted withdrawal. */
    val videoEventIds: String = "[]",
)

/** A received manifest, keyed by its author's coordinate rather than its changing blob. */
@Serializable
@Entity(tableName = "remote_parts", indices = [Index("authorPubkey"), Index("createdAt")])
data class RemotePartEntity(
    @PrimaryKey val address: String,
    val authorPubkey: String,
    val partId: String,
    val title: String,
    val sport: String,
    val clipHash: String,
    val clipUrl: String,
    val imageUrl: String?,
    val contentKeyHex: String?,
    val chunkSize: Int?,
    val chapters: String,
    val durationMs: Long,
    val notForU18: Boolean,
    val arrivedPublic: Boolean,
    val createdAt: Long,
    val receivedAt: Long,
    val eventId: String?,
    val eventJson: String,
)

@Dao
interface PartDao {
    @Upsert suspend fun upsert(part: PartEntity)
    @Query("SELECT * FROM parts WHERE id = :id") suspend fun byId(id: String): PartEntity?
    @Query("SELECT * FROM parts WHERE id = :id") fun observeOne(id: String): Flow<PartEntity?>
    @Query("SELECT * FROM parts WHERE ownerPubkey = :owner AND sport = :sport ORDER BY createdAt DESC")
    fun observeFor(owner: String, sport: String): Flow<List<PartEntity>>
    @Query("SELECT * FROM parts") suspend fun all(): List<PartEntity>
    @Query("SELECT (SELECT COUNT(*) FROM claims WHERE blobSha256 = :hash OR stickerUrl LIKE '%' || :hash || '%') + (SELECT COUNT(*) FROM trains WHERE blobHash = :hash OR stickerHash = :hash) + (SELECT COUNT(*) FROM tutorial_videos WHERE blobHash = :hash)")
    suspend fun otherBlobReferences(hash: String): Int
    @Query("DELETE FROM parts WHERE id = :id") suspend fun delete(id: String)
    @Query("UPDATE parts SET visibility = :tier, notForU18 = :u18, revision = revision + 1 WHERE id = :id AND ownerPubkey = :owner")
    suspend fun setTier(id: String, owner: String, tier: String, u18: Boolean): Int
}

@Dao
interface RemotePartDao {
    @Upsert suspend fun upsert(part: RemotePartEntity)
    @Query("SELECT * FROM remote_parts WHERE address = :address") suspend fun byAddress(address: String): RemotePartEntity?
    @Query("SELECT * FROM remote_parts WHERE address = :address") fun observeOne(address: String): Flow<RemotePartEntity?>
    @Query("SELECT * FROM remote_parts WHERE authorPubkey IN (:authors) ORDER BY createdAt DESC")
    fun observeForAuthors(authors: List<String>): Flow<List<RemotePartEntity>>
    @Query("SELECT * FROM remote_parts WHERE authorPubkey = :author") fun observeByAuthor(author: String): Flow<List<RemotePartEntity>>
    @Query("SELECT * FROM remote_parts") suspend fun all(): List<RemotePartEntity>
    @Query("DELETE FROM remote_parts WHERE address = :address") suspend fun delete(address: String)
    @Query("DELETE FROM remote_parts WHERE authorPubkey NOT IN (:keep)") suspend fun deleteExceptAuthors(keep: List<String>)
}
