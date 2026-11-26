package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PeerChannelDao {
    @Query("SELECT * FROM peer_channels WHERE ownerUid = :ownerUid ORDER BY lastMessageAtMs DESC")
    fun observeChannels(ownerUid: String): Flow<List<PeerChannelEntity>>

    @Query("SELECT * FROM peer_channels WHERE pairId = :pairId AND ownerUid = :ownerUid LIMIT 1")
    suspend fun getChannel(pairId: String, ownerUid: String): PeerChannelEntity?

    @Query("SELECT * FROM peer_channels WHERE ownerUid = :ownerUid AND syncedToCloud = 0")
    suspend fun getUnsyncedChannels(ownerUid: String): List<PeerChannelEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertChannel(channel: PeerChannelEntity)

    @Query("UPDATE peer_channels SET verifiedLocally = :verified WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun setVerifiedLocally(pairId: String, ownerUid: String, verified: Boolean)

    @Query("UPDATE peer_channels SET lastMessageAtMs = :timestampMs WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun updateLastMessageAt(pairId: String, ownerUid: String, timestampMs: Long)

    @Query("UPDATE peer_channels SET unreadCount = :count WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun updateUnreadCount(pairId: String, ownerUid: String, count: Int)

    @Query("UPDATE peer_channels SET syncedToCloud = 1 WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun markSyncedToCloud(pairId: String, ownerUid: String)

    @Query("DELETE FROM peer_channels WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun deleteChannel(pairId: String, ownerUid: String)
}

@Dao
interface EncryptedMessageDao {
    @Query(
        "SELECT * FROM encrypted_messages WHERE pairId = :pairId AND ownerUid = :ownerUid ORDER BY clientCreatedAtMs ASC"
    )
    fun observeMessagesForChannel(pairId: String, ownerUid: String): Flow<List<EncryptedMessageEntity>>

    @Query("SELECT * FROM encrypted_messages WHERE ownerUid = :ownerUid ORDER BY clientCreatedAtMs DESC")
    fun observeAllMessagesForUser(ownerUid: String): Flow<List<EncryptedMessageEntity>>

    @Query(
        "SELECT COUNT(*) FROM encrypted_messages WHERE ownerUid = :ownerUid AND syncStatus IN ('QUEUED_OFFLINE', 'SYNCING', 'FAILED')"
    )
    fun observePendingOutboxCount(ownerUid: String): Flow<Int>

    @Query("SELECT COUNT(*) FROM encrypted_messages WHERE ownerUid = :ownerUid")
    fun observeTotalStoredCount(ownerUid: String): Flow<Int>

    @Query(
        "SELECT * FROM encrypted_messages WHERE ownerUid = :ownerUid AND syncStatus IN ('QUEUED_OFFLINE', 'FAILED') ORDER BY clientCreatedAtMs ASC"
    )
    suspend fun getPendingOutboxMessages(ownerUid: String): List<EncryptedMessageEntity>

    @Query("SELECT * FROM encrypted_messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getMessageById(messageId: String): EncryptedMessageEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(message: EncryptedMessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertIfAbsent(message: EncryptedMessageEntity): Long

    @Query(
        "UPDATE encrypted_messages SET syncStatus = :status, retryCount = :retryCount, lastSyncError = :error WHERE messageId = :messageId"
    )
    suspend fun updateSyncState(messageId: String, status: String, retryCount: Int, error: String?)

    @Query("UPDATE encrypted_messages SET syncStatus = :status WHERE messageId = :messageId")
    suspend fun updateStatus(messageId: String, status: String)

    @Query("DELETE FROM encrypted_messages WHERE pairId = :pairId AND ownerUid = :ownerUid")
    suspend fun deleteMessagesForChannel(pairId: String, ownerUid: String)
}
