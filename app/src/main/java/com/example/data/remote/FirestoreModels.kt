package com.example.data.remote

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

@Keep
@IgnoreExtraProperties
data class UserProfileDoc(
    @DocumentId val id: String = "",
    val userId: String = "",
    val displayName: String = "",
    val cipherCode: String = "",
    val publicKeyB64: String = "",
    val keyFingerprint: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class KeyDirectoryDoc(
    @DocumentId val id: String = "",
    val uid: String = "",
    val cipherCode: String = "",
    val displayName: String = "",
    val publicKeyB64: String = "",
    val keyFingerprint: String = "",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class ConversationDoc(
    @DocumentId val id: String = "",
    val initiatorUid: String = "",
    val initiatorName: String = "",
    val initiatorCipherCode: String = "",
    val initiatorPublicKeyB64: String = "",
    val partnerUid: String = "",
    val partnerName: String = "",
    val partnerCipherCode: String = "",
    val partnerPublicKeyB64: String = "",
    val participantUids: List<String> = emptyList(),
    val messageCount: Long = 0L,
    @ServerTimestamp val lastMessageAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)

@Keep
@IgnoreExtraProperties
data class EncryptedMessageDoc(
    @DocumentId val id: String = "",
    val pairId: String = "",
    val senderUid: String = "",
    val recipientUid: String = "",
    val participantUids: List<String> = emptyList(),
    val ciphertextB64: String = "",
    val ivB64: String = "",
    val saltB64: String = "",
    val keyVersion: Long = 1L,
    val clientCreatedAtMs: Long = 0L,
    val status: String = "sent",
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null
)
