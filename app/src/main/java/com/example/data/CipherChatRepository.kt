package com.example.data

import com.example.crypto.E2eeCryptoEngine
import com.example.crypto.IdentityKeyInfo
import com.example.data.local.CipherChatDatabase
import com.example.data.local.EncryptedMessageEntity
import com.example.data.local.PeerChannelEntity
import com.example.data.local.SyncStatus
import com.example.data.remote.ConversationDoc
import com.example.data.remote.EncryptedMessageDoc
import com.example.data.remote.FirestoreRelayDataSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class DecryptedMessage(
    val messageId: String,
    val pairId: String,
    val senderUid: String,
    val recipientUid: String,
    val plaintext: String,
    val decryptionFailed: Boolean,
    val ciphertextB64: String,
    val ivB64: String,
    val saltB64: String,
    val keyVersion: Int,
    val clientCreatedAtMs: Long,
    val syncStatus: SyncStatus,
    val retryCount: Int,
    val lastSyncError: String?
)

data class ChannelSummary(
    val channel: PeerChannelEntity,
    val lastMessagePreview: String?,
    val pendingOutboxCount: Int,
    val totalMessageCount: Int
)

data class OutboxFlushReport(
    val syncedCount: Int,
    val failedCount: Int,
    val lastError: String?
)

/**
 * Offline-first E2EE repository.
 *
 * Local Room SQLite is the single source of truth for UI rendering (stores ONLY ciphertext).
 * Outbound messages are encrypted on-device, written to Room with QUEUED_OFFLINE, and flushed
 * idempotently to Firestore when connectivity is available.
 * Inbound Firestore snapshots are upserted into Room so offline reading always works.
 */
class CipherChatRepository(
    private val localDb: CipherChatDatabase,
    private val relay: FirestoreRelayDataSource,
    private val crypto: E2eeCryptoEngine
) {
    private val channelDao = localDb.peerChannelDao()
    private val messageDao = localDb.encryptedMessageDao()
    private val flushMutex = Mutex()
    private val decryptedCache = ConcurrentHashMap<String, String>()

    suspend fun initializeIdentity(uid: String, displayName: String, canSyncOnline: Boolean): IdentityKeyInfo {
        val identity = crypto.getOrCreateIdentity(uid)
        if (canSyncOnline) {
            relay.upsertUserIdentity(
                displayName = displayName,
                cipherCode = identity.cipherCode,
                publicKeyB64 = identity.publicKeyB64,
                keyFingerprint = identity.keyFingerprint
            )
        }
        return identity
    }

    suspend fun publishIdentityToCloud(identity: IdentityKeyInfo, displayName: String): Result<Unit> {
        return relay.upsertUserIdentity(
            displayName = displayName,
            cipherCode = identity.cipherCode,
            publicKeyB64 = identity.publicKeyB64,
            keyFingerprint = identity.keyFingerprint
        )
    }

    fun observeChannelsWithSummaries(ownerUid: String): Flow<List<ChannelSummary>> {
        return combine(
            channelDao.observeChannels(ownerUid),
            messageDao.observeAllMessagesForUser(ownerUid)
        ) { channels, allMessages ->
            val grouped = allMessages.groupBy { it.pairId }
            channels.map { channel ->
                val msgs = grouped[channel.pairId].orEmpty()
                val latest = msgs.firstOrNull() // ordered DESC by clientCreatedAtMs
                val preview = latest?.let { entity ->
                    decryptForDisplay(ownerUid, channel.partnerPublicKeyB64, entity).first
                }
                val pending = msgs.count {
                    val st = SyncStatus.fromStorage(it.syncStatus)
                    st == SyncStatus.QUEUED_OFFLINE || st == SyncStatus.SYNCING || st == SyncStatus.FAILED
                }
                ChannelSummary(
                    channel = channel,
                    lastMessagePreview = preview,
                    pendingOutboxCount = pending,
                    totalMessageCount = msgs.size
                )
            }
        }
    }

    fun observeDecryptedMessages(
        ownerUid: String,
        channel: PeerChannelEntity
    ): Flow<List<DecryptedMessage>> {
        return messageDao.observeMessagesForChannel(channel.pairId, ownerUid)
            .combine(kotlinx.coroutines.flow.flowOf(channel.partnerPublicKeyB64)) { entities, partnerPub ->
                entities.map { entity ->
                    val (plaintext, failed) = decryptForDisplay(ownerUid, partnerPub, entity)
                    DecryptedMessage(
                        messageId = entity.messageId,
                        pairId = entity.pairId,
                        senderUid = entity.senderUid,
                        recipientUid = entity.recipientUid,
                        plaintext = plaintext,
                        decryptionFailed = failed,
                        ciphertextB64 = entity.ciphertextB64,
                        ivB64 = entity.ivB64,
                        saltB64 = entity.saltB64,
                        keyVersion = entity.keyVersion,
                        clientCreatedAtMs = entity.clientCreatedAtMs,
                        syncStatus = SyncStatus.fromStorage(entity.syncStatus),
                        retryCount = entity.retryCount,
                        lastSyncError = entity.lastSyncError
                    )
                }
            }
    }

    fun observePendingOutboxCount(ownerUid: String): Flow<Int> =
        messageDao.observePendingOutboxCount(ownerUid)

    fun observeTotalStoredCount(ownerUid: String): Flow<Int> =
        messageDao.observeTotalStoredCount(ownerUid)

    fun observeCloudConversations(currentUserId: String): Flow<List<ConversationDoc>> =
        relay.observeConversations(currentUserId)

    fun observeCloudMessages(pairId: String, currentUserId: String): Flow<List<EncryptedMessageDoc>> =
        relay.observeMessages(pairId, currentUserId)

    suspend fun ingestCloudConversations(
        ownerUid: String,
        localPublicKeyB64: String,
        docs: List<ConversationDoc>
    ) = withContext(Dispatchers.IO) {
        for (doc in docs) {
            val isInitiator = doc.initiatorUid == ownerUid
            val selfVault = doc.initiatorUid == doc.partnerUid
            val partnerUid = if (isInitiator) doc.partnerUid else doc.initiatorUid
            val partnerName = if (selfVault) "Personal Encrypted Vault" else {
                if (isInitiator) doc.partnerName else doc.initiatorName
            }
            val partnerCode = if (isInitiator) doc.partnerCipherCode else doc.initiatorCipherCode
            val partnerPub = if (isInitiator) doc.partnerPublicKeyB64 else doc.initiatorPublicKeyB64
            if (partnerPub.isBlank() || doc.id.isBlank()) continue

            val existing = channelDao.getChannel(doc.id, ownerUid)
            val safetyNumber = E2eeCryptoEngine.computeSafetyNumber(localPublicKeyB64, partnerPub)
            val remoteTs = doc.lastMessageAt?.toDate()?.time ?: doc.createdAt?.toDate()?.time ?: System.currentTimeMillis()
            val mergedTs = maxOf(existing?.lastMessageAtMs ?: 0L, remoteTs)

            channelDao.upsertChannel(
                PeerChannelEntity(
                    pairId = doc.id,
                    ownerUid = ownerUid,
                    partnerUid = partnerUid,
                    partnerName = partnerName,
                    partnerCipherCode = partnerCode,
                    partnerPublicKeyB64 = partnerPub,
                    safetyNumber = safetyNumber,
                    verifiedLocally = existing?.verifiedLocally ?: selfVault,
                    selfVault = selfVault,
                    lastMessageAtMs = mergedTs,
                    unreadCount = existing?.unreadCount ?: 0,
                    syncedToCloud = true
                )
            )
        }
    }

    suspend fun ingestCloudMessages(
        ownerUid: String,
        pairId: String,
        docs: List<EncryptedMessageDoc>,
        markPartnerMessagesRead: Boolean
    ) = withContext(Dispatchers.IO) {
        var latestTs = 0L
        for (doc in docs) {
            if (doc.id.isBlank() || doc.ciphertextB64.isBlank()) continue
            val ts = if (doc.clientCreatedAtMs > 0L) {
                doc.clientCreatedAtMs
            } else {
                doc.createdAt?.toDate()?.time ?: System.currentTimeMillis()
            }
            if (ts > latestTs) latestTs = ts

            val remoteStatus = SyncStatus.fromStorage(doc.status)
            val existing = messageDao.getMessageById(doc.id)
            if (existing == null) {
                messageDao.upsertMessage(
                    EncryptedMessageEntity(
                        messageId = doc.id,
                        pairId = pairId,
                        ownerUid = ownerUid,
                        senderUid = doc.senderUid,
                        recipientUid = doc.recipientUid,
                        ciphertextB64 = doc.ciphertextB64,
                        ivB64 = doc.ivB64,
                        saltB64 = doc.saltB64,
                        keyVersion = doc.keyVersion.toInt().coerceAtLeast(1),
                        clientCreatedAtMs = ts,
                        syncStatus = remoteStatus.name,
                        retryCount = 0,
                        lastSyncError = null
                    )
                )
            } else if (existing.syncStatus != SyncStatus.READ.name) {
                messageDao.updateStatus(doc.id, remoteStatus.name)
            }

            // Send read receipt for partner's incoming messages when viewing the thread
            if (markPartnerMessagesRead &&
                doc.senderUid != ownerUid &&
                doc.status != "read"
            ) {
                relay.markMessageRead(pairId, doc.id)
                messageDao.updateStatus(doc.id, SyncStatus.READ.name)
            }
        }
        if (latestTs > 0L) {
            val channel = channelDao.getChannel(pairId, ownerUid)
            if (channel != null && latestTs > channel.lastMessageAtMs) {
                channelDao.updateLastMessageAt(pairId, ownerUid, latestTs)
            }
        }
    }

    /**
     * Pairs with a dedicated person by their exact Cipher ID (e.g. CCH-XXXX-XXXX).
     * Resolves their EC P-256 public key from /key_directory/{cipherCode}, computes
     * the symmetric Safety Number, stores locally in Room, and initializes the cloud channel.
     */
    suspend fun pairWithDedicatedPartner(
        identity: IdentityKeyInfo,
        localDisplayName: String,
        partnerCipherCodeInput: String
    ): Result<PeerChannelEntity> {
        val code = partnerCipherCodeInput.trim().uppercase()
        if (code == identity.cipherCode) {
            return openPersonalVault(identity, localDisplayName, canSyncOnline = true)
        }
        val lookup = relay.lookupPartnerByCipherCode(code)
        val partner = lookup.getOrElse { return Result.failure(it) }
            ?: return Result.failure(
                IllegalArgumentException("No CipherChat user found with Cipher ID \"$code\". Check the code and ask your partner to sign in first.")
            )

        val pairId = E2eeCryptoEngine.computePairId(identity.uid, partner.uid)
        val safetyNumber = E2eeCryptoEngine.computeSafetyNumber(identity.publicKeyB64, partner.publicKeyB64)
        val now = System.currentTimeMillis()

        val cloudResult = relay.ensureConversationExists(
            pairId = pairId,
            initiatorName = localDisplayName,
            initiatorCipherCode = identity.cipherCode,
            initiatorPublicKeyB64 = identity.publicKeyB64,
            partnerUid = partner.uid,
            partnerName = partner.displayName,
            partnerCipherCode = partner.cipherCode,
            partnerPublicKeyB64 = partner.publicKeyB64
        )

        val entity = PeerChannelEntity(
            pairId = pairId,
            ownerUid = identity.uid,
            partnerUid = partner.uid,
            partnerName = partner.displayName,
            partnerCipherCode = partner.cipherCode,
            partnerPublicKeyB64 = partner.publicKeyB64,
            safetyNumber = safetyNumber,
            verifiedLocally = false,
            selfVault = false,
            lastMessageAtMs = now,
            unreadCount = 0,
            syncedToCloud = cloudResult.isSuccess
        )
        channelDao.upsertChannel(entity)
        return Result.success(entity)
    }

    /**
     * Opens or creates the user's Personal Encrypted Vault (real ECDH + HKDF + AES-256-GCM to self).
     * Works completely offline and syncs encrypted envelopes to Firestore once online.
     */
    suspend fun openPersonalVault(
        identity: IdentityKeyInfo,
        localDisplayName: String,
        canSyncOnline: Boolean
    ): Result<PeerChannelEntity> {
        val pairId = E2eeCryptoEngine.computePairId(identity.uid, identity.uid)
        val existing = channelDao.getChannel(pairId, identity.uid)
        val safetyNumber = E2eeCryptoEngine.computeSafetyNumber(identity.publicKeyB64, identity.publicKeyB64)

        var synced = existing?.syncedToCloud ?: false
        if (canSyncOnline && !synced) {
            val res = relay.ensureConversationExists(
                pairId = pairId,
                initiatorName = localDisplayName,
                initiatorCipherCode = identity.cipherCode,
                initiatorPublicKeyB64 = identity.publicKeyB64,
                partnerUid = identity.uid,
                partnerName = "Personal Encrypted Vault",
                partnerCipherCode = identity.cipherCode,
                partnerPublicKeyB64 = identity.publicKeyB64
            )
            synced = res.isSuccess
        }

        val entity = existing?.copy(syncedToCloud = synced) ?: PeerChannelEntity(
            pairId = pairId,
            ownerUid = identity.uid,
            partnerUid = identity.uid,
            partnerName = "Personal Encrypted Vault",
            partnerCipherCode = identity.cipherCode,
            partnerPublicKeyB64 = identity.publicKeyB64,
            safetyNumber = safetyNumber,
            verifiedLocally = true,
            selfVault = true,
            lastMessageAtMs = System.currentTimeMillis(),
            unreadCount = 0,
            syncedToCloud = synced
        )
        channelDao.upsertChannel(entity)
        return Result.success(entity)
    }

    /**
     * Write-Local-First encrypted message composition.
     * 1. Encrypts plaintext with unique HKDF-SHA256 derived AES-256-GCM key + random IV/salt + AAD.
     * 2. Persists ONLY ciphertext into Room SQLite with status QUEUED_OFFLINE.
     * 3. Updates local channel timestamp.
     * Works 100% offline with zero network dependency.
     */
    suspend fun queueEncryptedMessage(
        ownerUid: String,
        channel: PeerChannelEntity,
        rawPlaintext: String
    ): Result<EncryptedMessageEntity> {
        val trimmed = rawPlaintext.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Message cannot be empty"))
        }
        if (trimmed.length > 4000) {
            return Result.failure(IllegalArgumentException("Message exceeds 4,000 character limit"))
        }

        return try {
            val messageId = UUID.randomUUID().toString()
            val nowMs = System.currentTimeMillis()
            val envelope = crypto.encryptMessage(
                localUid = ownerUid,
                pairId = channel.pairId,
                messageId = messageId,
                senderUid = ownerUid,
                partnerPublicKeyB64 = channel.partnerPublicKeyB64,
                plaintext = trimmed
            )

            val entity = EncryptedMessageEntity(
                messageId = messageId,
                pairId = channel.pairId,
                ownerUid = ownerUid,
                senderUid = ownerUid,
                recipientUid = channel.partnerUid,
                ciphertextB64 = envelope.ciphertextB64,
                ivB64 = envelope.ivB64,
                saltB64 = envelope.saltB64,
                keyVersion = envelope.keyVersion,
                clientCreatedAtMs = nowMs,
                syncStatus = SyncStatus.QUEUED_OFFLINE.name,
                retryCount = 0,
                lastSyncError = null
            )

            // Cache decrypted text in volatile memory for instant UI rendering
            decryptedCache[messageId] = trimmed
            messageDao.upsertMessage(entity)
            channelDao.updateLastMessageAt(channel.pairId, ownerUid, nowMs)
            Result.success(entity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Flushes all locally queued offline encrypted messages to Firestore in strict FIFO order.
     * Uses deterministic UUID document IDs for idempotency so retries never duplicate messages.
     */
    suspend fun flushPendingOutbox(
        identity: IdentityKeyInfo,
        localDisplayName: String
    ): OutboxFlushReport = flushMutex.withLock {
        var syncedCount = 0
        var failedCount = 0
        var lastError: String? = null

        // Step 1: Ensure any offline-created channels exist in Firestore before uploading messages
        val unsyncedChannels = channelDao.getUnsyncedChannels(identity.uid)
        for (channel in unsyncedChannels) {
            val result = relay.ensureConversationExists(
                pairId = channel.pairId,
                initiatorName = localDisplayName,
                initiatorCipherCode = identity.cipherCode,
                initiatorPublicKeyB64 = identity.publicKeyB64,
                partnerUid = channel.partnerUid,
                partnerName = channel.partnerName,
                partnerCipherCode = channel.partnerCipherCode,
                partnerPublicKeyB64 = channel.partnerPublicKeyB64
            )
            if (result.isSuccess) {
                channelDao.markSyncedToCloud(channel.pairId, identity.uid)
            }
        }

        // Step 2: Upload all QUEUED_OFFLINE / FAILED encrypted envelopes in FIFO order
        val pendingMessages = messageDao.getPendingOutboxMessages(identity.uid)
        for (msg in pendingMessages) {
            messageDao.updateSyncState(msg.messageId, SyncStatus.SYNCING.name, msg.retryCount, null)

            // Ensure parent channel exists remotely
            val channel = channelDao.getChannel(msg.pairId, identity.uid)
            if (channel != null && !channel.syncedToCloud) {
                val ensureRes = relay.ensureConversationExists(
                    pairId = channel.pairId,
                    initiatorName = localDisplayName,
                    initiatorCipherCode = identity.cipherCode,
                    initiatorPublicKeyB64 = identity.publicKeyB64,
                    partnerUid = channel.partnerUid,
                    partnerName = channel.partnerName,
                    partnerCipherCode = channel.partnerCipherCode,
                    partnerPublicKeyB64 = channel.partnerPublicKeyB64
                )
                if (ensureRes.isSuccess) {
                    channelDao.markSyncedToCloud(channel.pairId, identity.uid)
                }
            }

            val uploadResult = relay.uploadEncryptedMessage(
                pairId = msg.pairId,
                messageId = msg.messageId,
                recipientUid = msg.recipientUid,
                ciphertextB64 = msg.ciphertextB64,
                ivB64 = msg.ivB64,
                saltB64 = msg.saltB64,
                keyVersion = msg.keyVersion,
                clientCreatedAtMs = msg.clientCreatedAtMs
            )

            if (uploadResult.isSuccess) {
                messageDao.updateSyncState(msg.messageId, SyncStatus.SYNCED.name, msg.retryCount, null)
                syncedCount++
            } else {
                val errMsg = uploadResult.exceptionOrNull()?.localizedMessage ?: "Network unavailable"
                val nextRetry = msg.retryCount + 1
                val nextStatus = if (nextRetry >= 3) SyncStatus.FAILED else SyncStatus.QUEUED_OFFLINE
                messageDao.updateSyncState(msg.messageId, nextStatus.name, nextRetry, errMsg)
                failedCount++
                lastError = errMsg
            }
        }

        OutboxFlushReport(syncedCount = syncedCount, failedCount = failedCount, lastError = lastError)
    }

    suspend fun toggleChannelVerified(ownerUid: String, pairId: String, verified: Boolean) {
        channelDao.setVerifiedLocally(pairId, ownerUid, verified)
    }

    suspend fun resetUnread(ownerUid: String, pairId: String) {
        channelDao.updateUnreadCount(pairId, ownerUid, 0)
    }

    fun clearDecryptedCache(): Int {
        val count = decryptedCache.size
        decryptedCache.clear()
        return count
    }

    fun decryptedCacheCount(): Int = decryptedCache.size

    private suspend fun decryptForDisplay(
        ownerUid: String,
        partnerPublicKeyB64: String,
        entity: EncryptedMessageEntity
    ): Pair<String, Boolean> {
        decryptedCache[entity.messageId]?.let { return it to false }

        val decrypted = crypto.decryptMessage(
            localUid = ownerUid,
            pairId = entity.pairId,
            messageId = entity.messageId,
            senderUid = entity.senderUid,
            partnerPublicKeyB64 = partnerPublicKeyB64,
            ciphertextB64 = entity.ciphertextB64,
            ivB64 = entity.ivB64,
            saltB64 = entity.saltB64
        )
        return decrypted.fold(
            onSuccess = { text ->
                decryptedCache[entity.messageId] = text
                text to false
            },
            onFailure = {
                "[Encrypted with another device key — cannot decrypt]" to true
            }
        )
    }
}
