package com.example.crypto

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.KeyGenerator
import javax.crypto.Mac
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private val Context.cryptoVaultDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "cipherchat_crypto_vault"
)

data class IdentityKeyInfo(
    val uid: String,
    val cipherCode: String,
    val publicKeyB64: String,
    val keyFingerprint: String,
    val hardwareBackedKeystore: Boolean
)

data class EncryptedEnvelope(
    val ciphertextB64: String,
    val ivB64: String,
    val saltB64: String,
    val keyVersion: Int = CURRENT_KEY_VERSION
) {
    companion object {
        const val CURRENT_KEY_VERSION = 1
    }
}

/**
 * End-to-End Encryption Engine for CipherChat.
 *
 * Architecture:
 * 1. Master Wrapping Key: Non-exportable AES-256-GCM key generated inside AndroidKeyStore.
 * 2. Identity Keypair: EC P-256 (secp256r1) generated on-device; PKCS#8 private key is
 *    wrapped (AES-256-GCM) by the AndroidKeyStore master key before persisting in DataStore.
 * 3. Session Root Key: ECDH(localPrivateKey, partnerPublicKey) -> HKDF-SHA256(salt=pairId).
 * 4. Per-Message Key: HKDF-SHA256(ikm=sessionRootKey, salt=16-byte random salt,
 *    info="CipherChat-v1-MsgKey|messageId|senderUid").
 * 5. Payload Encryption: AES-256-GCM (128-bit auth tag, 96-bit random IV) with AAD binding
 *    pairId, messageId, and senderUid to prevent replay or substitution attacks.
 */
class E2eeCryptoEngine(private val context: Context) {

    private val secureRandom = SecureRandom()

    suspend fun getOrCreateIdentity(uid: String): IdentityKeyInfo = withContext(Dispatchers.Default) {
        val privKeyPref = stringPreferencesKey("wrapped_priv_$uid")
        val privIvPref = stringPreferencesKey("wrapped_priv_iv_$uid")
        val pubKeyPref = stringPreferencesKey("pub_spki_$uid")
        val codePref = stringPreferencesKey("cipher_code_$uid")

        val prefs = context.cryptoVaultDataStore.data.first()
        val existingPub = prefs[pubKeyPref]
        val existingWrappedPriv = prefs[privKeyPref]
        val existingIv = prefs[privIvPref]
        val existingCode = prefs[codePref]

        val keystoreAlias = keystoreAliasFor(uid)
        val masterKey = getOrCreateKeystoreMasterKey(keystoreAlias)

        if (!existingPub.isNullOrBlank() &&
            !existingWrappedPriv.isNullOrBlank() &&
            !existingIv.isNullOrBlank() &&
            !existingCode.isNullOrBlank()
        ) {
            // Verify private key can still be unwrapped cleanly
            val unwrapped = runCatching {
                unwrapPrivateKey(masterKey, existingWrappedPriv, existingIv)
            }.getOrNull()

            if (unwrapped != null) {
                return@withContext IdentityKeyInfo(
                    uid = uid,
                    cipherCode = existingCode,
                    publicKeyB64 = existingPub,
                    keyFingerprint = computeKeyFingerprint(existingPub),
                    hardwareBackedKeystore = true
                )
            }
        }

        // Generate fresh EC P-256 (secp256r1) identity key pair
        val keyPair = generateEcP256KeyPair()
        val pubB64 = encodeB64(keyPair.public.encoded)
        val (wrappedPrivB64, ivB64) = wrapPrivateKey(masterKey, keyPair.private.encoded)
        val cipherCode = existingCode ?: generateCipherCode(uid)

        context.cryptoVaultDataStore.edit { editPrefs ->
            editPrefs[pubKeyPref] = pubB64
            editPrefs[privKeyPref] = wrappedPrivB64
            editPrefs[privIvPref] = ivB64
            editPrefs[codePref] = cipherCode
        }

        IdentityKeyInfo(
            uid = uid,
            cipherCode = cipherCode,
            publicKeyB64 = pubB64,
            keyFingerprint = computeKeyFingerprint(pubB64),
            hardwareBackedKeystore = true
        )
    }

    suspend fun encryptMessage(
        localUid: String,
        pairId: String,
        messageId: String,
        senderUid: String,
        partnerPublicKeyB64: String,
        plaintext: String
    ): EncryptedEnvelope = withContext(Dispatchers.Default) {
        val sessionRootKey = deriveSessionRootKey(localUid, pairId, partnerPublicKeyB64)
        val messageSalt = ByteArray(HKDF_SALT_BYTES).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(GCM_IV_BYTES).also { secureRandom.nextBytes(it) }

        val messageKeyBytes = hkdfSha256(
            ikm = sessionRootKey,
            salt = messageSalt,
            info = "CipherChat-v1-MsgKey|$messageId|$senderUid".toByteArray(Charsets.UTF_8),
            length = AES_KEY_BYTES
        )

        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val keySpec = SecretKeySpec(messageKeyBytes, "AES")
        val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, iv)
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, gcmSpec)
        cipher.updateAAD(buildAad(pairId, messageId, senderUid))

        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        // Zero out transient key material in memory
        messageKeyBytes.fill(0)
        sessionRootKey.fill(0)

        EncryptedEnvelope(
            ciphertextB64 = encodeB64(ciphertext),
            ivB64 = encodeB64(iv),
            saltB64 = encodeB64(messageSalt),
            keyVersion = EncryptedEnvelope.CURRENT_KEY_VERSION
        )
    }

    suspend fun decryptMessage(
        localUid: String,
        pairId: String,
        messageId: String,
        senderUid: String,
        partnerPublicKeyB64: String,
        ciphertextB64: String,
        ivB64: String,
        saltB64: String
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            val sessionRootKey = deriveSessionRootKey(localUid, pairId, partnerPublicKeyB64)
            val messageSalt = decodeB64(saltB64)
            val iv = decodeB64(ivB64)
            val ciphertext = decodeB64(ciphertextB64)

            val messageKeyBytes = hkdfSha256(
                ikm = sessionRootKey,
                salt = messageSalt,
                info = "CipherChat-v1-MsgKey|$messageId|$senderUid".toByteArray(Charsets.UTF_8),
                length = AES_KEY_BYTES
            )

            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            val keySpec = SecretKeySpec(messageKeyBytes, "AES")
            val gcmSpec = GCMParameterSpec(GCM_TAG_BITS, iv)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            cipher.updateAAD(buildAad(pairId, messageId, senderUid))

            val plaintextBytes = cipher.doFinal(ciphertext)
            messageKeyBytes.fill(0)
            sessionRootKey.fill(0)

            String(plaintextBytes, Charsets.UTF_8)
        }
    }

    private suspend fun deriveSessionRootKey(
        localUid: String,
        pairId: String,
        partnerPublicKeyB64: String
    ): ByteArray {
        val privateKey = loadLocalPrivateKey(localUid)
        val partnerPublicKey = decodeEcPublicKey(partnerPublicKeyB64)
        val keyAgreement = KeyAgreement.getInstance("ECDH")
        keyAgreement.init(privateKey)
        keyAgreement.doPhase(partnerPublicKey, true)
        val sharedSecret = keyAgreement.generateSecret()

        val rootKey = hkdfSha256(
            ikm = sharedSecret,
            salt = pairId.toByteArray(Charsets.UTF_8),
            info = "CipherChat-v1-SessionRoot".toByteArray(Charsets.UTF_8),
            length = AES_KEY_BYTES
        )
        sharedSecret.fill(0)
        return rootKey
    }

    private suspend fun loadLocalPrivateKey(uid: String): PrivateKey {
        val prefs = context.cryptoVaultDataStore.data.first()
        val wrappedPriv = prefs[stringPreferencesKey("wrapped_priv_$uid")]
            ?: error("Local identity private key not initialized for user")
        val ivB64 = prefs[stringPreferencesKey("wrapped_priv_iv_$uid")]
            ?: error("Local identity key IV missing")
        val masterKey = getOrCreateKeystoreMasterKey(keystoreAliasFor(uid))
        return unwrapPrivateKey(masterKey, wrappedPriv, ivB64)
    }

    private fun getOrCreateKeystoreMasterKey(alias: String): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(alias, null) as? SecretKey
        if (existing != null) return existing

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun generateEcP256KeyPair(): KeyPair {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"), secureRandom)
        return generator.generateKeyPair()
    }

    private fun wrapPrivateKey(masterKey: SecretKey, pkcs8Bytes: ByteArray): Pair<String, String> {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey)
        val wrapped = cipher.doFinal(pkcs8Bytes)
        return encodeB64(wrapped) to encodeB64(cipher.iv)
    }

    private fun unwrapPrivateKey(
        masterKey: SecretKey,
        wrappedPrivB64: String,
        ivB64: String
    ): PrivateKey {
        val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
        val spec = GCMParameterSpec(GCM_TAG_BITS, decodeB64(ivB64))
        cipher.init(Cipher.DECRYPT_MODE, masterKey, spec)
        val pkcs8Bytes = cipher.doFinal(decodeB64(wrappedPrivB64))
        val keyFactory = KeyFactory.getInstance("EC")
        val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(pkcs8Bytes))
        pkcs8Bytes.fill(0)
        return privateKey
    }

    private fun decodeEcPublicKey(publicKeyB64: String): PublicKey {
        val keyBytes = decodeB64(publicKeyB64)
        val keyFactory = KeyFactory.getInstance("EC")
        return keyFactory.generatePublic(X509EncodedKeySpec(keyBytes))
    }

    private fun buildAad(pairId: String, messageId: String, senderUid: String): ByteArray {
        return "$pairId|$messageId|$senderUid".toByteArray(Charsets.UTF_8)
    }

    private fun keystoreAliasFor(uid: String): String = "cipherchat_master_v1_$uid"

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val HMAC_SHA256 = "HmacSHA256"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
        private const val HKDF_SALT_BYTES = 16
        private const val AES_KEY_BYTES = 32

        fun computePairId(uidA: String, uidB: String): String {
            return if (uidA == uidB) {
                "vault_$uidA"
            } else {
                listOf(uidA, uidB).sorted().joinToString("_")
            }
        }

        fun generateCipherCode(uid: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("CipherChat-Code-$uid".toByteArray(Charsets.UTF_8))
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val chars = CharArray(8) { idx ->
                val unsigned = digest[idx].toInt() and 0xFF
                alphabet[unsigned % alphabet.length]
            }
            return "CCH-${String(chars, 0, 4)}-${String(chars, 4, 4)}"
        }

        fun computeKeyFingerprint(publicKeyB64: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(publicKeyB64.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02X".format(it) }
        }

        /**
         * Computes a symmetric 60-digit Safety Number (12 groups of 5 digits)
         * from both parties' public keys so both devices derive the exact same code.
         */
        fun computeSafetyNumber(pubKeyAB64: String, pubKeyBB64: String): String {
            val ordered = listOf(pubKeyAB64, pubKeyBB64).sorted()
            val seed = "${ordered[0]}||${ordered[1]}".toByteArray(Charsets.UTF_8)
            var hash = MessageDigest.getInstance("SHA-256").digest(seed)
            // Iterate hash for domain separation & visual stability
            val sha = MessageDigest.getInstance("SHA-256")
            repeat(8) {
                hash = sha.digest(hash + seed)
            }
            val digits = StringBuilder(60)
            var cursor = 0
            while (digits.length < 60) {
                if (cursor + 4 > hash.size) {
                    hash = sha.digest(hash)
                    cursor = 0
                }
                val value = ((hash[cursor].toInt() and 0xFF) shl 24) or
                    ((hash[cursor + 1].toInt() and 0xFF) shl 16) or
                    ((hash[cursor + 2].toInt() and 0xFF) shl 8) or
                    (hash[cursor + 3].toInt() and 0xFF)
                val positive = value.toLong() and 0xFFFFFFFFL
                val fiveDigits = (positive % 100000L).toString().padStart(5, '0')
                digits.append(fiveDigits)
                cursor += 4
            }
            return digits.toString().chunked(5).joinToString(" ")
        }

        /**
         * Pure RFC 5869 HKDF-SHA256 Extract & Expand implementation.
         */
        fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
            val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
            val prk = hmacSha256(actualSalt, ikm)
            val result = ByteArray(length)
            var previousT = ByteArray(0)
            var offset = 0
            var counter = 1
            while (offset < length) {
                val mac = Mac.getInstance(HMAC_SHA256)
                mac.init(SecretKeySpec(prk, HMAC_SHA256))
                mac.update(previousT)
                mac.update(info)
                mac.update(counter.toByte())
                previousT = mac.doFinal()
                val toCopy = minOf(previousT.size, length - offset)
                System.arraycopy(previousT, 0, result, offset, toCopy)
                offset += toCopy
                counter++
            }
            prk.fill(0)
            previousT.fill(0)
            return result
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance(HMAC_SHA256)
            mac.init(SecretKeySpec(key, HMAC_SHA256))
            return mac.doFinal(data)
        }

        private fun encodeB64(bytes: ByteArray): String =
            Base64.encodeToString(bytes, Base64.NO_WRAP)

        private fun decodeB64(value: String): ByteArray =
            Base64.decode(value, Base64.NO_WRAP)
    }
}
