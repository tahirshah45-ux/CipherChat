package com.example

import com.example.crypto.E2eeCryptoEngine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class E2eeCryptoUnitTest {

    @Test
    fun safetyNumber_isSymmetricAcrossPeers() {
        val pubA = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEAlicePublicKeyBase64Sample0001"
        val pubB = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEBobPublicKeyBase64Sample000002"

        val snAB = E2eeCryptoEngine.computeSafetyNumber(pubA, pubB)
        val snBA = E2eeCryptoEngine.computeSafetyNumber(pubB, pubA)

        assertEquals(snAB, snBA)
        assertEquals(12, snAB.split(" ").size)
        assertTrue(snAB.split(" ").all { it.length == 5 && it.all(Char::isDigit) })
    }

    @Test
    fun pairId_isDeterministicAndValidFirestoreId() {
        val id1 = E2eeCryptoEngine.computePairId("uid_z_999", "uid_a_111")
        val id2 = E2eeCryptoEngine.computePairId("uid_a_111", "uid_z_999")
        val selfId = E2eeCryptoEngine.computePairId("uid_a_111", "uid_a_111")

        assertEquals(id1, id2)
        assertEquals("uid_a_111_uid_z_999", id1)
        assertEquals("vault_uid_a_111", selfId)
        assertTrue(id1.matches(Regex("^[a-zA-Z0-9_\\-]+$")))
        assertTrue(selfId.matches(Regex("^[a-zA-Z0-9_\\-]+$")))
    }

    @Test
    fun cipherCode_matchesFirestoreRuleRegex() {
        val code = E2eeCryptoEngine.generateCipherCode("sample_firebase_uid_12345")
        assertTrue(code.startsWith("CCH-"))
        assertTrue(code.matches(Regex("^[A-Z0-9\\-]{6,32}$")))
    }

    @Test
    fun ecdhHkdfAesGcm_roundTripAndTamperDetection() {
        val kpg = KeyPairGenerator.getInstance("EC")
        kpg.initialize(ECGenParameterSpec("secp256r1"), SecureRandom())
        val alice = kpg.generateKeyPair()
        val bob = kpg.generateKeyPair()

        val kaAlice = KeyAgreement.getInstance("ECDH").apply {
            init(alice.private)
            doPhase(bob.public, true)
        }
        val kaBob = KeyAgreement.getInstance("ECDH").apply {
            init(bob.private)
            doPhase(alice.public, true)
        }
        val sharedAlice = kaAlice.generateSecret()
        val sharedBob = kaBob.generateSecret()
        assertArrayEquals(sharedAlice, sharedBob)

        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val info = "CipherChat-v1-MsgKey|msg-1|alice".toByteArray()
        val keyAlice = E2eeCryptoEngine.hkdfSha256(sharedAlice, salt, info, 32)
        val keyBob = E2eeCryptoEngine.hkdfSha256(sharedBob, salt, info, 32)
        assertArrayEquals(keyAlice, keyBob)

        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val aad = "pair_1|msg-1|alice".toByteArray()
        val plaintext = "Meet at 19:00 — offline encrypted payload test!"

        val encCipher = Cipher.getInstance("AES/GCM/NoPadding")
        encCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyAlice, "AES"), GCMParameterSpec(128, iv))
        encCipher.updateAAD(aad)
        val ciphertext = encCipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))

        assertFalse(String(ciphertext, Charsets.ISO_8859_1).contains("Meet at 19:00"))

        val decCipher = Cipher.getInstance("AES/GCM/NoPadding")
        decCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBob, "AES"), GCMParameterSpec(128, iv))
        decCipher.updateAAD(aad)
        val decrypted = String(decCipher.doFinal(ciphertext), Charsets.UTF_8)
        assertEquals(plaintext, decrypted)

        // Tampering with ciphertext must fail GCM authentication tag
        val tampered = ciphertext.copyOf().apply { this[0] = (this[0].toInt() xor 0xFF).toByte() }
        val tamperedResult = runCatching {
            val badCipher = Cipher.getInstance("AES/GCM/NoPadding")
            badCipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBob, "AES"), GCMParameterSpec(128, iv))
            badCipher.updateAAD(aad)
            badCipher.doFinal(tampered)
        }
        assertTrue(tamperedResult.isFailure)
        assertNotEquals(keyAlice.contentHashCode(), E2eeCryptoEngine.hkdfSha256(sharedAlice, salt, "other".toByteArray(), 32).contentHashCode())
    }
}
