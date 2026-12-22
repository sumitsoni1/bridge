package com.sumit.connector

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.webkit.MimeTypeMap
import org.json.JSONObject
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Accepts files the paired Mac pushes to TCP [PORT] and saves them to Downloads/Bridge.
 * Any file type (APKs included). One file per connection, handled one at a time on its own thread.
 */
class Receiver(private val context: Context, private val listener: Listener) {
    companion object {
        const val PORT = 53119
        const val FOLDER = "Downloads/Bridge"
        private const val TAG = "Receiver"
    }

    interface Listener {
        fun onReceiveProgress(name: String, mac: String, bytes: Long, size: Long)
        fun onReceived(name: String, mac: String, uri: Uri, mime: String?)
        fun onReceiveFailed(name: String, mac: String, reason: String)
        fun onReceivedText(text: String, mac: String)
    }

    @Volatile private var server: ServerSocket? = null

    fun start() {
        if (server != null) return
        val s = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(PORT)) }
        } catch (e: IOException) {
            Log.w(TAG, "cannot listen on $PORT", e)
            return
        }
        server = s
        thread(name = "receiver", isDaemon = true) {
            while (!s.isClosed) {
                val socket = try { s.accept() } catch (e: IOException) { break }
                try { socket.use(::handle) } catch (e: Exception) { Log.w(TAG, "receive failed", e) }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (e: IOException) {}
        server = null
    }

    private fun handle(socket: Socket) {
        val p = Prefs(context).pairing ?: return
        socket.soTimeout = 20_000
        socket.tcpNoDelay = true
        val ch = Channel(socket, p.key)
        ch.sendHello()
        val header = ch.readJson()  // throws unless it's our Mac (wrong key fails to decrypt)
        val mac = header.optString("device").ifEmpty { p.macName }
        fun fail(error: String) { ch.writeJson(JSONObject().put("ok", false).put("error", error)); ch.flush() }

        when (header.optString("type")) {
            "file" -> { /* fall through */ }
            "text" -> { handleText(ch, header, mac); return }
            else -> return fail("unknown type")
        }
        val size = header.optLong("size", -1)
        if (size < 0) return fail("missing size")
        val name = safeName(header.optString("name"))
        val mime = mimeOf(name)
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Bridge")
            put(MediaStore.Downloads.IS_PENDING, 1)
            if (mime != null) put(MediaStore.Downloads.MIME_TYPE, mime)
        }) ?: return fail("cannot write on phone")

        var done = false
        try {
            listener.onReceiveProgress(name, mac, 0, size)
            (resolver.openOutputStream(uri) ?: throw IOException("cannot write on phone")).use { out ->
                var got = 0L
                while (got < size) {
                    val chunk = ch.readFrame()
                    if (chunk.size > size - got) throw IOException("more data than announced")
                    out.write(chunk)
                    got += chunk.size
                    listener.onReceiveProgress(name, mac, got, size)
                }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            done = true
        } catch (e: Exception) {
            listener.onReceiveFailed(name, mac, e.message ?: "transfer interrupted")
            throw e
        } finally {
            if (!done) resolver.delete(uri, null, null)  // no half-written files in Downloads
        }

        // MediaStore renames on clashes ("x (1).pdf"); report the real name.
        val saved = resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: name
        ch.writeJson(JSONObject().put("ok", true).put("saved", saved))
        ch.flush()
        listener.onReceived(saved, mac, uri, mime)
    }

    private fun handleText(ch: Channel, header: JSONObject, mac: String) {
        val text = header.optString("text")
        if (text.isEmpty()) {
            ch.writeJson(JSONObject().put("ok", false).put("error", "missing text")); ch.flush(); return
        }
        listener.onReceivedText(text, mac)
        // Echo the first 40 chars back as `saved` so the Mac can show it in its toast.
        ch.writeJson(JSONObject().put("ok", true).put("saved", text.take(40)))
        ch.flush()
    }

    private fun safeName(raw: String): String {
        var n = raw.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_").trim()
        n = n.trimStart('.')
        if (n.isEmpty()) n = "file"
        if (n.length > 150) {
            val ext = n.substringAfterLast('.', "")
            n = n.take(120) + if (ext.isNotEmpty() && ext.length <= 10) ".$ext" else ""
        }
        return n
    }

    private fun mimeOf(name: String): String? {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext == "apk") return "application/vnd.android.package-archive"
        return if (ext.isEmpty()) null else MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
    }
}
