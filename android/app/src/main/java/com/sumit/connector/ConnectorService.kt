package com.sumit.connector

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Foreground service: keeps track of whether the Mac is reachable, sends new screenshots
 * automatically, sends files handed over from the share sheet, and runs the [Receiver] for files
 * the Mac pushes to the phone. Sending runs on the single [worker] thread; receiving on the Receiver's.
 */
class ConnectorService : Service(), Receiver.Listener {

    companion object {
        const val ACTION_SEND_FILES = "com.sumit.connector.SEND_FILES"
        const val ACTION_CHECK = "com.sumit.connector.CHECK"
        const val ACTION_COPY_TEXT = "com.sumit.connector.COPY_TEXT"
        const val EXTRA_URIS = "uris"
        const val EXTRA_TEXT = "text"
        const val EXTRA_NOTIFICATION_ID = "nid"
        private const val TAG = "ConnectorService"
        private const val STATUS_ID = 1
        private const val TRANSFER_ID = 2
        private const val RECEIVE_ID = 3
        private const val CH_STATUS = "status"
        private const val CH_TRANSFER = "transfers"

        @Volatile var running = false
            private set
        /** Name of the Mac while it is reachable, else null. */
        @Volatile var connectedMac: String? = null
            private set
        val listeners = CopyOnWriteArraySet<() -> Unit>()

        fun start(context: Context, action: String? = null) {
            context.startForegroundService(Intent(context, ConnectorService::class.java).setAction(action))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ConnectorService::class.java))
        }

        /** Shows/hides "Send to Mac" in the Android share sheet. */
        fun setShareTarget(context: Context, enabled: Boolean) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, "com.sumit.connector.ShareTarget"),
                if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }

        /** Hands content URIs to the service; ClipData carries our read access to each one along. */
        fun sendFiles(context: Context, uris: List<Uri>) {
            val service = Intent(context, ConnectorService::class.java)
                .setAction(ACTION_SEND_FILES)
                .putParcelableArrayListExtra(EXTRA_URIS, ArrayList(uris))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            service.clipData = ClipData.newRawUri("files", uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            context.startForegroundService(service)
        }

        fun hasMediaPermission(context: Context): Boolean {
            val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES
            else Manifest.permission.READ_EXTERNAL_STORAGE
            return context.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED
        }
    }

    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var notifications: NotificationManager

    // Worker-thread state.
    private var host: String? = null
    private val handledShots = LinkedHashSet<Long>()
    private val startedAtSec = System.currentTimeMillis() / 1000
    private var lastProgressAt = 0L
    @Volatile private var lastReceiveProgressAt = 0L
    private lateinit var receiver: Receiver

    private var observer: ContentObserver? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) = check()
    }
    private val scanRunnable = Runnable { worker.execute { scanScreenshots() } }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Connection status", NotificationManager.IMPORTANCE_MIN)
                .apply { setShowBadge(false) })
        notifications.createNotificationChannel(
            NotificationChannel(CH_TRANSFER, "File transfers", NotificationManager.IMPORTANCE_LOW))
        val first = statusNotification("Looking for your Mac…")
        if (Build.VERSION.SDK_INT >= 34) startForeground(STATUS_ID, first, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(STATUS_ID, first)
        running = true

        registerObserver()
        val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(screenOnReceiver, filter)
        registerNetworkCallback()
        receiver = Receiver(this, this)
        applySettings()

        // Re-check every 30 s while the screen is on (cheap: one encrypted ping on the LAN).
        worker.scheduleWithFixedDelay({
            // A throw here would cancel the schedule, so swallow everything.
            try {
                if (getSystemService(PowerManager::class.java).isInteractive) refreshHost()
            } catch (e: Exception) {
                Log.w(TAG, "check failed", e)
            }
        }, 0, 30, TimeUnit.SECONDS)
        notifyListeners()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        registerObserver()  // in case media permission was granted after start
        applySettings()
        when (intent?.action) {
            ACTION_SEND_FILES -> {
                val uris = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(EXTRA_URIS, Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(EXTRA_URIS)
                if (!uris.isNullOrEmpty()) worker.execute { sendFiles(uris) }
            }
            ACTION_CHECK -> check()
            ACTION_COPY_TEXT -> {
                val text = intent.getStringExtra(EXTRA_TEXT).orEmpty()
                if (text.isNotEmpty()) {
                    getSystemService(ClipboardManager::class.java)
                        .setPrimaryClip(ClipData.newPlainText("Text from Mac", text))
                }
                val nid = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
                if (nid >= 0) notifications.cancel(nid)
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        connectedMac = null
        setShareTarget(this, false)
        receiver.stop()
        observer?.let(contentResolver::unregisterContentObserver)
        unregisterReceiver(screenOnReceiver)
        netCallback?.let { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) }
        main.removeCallbacksAndMessages(null)
        worker.shutdownNow()
        notifyListeners()
        super.onDestroy()
    }

    /** Starts/stops receiving from the Mac to match the Settings switch. */
    private fun applySettings() {
        if (prefs.receiveFiles) receiver.start() else receiver.stop()
    }

    private fun check() {
        if (!worker.isShutdown) worker.execute { refreshHost() }
    }

    private fun registerNetworkCallback() {
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = check()
            override fun onLost(network: Network) = check()
        }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        getSystemService(ConnectivityManager::class.java).registerNetworkCallback(req, cb)
        netCallback = cb
    }

    // region Reachability (worker thread)

    /** Returns the Mac's address if reachable now, updating the UI/share sheet either way. */
    private fun refreshHost(): String? {
        val p = prefs.pairing ?: run { setConnected(null, null); return null }
        host?.let { h ->
            try {
                val r = MacClient.ping(h, p)
                if (r.ok) { setConnected(h, r.mac ?: p.macName); return h }
            } catch (e: Exception) { /* fall through to discovery */ }
        }
        val found = Discovery.find(this, p, prefs.lastHost)
        if (found != null) prefs.lastHost = found
        setConnected(found, p.macName)
        return found
    }

    private fun setConnected(h: String?, name: String?) {
        host = h
        val newName = if (h != null) name else null
        if (newName == connectedMac && h != null) return
        val changed = newName != connectedMac
        connectedMac = newName
        setShareTarget(this, h != null)
        notifications.notify(STATUS_ID, statusNotification(
            if (newName != null) "Connected to $newName"
            else if (prefs.pairing == null) "Not paired — open Bridge to scan the QR code"
            else "Mac not reachable — screenshots are skipped"))
        if (changed) notifyListeners()
    }

    private fun notifyListeners() = main.post { listeners.forEach { it() } }

    // endregion

    // region Screenshots

    private fun registerObserver() {
        if (observer != null || !hasMediaPermission(this)) return
        val o = object : ContentObserver(main) {
            override fun onChange(selfChange: Boolean) {
                // MediaStore fires several times per screenshot; wait for it to settle.
                main.removeCallbacks(scanRunnable)
                main.postDelayed(scanRunnable, 800)
            }
        }
        contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, o)
        observer = o
    }

    private fun scanScreenshots() {
        val p = prefs.pairing ?: return
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val shots = mutableListOf<Triple<Uri, String, Long>>()
        contentResolver.query(
            base,
            arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.SIZE),
            "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.DATE_ADDED} >= ? " +
                "AND ${MediaStore.Images.Media.IS_PENDING} = 0",
            arrayOf("%Screenshots%", startedAtSec.toString()),
            "${MediaStore.Images.Media._ID} ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                if (!handledShots.add(id)) continue
                shots += Triple(ContentUris.withAppendedId(base, id), c.getString(1) ?: "Screenshot_$id.png", c.getLong(2))
            }
        }
        while (handledShots.size > 500) handledShots.remove(handledShots.first())
        // Auto-send off: still marked handled above, so turning it back on doesn't send old screenshots.
        if (shots.isEmpty() || !prefs.autoScreenshots) return

        val h = host ?: refreshHost()
        if (h == null) {
            Log.i(TAG, "Mac not reachable, skipped ${shots.size} screenshot(s)")
            return
        }
        for ((uri, name, size) in shots) {
            val src = source(uri, name, size) ?: continue
            try {
                sendWithRetry(p, "screenshot", src) {}
            } catch (e: Exception) {
                Log.w(TAG, "screenshot $name skipped", e)
            } finally {
                src.cleanup()
            }
        }
    }

    // endregion

    // region Shared files

    private fun sendFiles(uris: List<Uri>) {
        val p = prefs.pairing
            ?: return transferDone("Not paired", "Open Bridge and scan the QR code on your Mac.")
        if ((host ?: refreshHost()) == null) {
            return transferDone("Mac not reachable", "Turn Receiving on in the Mac menu bar and use the same Wi-Fi or hotspot.")
        }
        var sent = 0
        val failed = mutableListOf<String>()
        uris.forEachIndexed { i, uri ->
            val src = source(uri, null, -1)
            if (src == null) { failed += uri.lastPathSegment ?: "file"; return@forEachIndexed }
            try {
                sendWithRetry(p, "file", src) { bytes -> progress(i, uris.size, src.name, bytes, src.size) }
                sent++
            } catch (e: Exception) {
                Log.w(TAG, "send ${src.name} failed", e)
                failed += src.name
            } finally {
                src.cleanup()
            }
        }
        val mac = connectedMac ?: p.macName
        when {
            failed.isEmpty() -> transferDone(
                if (sent == 1) "Sent to $mac" else "Sent $sent files to $mac",
                if (sent == 1) uris.firstOrNull()?.let { nameOf(it) } ?: "" else "Saved in ~/Desktop/Bridge/Files")
            else -> transferDone("${failed.size} of ${uris.size} failed", failed.joinToString(", "))
        }
    }

    private fun progress(index: Int, total: Int, name: String, bytes: Long, size: Long) {
        val now = System.currentTimeMillis()
        if (now - lastProgressAt < 400 && bytes < size) return
        lastProgressAt = now
        val pct = if (size > 0) (bytes * 100 / size).toInt() else 0
        val n = Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (total > 1) "Sending ${index + 1} of $total to Mac" else "Sending to Mac")
            .setContentText(name)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        notifications.notify(TRANSFER_ID, n)
    }

    private fun transferDone(title: String, text: String) {
        val n = Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setTimeoutAfter(15_000)
            .build()
        notifications.notify(TRANSFER_ID, n)
    }

    // endregion

    // region Receiving from the Mac (Receiver thread)

    override fun onReceiveProgress(name: String, mac: String, bytes: Long, size: Long) {
        val now = System.currentTimeMillis()
        if (now - lastReceiveProgressAt < 400 && bytes < size) return
        lastReceiveProgressAt = now
        val pct = if (size > 0) (bytes * 100 / size).toInt() else 0
        notifications.notify(RECEIVE_ID, Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Receiving from $mac")
            .setContentText(name)
            .setProgress(100, pct, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build())
    }

    override fun onReceived(name: String, mac: String, uri: Uri, mime: String?) {
        notifications.cancel(RECEIVE_ID)
        val isApk = mime == "application/vnd.android.package-archive"
        // Tap opens the file (APKs open the installer).
        val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime ?: "*/*")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(this, uri.hashCode(), view, PendingIntent.FLAG_IMMUTABLE)
        notifications.notify(uri.hashCode(), Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Received from $mac")
            .setContentText(if (isApk) "$name · tap to install" else "$name · ${Receiver.FOLDER}")
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build())
    }

    override fun onReceiveFailed(name: String, mac: String, reason: String) {
        notifications.notify(RECEIVE_ID, Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Couldn't receive $name")
            .setContentText(reason)
            .setAutoCancel(true)
            .setTimeoutAfter(15_000)
            .build())
    }

    override fun onReceivedText(text: String, mac: String) {
        // Copy immediately so tapping the notification body is "done".
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("Text from $mac", text))
        val nid = RECEIVE_ID + text.hashCode().and(0xffff)

        val preview = if (text.length <= 240) text else text.take(240) + "…"
        val style = Notification.BigTextStyle().bigText(preview)

        val copyIntent = Intent(this, ConnectorService::class.java)
            .setAction(ACTION_COPY_TEXT)
            .putExtra(EXTRA_TEXT, text)
            .putExtra(EXTRA_NOTIFICATION_ID, nid)
        val copyPending = PendingIntent.getService(this, nid, copyIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        val builder = Notification.Builder(this, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Text from $mac")
            .setContentText(preview)
            .setStyle(style)
            .setContentIntent(copyPending)  // tapping body = Copy (clipboard is already set)
            .setAutoCancel(true)
            .addAction(Notification.Action.Builder(null, "Copy", copyPending).build())

        urlIn(text)?.let { url ->
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val openPending = PendingIntent.getActivity(this, nid + 1, view,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, "Open", openPending).build())
        }
        notifications.notify(nid, builder.build())
    }

    /** First http(s)://… URL in the text, if any. Used to show an "Open" action on the notification. */
    private fun urlIn(text: String): String? {
        val m = Regex("https?://\\S+").find(text) ?: return null
        return m.value.trimEnd('.', ',', ';', ')', ']', '>', '"', '\'')
    }

    // endregion

    // region Sending helpers

    private class Source(val name: String, val size: Long, val open: () -> InputStream, val cleanup: () -> Unit = {})

    /** Sends once; if the connection fails, re-discovers the Mac and tries one more time. */
    private fun sendWithRetry(p: Pairing, type: String, src: Source, onProgress: (Long) -> Unit) {
        var attempt = 0
        while (true) {
            val h = host ?: refreshHost() ?: throw IOException("Mac not reachable")
            try {
                val reply = src.open().use { MacClient.send(h, p, type, src.name, src.size, it, onProgress) }
                if (!reply.ok) throw IOException(reply.error ?: "Mac refused the file")
                return
            } catch (e: IOException) {
                if (++attempt > 1) throw e
                host = null
            }
        }
    }

    /** Name + exact size for a content URI. Copies to cache if the provider doesn't report a size. */
    private fun source(uri: Uri, knownName: String?, knownSize: Long): Source? = try {
        val name = knownName ?: nameOf(uri) ?: "file"
        var size = knownSize
        if (size <= 0) size = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
        if (size <= 0) size = contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
        if (size >= 0) {
            Source(name, size, { contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $name") })
        } else {
            val tmp = File.createTempFile("share", null, cacheDir)
            contentResolver.openInputStream(uri)!!.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            Source(name, tmp.length(), { tmp.inputStream() }, { tmp.delete() })
        }
    } catch (e: Exception) {
        Log.w(TAG, "cannot read $uri", e)
        null
    }

    private fun nameOf(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment
    } catch (e: Exception) {
        uri.lastPathSegment
    }

    // endregion

    private fun statusNotification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Bridge")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
