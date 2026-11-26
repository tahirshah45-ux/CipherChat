package com.example.data.remote

import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

/**
 * Zero-knowledge Firestore relay data source.
 * Always receives a FirebaseFirestore instance configured with R.string.firestore_database_id.
 * Never handles plaintext messages; only public keys and AES-256-GCM encrypted envelopes.
 */
class FirestoreRelayDataSource(
    private val db: FirebaseFirestore,
    private val auth: FirebaseAuth = Firebase.auth
) {

    private fun requireUserId(): String {
        return auth.currentUser?.uid?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("User must be signed in with Google before accessing Firestore.")
    }

    suspend fun upsertUserIdentity(
        displayName: String,
        cipherCode: String,
        publicKeyB64: String,
        keyFingerprint: String
    ): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.failure(IllegalStateException("Not authenticated"))
        val safeName = displayName.trim().ifBlank { "Vault User" }.take(60)
        val userPath = "users/$uid"
        val dirPath = "key_directory/$cipherCode"

        return try {
            val activeUid = requireUserId()
            val userRef = db.collection("users").document(activeUid)
            val existingUser = userRef.get().await()
            if (existingUser.exists()) {
                userRef.update(
                    mapOf(
                        "displayName" to safeName,
                        "cipherCode" to cipherCode,
                        "publicKeyB64" to publicKeyB64,
                        "keyFingerprint" to keyFingerprint,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                userRef.set(
                    mapOf(
                        "userId" to activeUid,
                        "displayName" to safeName,
                        "cipherCode" to cipherCode,
                        "publicKeyB64" to publicKeyB64,
                        "keyFingerprint" to keyFingerprint,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }

            val dirRef = db.collection("key_directory").document(cipherCode)
            val existingDir = dirRef.get().await()
            if (existingDir.exists()) {
                dirRef.update(
                    mapOf(
                        "displayName" to safeName,
                        "publicKeyB64" to publicKeyB64,
                        "keyFingerprint" to keyFingerprint,
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            } else {
                dirRef.set(
                    mapOf(
                        "uid" to activeUid,
                        "cipherCode" to cipherCode,
                        "displayName" to safeName,
                        "publicKeyB64" to publicKeyB64,
                        "keyFingerprint" to keyFingerprint,
                        "createdAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "$userPath / $dirPath")
            Result.failure(e)
        }
    }

    suspend fun lookupPartnerByCipherCode(rawCipherCode: String): Result<KeyDirectoryDoc?> {
        val normalized = rawCipherCode.trim().uppercase()
        val path = "key_directory/$normalized"
        return try {
            requireUserId()
            require(normalized.matches(Regex("^[A-Z0-9\\-]{6,32}$"))) {
                "Invalid Cipher ID format. Expected e.g. CCH-XXXX-XXXX."
            }
            val snapshot = db.collection("key_directory").document(normalized).get().await()
            if (!snapshot.exists()) {
                Result.success(null)
            } else {
                Result.success(
                    snapshot.toObject(
                        KeyDirectoryDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.GET, path)
            Result.failure(e)
        }
    }

    suspend fun ensureConversationExists(
        pairId: String,
        initiatorName: String,
        initiatorCipherCode: String,
        initiatorPublicKeyB64: String,
        partnerUid: String,
        partnerName: String,
        partnerCipherCode: String,
        partnerPublicKeyB64: String
    ): Result<Unit> {
        val path = "conversations/$pairId"
        return try {
            val uid = requireUserId()
            val docRef = db.collection("conversations").document(pairId)
            val existing = runCatching { docRef.get().await() }.getOrNull()
            if (existing != null && existing.exists()) {
                return Result.success(Unit)
            }
            val participants = if (uid == partnerUid) listOf(uid) else listOf(uid, partnerUid).distinct()
            val payload = mapOf(
                "initiatorUid" to uid,
                "initiatorName" to initiatorName.trim().ifBlank { "Vault User" }.take(60),
                "initiatorCipherCode" to initiatorCipherCode,
                "initiatorPublicKeyB64" to initiatorPublicKeyB64,
                "partnerUid" to partnerUid,
                "partnerName" to partnerName.trim().ifBlank { "Partner" }.take(60),
                "partnerCipherCode" to partnerCipherCode,
                "partnerPublicKeyB64" to partnerPublicKeyB64,
                "participantUids" to participants,
                "messageCount" to 0L,
                "lastMessageAt" to FieldValue.serverTimestamp(),
                "createdAt" to FieldValue.serverTimestamp(),
                "updatedAt" to FieldValue.serverTimestamp()
            )
            docRef.set(payload).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, path)
            Result.failure(e)
        }
    }

    fun observeConversations(currentUserId: String): Flow<List<ConversationDoc>> = flow {
        val uid = requireUserId()
        check(uid == currentUserId) { "Authenticated user mismatch" }
        val path = "conversations"
        emitAll(
            db.collection("conversations")
                .whereArrayContains("participantUids", uid)
                .snapshots()
                .map { snap ->
                    snap.toObjects(
                        ConversationDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    fun observeMessages(pairId: String, currentUserId: String): Flow<List<EncryptedMessageDoc>> = flow {
        val uid = requireUserId()
        check(uid == currentUserId) { "Authenticated user mismatch" }
        val path = "conversations/$pairId/messages"
        emitAll(
            db.collection("conversations")
                .document(pairId)
                .collection("messages")
                .whereArrayContains("participantUids", uid)
                .snapshots()
                .map { snap ->
                    snap.toObjects(
                        EncryptedMessageDoc::class.java,
                        DocumentSnapshot.ServerTimestampBehavior.ESTIMATE
                    )
                }
                .catch { error ->
                    val firestoreError = generateSequence(error) { it.cause }
                        .filterIsInstance<FirebaseFirestoreException>()
                        .firstOrNull()
                    if (firestoreError == null && error is CancellationException) throw error
                    val exceptionToLog = firestoreError ?: (error as? Exception)
                    if (exceptionToLog != null && auth.currentUser?.uid == uid) {
                        handleFirestoreError(exceptionToLog, OperationType.LIST, path)
                    }
                    throw error
                }
        )
    }

    /**
     * Idempotently uploads an encrypted message envelope using its deterministic UUID as document ID.
     * Retries after connectivity recovery never duplicate messages.
     */
    suspend fun uploadEncryptedMessage(
        pairId: String,
        messageId: String,
        recipientUid: String,
        ciphertextB64: String,
        ivB64: String,
        saltB64: String,
        keyVersion: Int,
        clientCreatedAtMs: Long
    ): Result<Unit> {
        val msgPath = "conversations/$pairId/messages/$messageId"
        return try {
            val uid = requireUserId()
            require(messageId.isNotBlank() && pairId.isNotBlank()) { "Invalid message/pair ID" }
            val participants = if (uid == recipientUid) listOf(uid) else listOf(uid, recipientUid).distinct()

            val msgRef = db.collection("conversations")
                .document(pairId)
                .collection("messages")
                .document(messageId)

            val existing = runCatching { msgRef.get().await() }.getOrNull()
            if (existing == null || !existing.exists()) {
                val payload = mapOf(
                    "pairId" to pairId,
                    "senderUid" to uid,
                    "recipientUid" to recipientUid,
                    "participantUids" to participants,
                    "ciphertextB64" to ciphertextB64,
                    "ivB64" to ivB64,
                    "saltB64" to saltB64,
                    "keyVersion" to keyVersion.toLong(),
                    "clientCreatedAtMs" to clientCreatedAtMs,
                    "status" to "sent",
                    "createdAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp()
                )
                msgRef.set(payload).await()

                // Atomically bump conversation metadata (partial update)
                db.collection("conversations")
                    .document(pairId)
                    .update(
                        mapOf(
                            "messageCount" to FieldValue.increment(1L),
                            "lastMessageAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                    ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, msgPath)
            Result.failure(e)
        }
    }

    suspend fun markMessageRead(pairId: String, messageId: String): Result<Unit> {
        val path = "conversations/$pairId/messages/$messageId"
        return try {
            requireUserId()
            db.collection("conversations")
                .document(pairId)
                .collection("messages")
                .document(messageId)
                .update(
                    mapOf(
                        "status" to "read",
                        "updatedAt" to FieldValue.serverTimestamp()
                    )
                ).await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }
}
