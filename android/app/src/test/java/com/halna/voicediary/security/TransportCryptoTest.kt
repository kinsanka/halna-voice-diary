package com.halna.voicediary.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.security.SecureRandom
import java.util.Base64

class TransportCryptoTest {

    @Test
    fun roundTripWithAndWithoutAad() {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val plain = "测试语音日记加密载荷 AES-256-GCM".toByteArray(Charsets.UTF_8)
        val aad = "vd_client_12345".toByteArray(Charsets.UTF_8)

        val enc1 = TransportCrypto.encrypt(plain, key, aad)
        val enc2 = TransportCrypto.encrypt(plain, key, aad)
        // Random 12-byte IV guarantees distinct ciphertexts
        assertNotEquals(Base64.getEncoder().encodeToString(enc1), Base64.getEncoder().encodeToString(enc2))

        val dec = TransportCrypto.decrypt(enc1, key, aad)
        assertArrayEquals(plain, dec)

        val encNoAad = TransportCrypto.encrypt(plain, key, null)
        assertArrayEquals(plain, TransportCrypto.decrypt(encNoAad, key, null))
    }
}
