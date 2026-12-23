package com.sooracam.app

import java.io.DataInputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object MsgType { const val VIDEO = 1; const val AUDIO = 2; const val PING = 3; const val PONG = 4; const val CONTROL = 5; const val INFO = 6 }

class AuthFailed(msg: String) : Exception(msg)

/** Mirror of Windows/src/Protocol.cs. Phone is the listener; the token is never sent over the wire. */
class SecureChannel private constructor(private val sock: Socket, private val encKey: ByteArray, private val macKey: ByteArray) {
    private val inp = DataInputStream(sock.getInputStream())
    private val out: OutputStream = sock.getOutputStream()
    private var sendSeq = 0L
    private var recvSeq = 0L
    private val rnd = SecureRandom()
    private val sendLock = Any()

    companion object {
        private fun hmac(key: ByteArray, vararg parts: ByteArray): ByteArray {
            val m = Mac.getInstance("HmacSHA256"); m.init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach { m.update(it) }; return m.doFinal()
        }
        private fun be64(v: Long) = ByteArray(8) { (v shr (56 - 8 * it)).toByte() }

        /** Returns null (and closes the socket) when token is wrong/expired. */
        fun accept(sock: Socket, token: String, tokenStillValid: () -> Boolean): SecureChannel? {
            val rnd = SecureRandom(); val salt = ByteArray(16).also { rnd.nextBytes(it) }; val nonceA = ByteArray(16).also { rnd.nextBytes(it) }
            val o = sock.getOutputStream(); val i = DataInputStream(sock.getInputStream())
            o.write("SCAM1".toByteArray(Charsets.US_ASCII)); o.write(salt); o.write(nonceA); o.flush()
            val rsp = ByteArray(48); i.readFully(rsp)
            val nonceW = rsp.copyOfRange(0, 16); val proofW = rsp.copyOfRange(16, 48)
            val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(token.toCharArray(), salt, 20000, 256)).encoded
            val ok = tokenStillValid() && MessageDigest.isEqual(proofW, hmac(key, "W".toByteArray(), nonceA, nonceW))
            if (!ok) { sock.close(); return null }
            o.write(hmac(key, "A".toByteArray(), nonceW, nonceA)); o.flush()
            return SecureChannel(sock, hmac(key, "enc".toByteArray(), nonceA, nonceW), hmac(key, "mac".toByteArray(), nonceA, nonceW))
        }
    }

    fun send(type: Int, tsMicros: Long, payload: ByteArray) {
        val plain = ByteArray(9 + payload.size); plain[0] = type.toByte()
        be64(tsMicros).copyInto(plain, 1); payload.copyInto(plain, 9)
        val iv = ByteArray(16).also { rnd.nextBytes(it) }
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding"); c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
        val ct = c.doFinal(plain)
        synchronized(sendLock) {
            val mac = hmac(macKey, be64(sendSeq++), iv, ct)
            val len = 16 + ct.size + 32
            out.write(byteArrayOf((len shr 24).toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte()))
            out.write(iv); out.write(ct); out.write(mac); out.flush()
        }
    }

    /** Returns Triple(type, ts, payload). Throws on MAC failure/closed. */
    fun receive(): Triple<Int, Long, ByteArray> {
        val len = inp.readInt(); if (len < 64 || len > 16 * 1024 * 1024) throw java.io.IOException("bad length")
        val rec = ByteArray(len); inp.readFully(rec)
        val iv = rec.copyOfRange(0, 16); val ct = rec.copyOfRange(16, len - 32); val mac = rec.copyOfRange(len - 32, len)
        if (!MessageDigest.isEqual(mac, hmac(macKey, be64(recvSeq++), iv, ct))) throw AuthFailed("MAC failure")
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding"); c.init(Cipher.DECRYPT_MODE, SecretKeySpec(encKey, "AES"), IvParameterSpec(iv))
        val p = c.doFinal(ct); var ts = 0L; for (k in 1..8) ts = (ts shl 8) or (p[k].toLong() and 0xff)
        return Triple(p[0].toInt(), ts, p.copyOfRange(9, p.size))
    }
    fun close() = try { sock.close() } catch (_: Exception) {}
}
