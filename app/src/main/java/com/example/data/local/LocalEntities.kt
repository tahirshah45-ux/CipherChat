package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class SyncStatus(val wireValue: String) {
    QUEUED_OFFLINE("queued_offline"),
    SYNCING("syncing"),
    SYNCED("sent"),
    DELIVERED("delivered"),
    READ("read"),
    FAILED("failed");

    companion object {
        fun fromStorage(raw: String?): SyncStatus {
            return entries.firstOrNull { it.name.equals(raw, ignoreCase = true) || it.wireValue.equals(raw, ignoreCase = true) }
                ?: QUEUED_OFFLINE
        }
    }
}

/**
 * Local Room SQLite representation of a dedicated 1:1 paired channel.
 * Stores partner identity public key and Safety Number locally so encryption,
 * decryption, and offline composition work seamlessly without network access.
 */
@Entity(
    tableName = "peer_channels",
    indices = [Index(value = ["ownerUid", "lastMessageAtMs"])]
)
data class PeerChannelEntity(
    @PrimaryKey val pairId: String,
    val ownerUid: String,
    val partnerUid: String,
    val partnerName: String,
    val partnerCipherCode: String,
    val partnerPublicKeyB64: String,
    val safetyNumber: String,
    val verifiedLocally: Boolean = false,
    val selfVault: Boolean = false,
    val lastMessageAtMs: Long = 0L,
    val unreadCount: Int = 0,
    val syncedToCloud: Boolean = false
)

/**
 * Local Room SQLite encrypted message table.
 * ZERO PLAINTEXT IS STORED ON DISK: every row holds only AES-256-GCM ciphertext,
 * 96-bit IV, and 128-bit HKDF per-message salt, plus offline outbox sync state.
 */
@Entity(
    tableName = "encrypted_messages",
    indices = [
        Index(value = ["pairId", "clientCreatedAtMs"]),
        Index(value = ["ownerUid", "syncStatus"])
    ]
)
data class EncryptedMessageEntity(
    @PrimaryKey val messageId: String,
    val pairId: String,
    val ownerUid: String,
    val senderUid: String,
    val recipientUid: String,
    val ciphertextB64: String,
    val ivB64: String,
    val saltB64: String,
    val keyVersion: Int = 1,
    val clientCreatedAtMs: Long,
    val syncStatus: String = SyncStatus.QUEUED_OFFLINE.name,
    val retryCount: Int = 0,
    val lastSyncError: String? = null
)
