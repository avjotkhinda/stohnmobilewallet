package org.stohncoin.wallet.wallet

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Builds a Core `mkey` record for known passphrases in tests. */
internal object CoreMasterKeyFixture {
    private val defaultMasterKey = ByteArray(32) { index -> (index + 1).toByte() }
    private val defaultSalt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    fun masterKeyValue(
        passphrase: String,
        masterKey: ByteArray = defaultMasterKey,
        salt: ByteArray = defaultSalt,
        iterations: Int = 100,
        method: Int = 0
    ): ByteArray {
        val password = passphrase.toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(password)
        digest.update(salt)
        var buffer = digest.digest()
        var round = 1
        while (round < iterations) {
            buffer = digest.digest(buffer)
            round++
        }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(buffer.copyOfRange(0, 32), "AES"),
            IvParameterSpec(buffer.copyOfRange(32, 48))
        )
        val crypted = cipher.doFinal(masterKey)
        val out = ArrayList<Byte>()
        out.add(crypted.size.toByte())
        crypted.forEach { out.add(it) }
        out.add(salt.size.toByte())
        salt.forEach { out.add(it) }
        out.add((method and 0xff).toByte())
        out.add(((method ushr 8) and 0xff).toByte())
        out.add(((method ushr 16) and 0xff).toByte())
        out.add(((method ushr 24) and 0xff).toByte())
        out.add((iterations and 0xff).toByte())
        out.add(((iterations ushr 8) and 0xff).toByte())
        out.add(((iterations ushr 16) and 0xff).toByte())
        out.add(((iterations ushr 24) and 0xff).toByte())
        out.add(0)
        return out.toByteArray()
    }

    fun dumpFor(passphrase: String, iterations: Int = 100): String {
        val value = masterKeyValue(passphrase, iterations = iterations)
        return "046d6b657901000000," + value.joinToString("") { "%02x".format(it) }
    }
}
