package com.offgrid.mesh.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

object Status {
    const val PENDING = 0
    const val SENT = 1
    const val FAILED = 3
    const val RECEIVED = 4
}

object Kind {
    const val TEXT = 1
    const val FILE = 2
}

@Entity(tableName = "peers")
class PeerEntity(
    @PrimaryKey val id: String,
    val name: String,
    val dsaPub: ByteArray,
    val kemPub: ByteArray,          // فارغ حتى يصل Announce/مصافحة
    val firstSeen: Long,
    val lastSeen: Long,
)

/** نص الرسالة واسم الملف مخزّنان مشفّرين (AES-256-GCM) داخل الحقل body. */
@Entity(tableName = "messages", indices = [Index("peerId"), Index("expireAt")])
class MessageEntity(
    @PrimaryKey val msgId: String,
    val peerId: String,
    val outgoing: Boolean,
    val kind: Int,
    val body: ByteArray,
    val fileId: String?,
    val fileSize: Long,
    val fileMime: String?,
    val createdAt: Long,
    val status: Int,
    val ephMode: Int,
    val ephSecs: Int,
    val expireAt: Long?,
    val readAt: Long?,
    val pendingEnvelope: ByteArray?,
)

@Dao
interface PeerDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun upsert(p: PeerEntity)
    @Query("SELECT * FROM peers WHERE id = :id") suspend fun get(id: String): PeerEntity?
    @Query("SELECT * FROM peers ORDER BY lastSeen DESC") fun all(): Flow<List<PeerEntity>>
    @Query("DELETE FROM peers WHERE id = :id") suspend fun delete(id: String)
}

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insert(m: MessageEntity): Long
    @Query("SELECT * FROM messages WHERE peerId = :peer ORDER BY createdAt ASC") fun conversation(peer: String): Flow<List<MessageEntity>>
    @Query("SELECT * FROM messages WHERE msgId = :id") suspend fun get(id: String): MessageEntity?
    @Query("UPDATE messages SET status = :status, pendingEnvelope = NULL WHERE msgId = :id")
    suspend fun setStatus(id: String, status: Int)
    @Query("SELECT * FROM messages WHERE status = 0 AND pendingEnvelope IS NOT NULL") suspend fun pending(): List<MessageEntity>
    @Query("SELECT * FROM messages WHERE peerId = :peer AND outgoing = 0 AND readAt IS NULL") suspend fun unread(peer: String): List<MessageEntity>
    @Query("UPDATE messages SET readAt = :readAt, expireAt = :expireAt WHERE msgId = :id")
    suspend fun markRead(id: String, readAt: Long, expireAt: Long?)
    @Query("UPDATE messages SET expireAt = :expireAt WHERE msgId = :id") suspend fun setExpire(id: String, expireAt: Long)
    @Query("SELECT * FROM messages WHERE expireAt IS NOT NULL AND expireAt <= :now") suspend fun expired(now: Long): List<MessageEntity>
    @Query("DELETE FROM messages WHERE msgId = :id") suspend fun delete(id: String)
    @Query("SELECT fileId FROM messages WHERE peerId = :peer AND fileId IS NOT NULL") suspend fun fileIds(peer: String): List<String>
    @Query("DELETE FROM messages WHERE peerId = :peer") suspend fun deleteForPeer(peer: String)
}

@Database(entities = [PeerEntity::class, MessageEntity::class], version = 1, exportSchema = false)
abstract class MeshDatabase : RoomDatabase() {
    abstract fun peers(): PeerDao
    abstract fun messages(): MessageDao
}
