package com.cydoniancitizen.bingee.data.credential

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidKeystoreTmdbCredentialCipherTest {
    private lateinit var cipher: AndroidKeystoreTmdbCredentialCipher

    @Before
    fun setUp() {
        cipher = AndroidKeystoreTmdbCredentialCipher()
        cipher.deleteKey()
    }

    @After
    fun tearDown() {
        cipher.deleteKey()
    }

    @Test
    fun encryptAndDecryptRoundTripAndRejectsTamperedOrMalformedPayloads() {
        val token = "tmdb-read-access-token-sample"
        val encrypted = cipher.encrypt(token)
        assertEquals(token, cipher.decrypt(encrypted))

        val tampered = encrypted.copyOf().also { it[it.lastIndex] = (it.last().toInt() xor 0xFF).toByte() }
        assertThrows(Exception::class.java) { cipher.decrypt(tampered) }
        assertThrows(IllegalArgumentException::class.java) { cipher.decrypt(byteArrayOf(1, 2, 3, 4)) }

        cipher.deleteKey()
        assertThrows(Exception::class.java) { cipher.decrypt(encrypted) }
    }
}
