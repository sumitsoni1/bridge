package com.sumit.connector

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.Switch
import android.widget.TextView

class SettingsActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var swActive: Switch
    private lateinit var swScreens: Switch
    private lateinit var swReceive: Switch

    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        prefs = Prefs(this)
        swActive = findViewById(R.id.sw_active)
        swScreens = findViewById(R.id.sw_screens)
        swReceive = findViewById(R.id.sw_receive)

        findViewById<View>(R.id.back_button).setOnClickListener { finish() }

        row(R.id.row_active) {
            if (prefs.pairing == null) return@row
            prefs.active = !prefs.active
            if (prefs.active) ConnectorService.start(this, ConnectorService.ACTION_CHECK) else ConnectorService.stop(this)
        }
        row(R.id.row_screens) { prefs.autoScreenshots = !prefs.autoScreenshots }
        row(R.id.row_receive) {
            prefs.receiveFiles = !prefs.receiveFiles
            if (ConnectorService.running) ConnectorService.start(this, ConnectorService.ACTION_CHECK)  // starts/stops the receiver
        }

        row(R.id.row_photos) { if (!Setup.hasPhotos(this)) Setup.requestPhotos(this, prefs) }
        row(R.id.row_notif) { if (!Setup.hasNotifications(this)) Setup.requestNotifications(this, prefs) }
        row(R.id.row_battery) { if (!Setup.hasBackground(this)) Setup.openBackgroundSettings(this) }

        row(R.id.row_repair) {
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_SCAN, true)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        }
        row(R.id.row_unpair) { confirmUnpair() }
        row(R.id.row_downloads) { Setup.openDownloads(this) }

        val version = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { null }
        findViewById<TextView>(R.id.version).text =
            "Bridge ${version ?: ""}\nEnd-to-end encrypted · works without internet · no cloud"
    }

    override fun onResume() {
        super.onResume()
        ConnectorService.listeners.add(listener)
        render()
    }

    override fun onPause() {
        ConnectorService.listeners.remove(listener)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (ConnectorService.running) ConnectorService.start(this, ConnectorService.ACTION_CHECK)  // picks up photo access
        render()
    }

    private fun row(id: Int, action: () -> Unit) {
        findViewById<View>(id).setOnClickListener { action(); render() }
    }

    private fun confirmUnpair() {
        val mac = prefs.pairing?.macName ?: "your Mac"
        AlertDialog.Builder(this)
            .setTitle("Unpair from $mac?")
            .setMessage("Screenshots and files will stop moving between this phone and $mac until you scan its QR code again.")
            .setPositiveButton("Unpair") { _, _ ->
                ConnectorService.stop(this)
                prefs.pairing = null
                prefs.lastHost = null
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun render() {
        val p = prefs.pairing
        swActive.isChecked = p != null && prefs.active
        findViewById<View>(R.id.row_active).alpha = if (p != null) 1f else 0.5f
        swScreens.isChecked = prefs.autoScreenshots
        swReceive.isChecked = prefs.receiveFiles

        status(R.id.perm_photos, Setup.hasPhotos(this))
        status(R.id.perm_notif, Setup.hasNotifications(this))
        status(R.id.perm_battery, Setup.hasBackground(this))

        val mac = ConnectorService.connectedMac
        findViewById<TextView>(R.id.paired_name).text = p?.macName ?: "Not paired"
        findViewById<TextView>(R.id.paired_detail).text = when {
            p == null -> "Scan the QR code shown by Bridge on your Mac"
            !prefs.active -> "Bridge is off"
            mac != null -> "Connected" + (prefs.lastHost?.let { " · $it" } ?: "")
            else -> "Not reachable right now"
        }
        findViewById<TextView>(R.id.repair_text).text = if (p == null) "Scan QR code to pair" else "Pair with a different Mac"
        val unpair = if (p == null) View.GONE else View.VISIBLE
        findViewById<View>(R.id.row_unpair).visibility = unpair
        findViewById<View>(R.id.unpair_divider).visibility = unpair
    }

    private fun status(id: Int, granted: Boolean) {
        val v = findViewById<TextView>(id)
        v.text = if (granted) "Allowed" else "Allow"
        v.setTextColor(getColor(if (granted) R.color.green else R.color.gold))
        (v.parent as View).isClickable = !granted
    }
}
