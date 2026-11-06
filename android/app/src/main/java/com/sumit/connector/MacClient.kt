package com.sumit.connector

import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class Reply(val ok: Boolean, val mac: String?, val saved: String?, val error: String?)

/** Talks the Connector protocol to the Mac. All calls block; never call on the main thread. */
object MacClient {
    val deviceName: String get() = Build.MODEL ?: "Android phone"

    fun ping(host: String, p: Pairing, connectTimeoutMs: Int = 1500): Reply =
        session(host, p, connectTimeoutMs) { it.writeHeader("ping"); it.readReply() }

    fun pair(host: String, p: Pairing): Reply =
        session(host, p, 2500) { it.writeHeader("pair"); it.readReply() }

    /** Streams `size` bytes from `input`. `onProgress` receives bytes sent so far. */
    fun send(
        host: String, p: Pairing, type: String, name: String, size: Long,
        input: InputStream, onProgress: (Long) -> Unit = {},
    ): Reply = session(host, p, 2500) { s ->
        s.writeHeader(type, name, size)
        val buf = ByteArray(Channel.CHUNK)
        var sent = 0L
        while (sent < size) {
            val want = minOf(Channel.CHUNK.toLong(), size - sent).toInt()
            var n = 0
            while (n < want) {
                val r = input.read(buf, n, want - n)
                if (r < 0) throw EOFException("File ended early")
                n += r
            }
            s.writeFrame(buf, n)
            sent += n
            onProgress(sent)
        }
        s.readReply()
    }

    private fun <T> session(host: String, p: Pairing, connectTimeoutMs: Int, block: (Channel) -> T): T =
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, p.port), connectTimeoutMs)
            socket.soTimeout = 20_000
            socket.tcpNoDelay = true
            block(Channel(socket, p.key).apply { readHello() })
        }

    private fun Channel.writeHeader(type: String, name: String? = null, size: Long? = null) {
        // rport tells the Mac where to push files back to this phone.
        val h = JSONObject().put("type", type).put("device", deviceName).put("rport", Receiver.PORT)
        if (name != null) h.put("name", name)
        if (size != null) h.put("size", size)
        writeJson(h)
    }

    private fun Channel.readReply(): Reply {
        val o = try { readJson() } catch (e: EOFException) {
            throw IOException("Mac rejected the connection — pair again")
        }
        fun str(k: String) = if (o.isNull(k)) null else o.optString(k)
        return Reply(o.optBoolean("ok"), str("mac"), str("saved"), str("error"))
    }
}

/**
 * Encrypted frames over one connection (see PROTOCOL.md). Whichever side opened the connection,
 * the phone always sends with dir 0 and reads dir 1; the side that accepted it picks the challenge.
 */
class Channel(socket: Socket, key: ByteArray) {
    companion object {
        const val CHUNK = 256 * 1024
        private const val MAX_FRAME = 1 shl 20
        private val MAGIC = "CNCT".toByteArray()
        private const val VERSION: Byte = 1
        private val random = SecureRandom()
    }

    private val keySpec = SecretKeySpec(key, "AES")
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), CHUNK + 64))
    private val challenge = ByteArray(16)
    private var seqOut = 0L
    private var seqIn = 0L

    /** Connecting side: read the acceptor's hello. */
    fun readHello() {
        val hello = ByteArray(21)
        input.readFully(hello)
        if (!hello.copyOfRange(0, 4).contentEquals(MAGIC) || hello[4] != VERSION) throw IOException("Not a Connector Mac")
        hello.copyInto(challenge, 0, 5, 21)
    }

    /** Accepting side: send our hello with a fresh challenge. */
    fun sendHello() {
        random.nextBytes(challenge)
        out.write(MAGIC)
        out.write(VERSION.toInt())
        out.write(challenge)
        out.flush()
    }

    private fun aad(dir: Byte, seq: Long): ByteArray =
        ByteBuffer.allocate(4 + 1 + 1 + 8 + 16).put(MAGIC).put(VERSION).put(dir).putLong(seq).put(challenge).array()

    fun writeFrame(plain: ByteArray, len: Int) {
        val nonce = ByteArray(12).also(random::nextBytes)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, nonce))
        c.updateAAD(aad(0, seqOut++))
        val sealed = c.doFinal(plain, 0, len)  // ciphertext + 16-byte tag
        out.writeInt(12 + sealed.size)
        out.write(nonce)
        out.write(sealed)
    }

    fun writeJson(o: JSONObject) {
        val bytes = o.toString().toByteArray()
        writeFrame(bytes, bytes.size)
    }

    /** Flushes pending output first, so a reply can't wait on our own unsent data. */
    fun readFrame(): ByteArray {
        out.flush()
        val len = input.readInt()
        if (len < 28 || len > MAX_FRAME) throw IOException("Bad frame")
        val body = ByteArray(len).also(input::readFully)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, body, 0, 12))
        c.updateAAD(aad(1, seqIn++))
        return c.doFinal(body, 12, len - 12)
    }

    fun readJson() = JSONObject(String(readFrame()))

    fun flush() = out.flush()
}
