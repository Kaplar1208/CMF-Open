package dev.cmfcompanion.core.protocol

import dev.cmfcompanion.core.hexToBytes
import java.security.MessageDigest
import java.util.zip.CRC32
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** AES-128-CBC (fixed IV, PKCS7), CRC32-LE and SHA-256 key derivation. Port of crypto.ts. */
object Crypto {
    val AES_IV: ByteArray = "5051525354555657606162636465665A".hexToBytes()

    fun crc32(data: ByteArray): Long = CRC32().apply { update(data) }.value

    fun crc32le(data: ByteArray): ByteArray = Bytes.u32le(crc32(data))

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun sign(rnd: ByteArray, secret: ByteArray): ByteArray = sha256(rnd, secret)

    fun deriveAuthkey(rnd1: ByteArray, rnd2: ByteArray, secret: ByteArray): ByteArray =
        sha256(rnd1, rnd2, secret).copyOf(16)

    fun deriveSessionKey(nonce: ByteArray, authkey: ByteArray): ByteArray =
        sha256(nonce, authkey).copyOf(16)

    // Java's "PKCS5Padding" is PKCS#7 for AES's 16-byte blocks.
    private fun cipher(mode: Int, key: ByteArray): Cipher =
        Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(AES_IV))
        }

    fun aesEncrypt(key: ByteArray, plaintext: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key).doFinal(plaintext)

    fun aesDecrypt(key: ByteArray, ciphertext: ByteArray): ByteArray =
        cipher(Cipher.DECRYPT_MODE, key).doFinal(ciphertext)
}
