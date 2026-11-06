package com.sumit.connector

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlin.concurrent.thread

/** Home: "Connect your Mac" (scan) until paired, then connection status and quick actions. */
class MainActivity : Activity() {
    companion object {
        /** Start (or bring back) this screen with this extra to open the QR scanner straight away. */
        const val EXTRA_SCAN = "scan"
        private const val PICK_FILES = 2
    }

    private enum class State { CONNECTED, SEARCHING, OFF }

    private lateinit var prefs: Prefs
    private lateinit var onboarding: View
    private lateinit var paired: View
    private lateinit var scanButton: Button
    private lateinit var banner: View
    private lateinit var bannerText: TextView
    private lateinit var pill: View
    private lateinit var pillText: TextView
    private lateinit var dot: View
    private lateinit var macName: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusAction: Button
    private lateinit var sendTile: View
    private lateinit var infoScreens: TextView
    private lateinit var infoFiles: TextView
    private var pairing = false

    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        onboarding = findViewById(R.id.onboarding)
        paired = findViewById(R.id.paired)
        scanButton = findViewById(R.id.scan_button)
        banner = findViewById(R.id.setup_banner)
        bannerText = findViewById(R.id.setup_banner_text)
        pill = findViewById(R.id.status_pill)
        pillText = findViewById(R.id.status_pill_text)
        dot = findViewById(R.id.dot)
        macName = findViewById(R.id.mac_name)
        statusDetail = findViewById(R.id.status_detail)
        statusAction = findViewById(R.id.status_action)
        sendTile = findViewById(R.id.send_tile)
        infoScreens = findViewById(R.id.info_screens)
        infoFiles = findViewById(R.id.info_files)

        val openSettings = View.OnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<View>(R.id.settings_button).setOnClickListener(openSettings)
        banner.setOnClickListener(openSettings)
        scanButton.setOnClickListener { scan() }
        statusAction.setOnClickListener { onStatusAction() }
        sendTile.setOnClickListener { pickFiles() }
        findViewById<View>(R.id.received_tile).setOnClickListener { Setup.openDownloads(this) }

        if (savedInstanceState == null) {
            Setup.requestMissing(this, prefs)
            if (intent.getBooleanExtra(EXTRA_SCAN, false)) scan()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_SCAN, false)) scan()
    }

    override fun onResume() {
        super.onResume()
        ConnectorService.listeners.add(listener)
        if (prefs.active && prefs.pairing != null) ConnectorService.start(this, ConnectorService.ACTION_CHECK)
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

    // region Actions

    private fun onStatusAction() {
        when (state()) {
            State.OFF -> {
                prefs.active = true
                ConnectorService.start(this, ConnectorService.ACTION_CHECK)
            }
            State.SEARCHING -> {
                ConnectorService.start(this, ConnectorService.ACTION_CHECK)
                toast("Looking for ${prefs.pairing?.macName ?: "your Mac"}…")
            }
            State.CONNECTED -> {}
        }
        render()
    }

    private fun pickFiles() {
        if (ConnectorService.connectedMac == null) return toast("Your Mac isn't reachable right now")
        val pick = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        startActivityForResult(pick, PICK_FILES)
    }

    @Deprecated("Platform Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_FILES || resultCode != RESULT_OK || data == null) return
        val clip = data.clipData
        val uris = if (clip != null) (0 until clip.itemCount).map { clip.getItemAt(it).uri } else listOfNotNull(data.data)
        if (uris.isEmpty()) return
        ConnectorService.sendFiles(this, uris)
        toast(if (uris.size == 1) "Sending to ${ConnectorService.connectedMac ?: "Mac"}…" else "Sending ${uris.size} files…")
    }

    // endregion

    // region Pairing

    private fun scan() {
        if (pairing) return
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { onScanned(it.rawValue) }
            .addOnFailureListener { toast("Scanner unavailable: ${it.message}") }
    }

    private fun onScanned(raw: String?) {
        val p = Pairing.parse(raw) ?: return toast("That isn't a Bridge QR code")
        pairing = true
        render()
        thread {
            val host = try {
                // Any address that answers our encrypted ping is the Mac showing this QR code.
                Discovery.find(this, p, null)?.takeIf { MacClient.pair(it, p).ok }
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                pairing = false
                if (host == null) {
                    toast("Couldn't reach ${p.macName}. Are both on the same Wi-Fi or hotspot?")
                } else {
                    prefs.pairing = p
                    prefs.lastHost = host
                    prefs.active = true
                    ConnectorService.start(this, ConnectorService.ACTION_CHECK)
                    toast("Paired with ${p.macName}")
                }
                render()
            }
        }
    }

    // endregion

    private fun state() = when {
        !prefs.active -> State.OFF
        ConnectorService.connectedMac != null -> State.CONNECTED
        else -> State.SEARCHING
    }

    private fun render() {
        val p = prefs.pairing
        val missing = Setup.missingCount(this)
        banner.visibility = if (missing > 0) View.VISIBLE else View.GONE
        bannerText.text = if (missing == 1) "Finish setup · 1 permission needed" else "Finish setup · $missing permissions needed"

        // Stay on the onboarding screen while a scan is being verified.
        val showOnboarding = p == null || pairing
        onboarding.visibility = if (showOnboarding) View.VISIBLE else View.GONE
        paired.visibility = if (showOnboarding) View.GONE else View.VISIBLE
        scanButton.isEnabled = !pairing
        scanButton.alpha = if (pairing) 0.6f else 1f
        scanButton.text = if (pairing) "Connecting to your Mac…" else "Scan QR code"
        if (showOnboarding || p == null) return

        val state = state()
        macName.text = ConnectorService.connectedMac ?: p.macName
        val (label, color) = when (state) {
            State.CONNECTED -> "Connected" to R.color.green
            State.SEARCHING -> "Looking for your Mac…" to R.color.amber
            State.OFF -> "Paused" to R.color.grey
        }
        val c = getColor(color)
        pillText.text = label
        pillText.setTextColor(c)
        dot.background.mutate().setTint(c)
        pill.background.mutate().setTint((c and 0x00FFFFFF) or 0x24000000)

        statusDetail.text = when (state) {
            State.CONNECTED -> "On your network" + (prefs.lastHost?.let { " · $it" } ?: "") +
                "\nNo internet needed — everything stays between your phone and Mac."
            State.SEARCHING -> "Make sure Receiving is on in the Mac's menu bar, and both are on the same Wi-Fi or your phone's hotspot."
            State.OFF -> "Bridge is paused. Screenshots aren't sent, and your Mac can't send you files."
        }
        statusAction.visibility = if (state == State.CONNECTED) View.GONE else View.VISIBLE
        statusAction.text = if (state == State.OFF) "Turn on" else "Try again"

        sendTile.alpha = if (state == State.CONNECTED) 1f else 0.45f

        infoScreens.text = when {
            !prefs.autoScreenshots -> "Auto-send is off — turn it on in Settings"
            !Setup.hasPhotos(this) -> "Needs photo access — tap Fix above"
            else -> "Sent automatically to your Mac when it's reachable"
        }
        infoFiles.text = "Share → “Send to Mac” from any app\n" +
            if (prefs.receiveFiles) "From your Mac → Downloads/Bridge" else "Receiving from Mac is off"
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
}
