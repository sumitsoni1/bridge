package com.sumit.connector

import android.content.Context
import android.util.Base64
import org.json.JSONObject

/** Contents of the QR code shown by the Mac. See PROTOCOL.md. */
class Pairing(
    val raw: String,
    val macId: String,
    val macName: String,
    val port: Int,
    val hosts: List<String>,
    val key: ByteArray,
) {
    companion object {
        fun parse(raw: String?): Pairing? = try {
            val o = JSONObject(raw ?: "")
            val hostsJson = o.optJSONArray("hosts")
            val hosts = (0 until (hostsJson?.length() ?: 0)).map { hostsJson!!.getString(it) }
            val key = Base64.decode(o.getString("key"), Base64.DEFAULT)
            if (o.optString("app") != "connector" || key.size != 32) null
            else Pairing(raw!!, o.getString("id"), o.optString("name", "Mac"), o.optInt("port", 53117), hosts, key)
        } catch (e: Exception) {
            null
        }
    }
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("connector", Context.MODE_PRIVATE)

    var pairing: Pairing?
        get() = Pairing.parse(sp.getString("pairing", null))
        set(v) = sp.edit().putString("pairing", v?.raw).apply()

    /** Phone-side on/off switch. */
    var active: Boolean
        get() = sp.getBoolean("active", true)
        set(v) = sp.edit().putBoolean("active", v).apply()

    var autoScreenshots: Boolean
        get() = sp.getBoolean("autoScreenshots", true)
        set(v) = sp.edit().putBoolean("autoScreenshots", v).apply()

    var receiveFiles: Boolean
        get() = sp.getBoolean("receiveFiles", true)
        set(v) = sp.edit().putBoolean("receiveFiles", v).apply()

    var askedBefore: Boolean
        get() = sp.getBoolean("askedBefore", false)
        set(v) = sp.edit().putBoolean("askedBefore", v).apply()

    /** Last IP address the Mac answered on. */
    var lastHost: String?
        get() = sp.getString("lastHost", null)
        set(v) = sp.edit().putString("lastHost", v).apply()
}
