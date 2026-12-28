package app.panda.tv.net

import java.io.DataInputStream
import java.io.DataOutputStream
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** PWH1. Each socket carries exactly one request and one committed response. */
internal object HistoryChannel {
    private val magic = "PWH1".toByteArray()
    const val MAX_PAYLOAD_BYTES = 3 * 1024 * 1024
    private const val MAX_FRAME = MAX_PAYLOAD_BYTES + 28

    private fun BigInteger.coordinate() = (ByteArray(32) + toByteArray()).takeLast(32).toByteArray()

    private fun hmac(key: ByteArray, data: ByteArray) = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, algorithm))
        doFinal(data)
    }

    fun exchange(socket: Socket, client: Boolean, merge: (String?) -> String) {
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        fun read(length: Int) = ByteArray(length).also { input.readFully(it) }
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
        val publicKey = pair.public as ECPublicKey
        val mine = byteArrayOf(4) + publicKey.w.affineX.coordinate() + publicKey.w.affineY.coordinate()
        if (client) output.write(magic + mine)
        require(read(4).contentEquals(magic))
        val peer = read(65)
        require(peer[0].toInt() == 4 && !mine.contentEquals(peer))
        val point = ECPoint(BigInteger(1, peer.copyOfRange(1, 33)), BigInteger(1, peer.copyOfRange(33, 65)))
        val remote = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(point, publicKey.params))
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private)
            doPhase(remote, true)
            generateSecret()
        }
        // HKDF-SHA256 with one 32-byte output block.
        val info = if (client) mine + peer else peer + mine
        val key = SecretKeySpec(hmac(hmac(magic, secret), info + 1.toByte()), "AES")
        if (!client) output.write(magic + mine)

        fun cipher(mode: Int, iv: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, key, GCMParameterSpec(128, iv))
            updateAAD(if (client == (mode == Cipher.ENCRYPT_MODE)) byteArrayOf(1) else byteArrayOf(2))
        }
        fun send(json: String) {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val payload = cipher(Cipher.ENCRYPT_MODE, iv).doFinal(json.toByteArray())
            require(iv.size + payload.size <= MAX_FRAME)
            output.writeInt(iv.size + payload.size)
            output.write(iv)
            output.write(payload)
        }
        if (client) send(merge(null))
        val length = input.readInt()
        require(length in 30..MAX_FRAME)
        val decrypted = cipher(Cipher.DECRYPT_MODE, read(12)).doFinal(read(length - 12))
        val result = merge(String(decrypted, Charsets.UTF_8))
        if (!client) send(result)
    }
}
