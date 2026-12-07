package com.foldlink.app.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey

class AdbKeyManagerTest {

    @Test
    fun encodes524ByteAospPubkeyAndVerifiesAuthSignature() {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        val pub = kp.public as RSAPublicKey

        val bin = AdbKeyManager.encodeAdbPublicKeyBinary(pub)
        assertEquals(524, bin.size)

        val bb = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(64, bb.int) // len = 64 words
        bb.position(520)
        assertEquals(pub.publicExponent.toInt(), bb.int)

        val named = AdbKeyManager.encodeAdbPublicKeyWithName(pub, "FoldLink@GooglebookOS")
        assertEquals(0.toByte(), named.last())
        val text = String(named, 0, named.size - 1, StandardCharsets.UTF_8)
        assertTrue(text.endsWith(" FoldLink@GooglebookOS"))

        // Verify AUTH_SIGNATURE against public key using NONEwithRSA + SHA1 DigestInfo
        val token = ByteArray(20) { (it + 1).toByte() }
        val signature = AdbKeyManager.signAdbAuthToken(kp.private, token)
        assertEquals(256, signature.size)

        val sha1Prefix = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14
        )
        val verifier = Signature.getInstance("NONEwithRSA")
        verifier.initVerify(pub)
        verifier.update(sha1Prefix)
        verifier.update(token)
        assertTrue(verifier.verify(signature))
    }
}
