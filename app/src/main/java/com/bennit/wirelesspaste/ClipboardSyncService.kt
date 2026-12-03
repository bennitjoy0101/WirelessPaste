package com.bennit.wirelesspaste

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue

/**
 * Owns the RFCOMM connection to the paired Windows app and the clipboard
 * change-listener that streams copies over it.
 *
 * This used to live inside MainActivity, which meant the socket and
 * listener were torn down (or at least frozen) whenever the Activity
 * stopped -- e.g. the user switches apps. Running it here as a foreground
 * service keeps the process alive and the socket open regardless of what's
 * on screen; MainActivity just binds to it to reflect connection state in
 * the UI.
 *
 * Note: this fixes the *connection* staying open in the background. It does
 * NOT by itself let the clipboard listener read new clipboard content while
 * WirelessPaste is backgrounded -- Android still restricts clipboard reads
 * to the focused app / default IME / accessibility services regardless of
 * foreground-service status. That's a separate feature (see the
 * AccessibilityService / custom-keyboard options discussed earlier) layered
 * on top of this if you want true background clipboard capture.
 */
class ClipboardSyncService : Service() {

    // ============================================================
    // BINDER
    // ============================================================

    inner class LocalBinder : Binder() {
        fun getService(): ClipboardSyncService = this@ClipboardSyncService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder


    // ============================================================
    // UI CALLBACK
    // ============================================================

    /**
     * Whichever Activity is currently bound sets itself as the listener to
     * reflect connection state in its UI. Only one at a time.
     */
    interface ConnectionListener {
        fun onConnecting(device: Device)
        fun onConnected(device: Device)
        fun onConnectionFailed(device: Device)
        fun onDisconnected()

        /**
         * Fired whenever a text arrives from the remote device and again
         * whenever the pending state changes (e.g. the user taps the
         * Receive button, or the pending text finally gets applied).
         * [hasPendingText] is true when text has been received over the
         * socket but has NOT yet made it onto the Android clipboard --
         * i.e. the automatic apply failed or hasn't run yet -- so the UI
         * should highlight the manual "Receive" button.
         */
        fun onReceivedClipboardStateChanged(hasPendingText: Boolean)
    }

    private var listener: ConnectionListener? = null

    fun setListener(listener: ConnectionListener?) {
        this.listener = listener
    }


    // ============================================================
    // CONNECTION STATE
    // ============================================================

    private var connectedSocket: BluetoothSocket? = null
    private var connectedOutputStream: OutputStream? = null
    private var isConnecting = false
    private var clipboardListener: ClipboardManager.OnPrimaryClipChangedListener? = null
    private var lastSentClipboardText: String? = null

    // ---- Receive side (mirrors the send side above) ----

    // Last text read off the socket, regardless of whether it made it
    // onto the clipboard. Backing store for the manual "Receive" button.
    @Volatile
    var lastReceivedText: String? = null
        private set

    // True from the moment a text arrives until it's actually sitting on
    // the Android clipboard -- either because the automatic apply
    // succeeded right away, or because the user tapped "Receive" to force
    // it through. Drives the highlight bubble on that button.
    @Volatile
    var hasPendingReceivedText: Boolean = false
        private set

    private var readerThread: Thread? = null

    // All outgoing text goes through this queue and is written by a
    // single dedicated thread (started in connectToDevice, stopped in
    // closeConnection). Previously sendText() spawned a brand-new Thread
    // per call, and since multiple sends could overlap in time (e.g. the
    // connect-time initial send racing a near-simultaneous clipboard
    // change, or the clipboard listener firing more than once for a
    // single copy -- both real Android behaviors), those threads could
    // write to the shared OutputStream concurrently and interleave their
    // bytes mid-write. Routing everything through one queue + one writer
    // thread makes writes strictly sequential, so that can't happen.
    private val outgoingQueue = LinkedBlockingQueue<String>()
    private var writerThread: Thread? = null

    var connectedDevice: Device? = null
        private set

    val isConnected: Boolean
        get() = connectedOutputStream != null

    private val handler = Handler(Looper.getMainLooper())

    companion object {
        private const val TAG = "ClipboardSyncService"

        private const val NOTIFICATION_CHANNEL_ID = "clipboard_sync"
        private const val NOTIFICATION_ID = 1

        // Must match the UUID the Windows app's RfcommServiceProvider was
        // created with.
        private val SPP_UUID: UUID =
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        // Sanity cap on an incoming frame's declared length. A real
        // clipboard payload will never get anywhere near this; it just
        // stops a corrupted/garbage length header from making us try to
        // allocate a huge buffer.
        private const val MAX_INCOMING_MESSAGE_BYTES = 16 * 1024 * 1024
    }


    // ============================================================
    // LIFECYCLE
    // ============================================================

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        closeConnection()
    }


    // ============================================================
    // CONNECT
    // ============================================================

    /**
     * Opens a classic Bluetooth RFCOMM connection to [device]. connect() is
     * blocking, so it runs on a background thread; UI callbacks are posted
     * back on the main thread.
     */
    fun connectToDevice(device: Device) {

        if (isConnecting) return

        // A live connection attempt replaces any previous one.
        closeConnection()

        isConnecting = true
        connectedDevice = device

        startForegroundWithNotification("Connecting to ${device.name}…")

        listener?.onConnecting(device)

        Thread {

            var socket: BluetoothSocket? = null

            try {

                val bluetoothManager =
                    getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

                val bluetoothAdapter: BluetoothAdapter = bluetoothManager.adapter

                // Discovery competes heavily for the radio and can make
                // connect() slow to the point of timing out, so always
                // cancel it first.
                if (bluetoothAdapter.isDiscovering) {
                    bluetoothAdapter.cancelDiscovery()
                }

                val remoteDevice = bluetoothAdapter.getRemoteDevice(device.address)

                socket = remoteDevice.createRfcommSocketToServiceRecord(SPP_UUID)

                socket.connect()

                connectedSocket = socket
                connectedOutputStream = socket.outputStream

                startWriterThread(socket.outputStream)
                startReaderThread(socket.inputStream)

                Log.d(TAG, "Connected to ${device.address}")

                handler.post {

                    updateNotification("Connected to ${device.name}")

                    listener?.onConnected(device)

                    // Send whatever is currently on the clipboard as the
                    // connection's first message.
                    val clipText = readCurrentClipboardText()

                    if (clipText != null) {
                        sendText(clipText)
                    }

                    // Registered here (in the service, not the Activity) so
                    // it keeps firing for as long as the service is alive,
                    // independent of MainActivity's lifecycle.
                    registerClipboardListener()
                }

            } catch (e: IOException) {

                Log.e(TAG, "Connection to ${device.address} failed", e)

                runCatching { socket?.close() }

                connectedDevice = null

                handler.post {
                    ServiceCompat.stopForeground(
                        this@ClipboardSyncService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    listener?.onConnectionFailed(device)
                }

            } finally {

                isConnecting = false
            }

        }.start()
    }


    // ============================================================
    // DISCONNECT
    // ============================================================

    /** User-initiated disconnect from the Activity's Disconnect button. */
    fun disconnect() {
        closeConnection()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        listener?.onDisconnected()
    }

    private fun closeConnection() {

        unregisterClipboardListener()

        stopWriterThread()
        stopReaderThread()

        runCatching { connectedOutputStream?.close() }
        runCatching { connectedSocket?.close() }

        connectedOutputStream = null
        connectedSocket = null
        connectedDevice = null
        lastSentClipboardText = null

        lastReceivedText = null
        setPendingReceivedText(false)
    }


    // ============================================================
    // CLIPBOARD
    // ============================================================

    private fun readCurrentClipboardText(): String? {

        val clipboardManager =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        val foreground = isAppInForeground()

        if (!clipboardManager.hasPrimaryClip()) {
            Log.d(TAG, "readCurrentClipboardText: hasPrimaryClip=false, foreground=$foreground")
            return null
        }

        val clip = clipboardManager.primaryClip

        if (clip == null) {
            Log.d(TAG, "readCurrentClipboardText: primaryClip=null, foreground=$foreground")
            return null
        }

        if (clip.itemCount == 0) {
            Log.d(TAG, "readCurrentClipboardText: itemCount=0, foreground=$foreground")
            return null
        }

        // Only plain text is ever sent over the wire -- images, URIs,
        // HTML-only clips, etc. are skipped rather than coerced to a
        // string representation the other side didn't ask for.
        val description = clip.description
        if (description != null && !description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) {
            Log.d(TAG, "readCurrentClipboardText: non-text clip (${description.label}), skipping")
            return null
        }

        val text = clip.getItemAt(0).text?.toString()

        Log.d(
            TAG,
            "readCurrentClipboardText: foreground=$foreground, " +
                "textIsNull=${text == null}, textIsEmpty=${text?.isEmpty()}, " +
                "length=${text?.length}"
        )

        return if (text.isNullOrEmpty()) null else text
    }

    /**
     * Rough foreground/background check for diagnostic logging only -- not
     * used to gate any behavior. Reports whether *this process* currently
     * has any visible/foreground component, which correlates with whether
     * Android will actually let clipboard reads through.
     */
    private fun isAppInForeground(): Boolean {

        val activityManager =
            getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager

        val processInfo = android.app.ActivityManager.RunningAppProcessInfo()

        android.app.ActivityManager.getMyMemoryState(processInfo)

        return processInfo.importance ==
            android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun registerClipboardListener() {

        val clipboardManager =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        unregisterClipboardListener()

        val newListener = ClipboardManager.OnPrimaryClipChangedListener {

            Log.d(TAG, "OnPrimaryClipChangedListener fired")

            val text = readCurrentClipboardText()

            if (text != null) {
                sendTextIfNew(text)
            }
        }

        clipboardListener = newListener

        clipboardManager.addPrimaryClipChangedListener(newListener)
    }

    private fun unregisterClipboardListener() {

        val clipboardManager =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        clipboardListener?.let {
            clipboardManager.removePrimaryClipChangedListener(it)
        }

        clipboardListener = null
    }

    /**
     * Sends [text] only if it differs from the last thing we sent -- used
     * by the automatic clipboard-changed listener and by MainActivity's
     * onResume() catch-up read.
     */
    fun sendTextIfNew(text: String) {
        if (text != lastSentClipboardText) {
            sendText(text)
        }
    }

    /**
     * Queues [text] to be written to the currently connected socket, if
     * any, and always sends regardless of whether it matches the last
     * thing sent -- used directly by the manual "Send Clipboard" button so
     * a user tap always goes through. Safe to call from the main thread --
     * the actual write happens on the single dedicated writer thread, so
     * concurrent calls can never interleave their bytes on the wire.
     */
    fun sendText(text: String) {

        if (connectedOutputStream == null) {
            Log.d(TAG, "sendText: no connectedOutputStream, dropping (length=${text.length})")
            return
        }

        Log.d(TAG, "sendText: queuing message, length=${text.length}")

        lastSentClipboardText = text

        outgoingQueue.offer(text)
    }

    /**
     * The only thread that ever writes to [stream]. Blocks on the queue
     * and writes one full message at a time, so two overlapping sendText()
     * calls can never race each other on the socket.
     */
    private fun startWriterThread(stream: OutputStream) {

        stopWriterThread()

        outgoingQueue.clear()

        val thread = Thread {

            try {

                while (!Thread.currentThread().isInterrupted) {

                    val text = outgoingQueue.take()

                    writeFramedMessage(stream, text)
                }

            } catch (e: InterruptedException) {

                // Expected on disconnect -- stopWriterThread() interrupts
                // this thread to unblock it from queue.take().

            } catch (e: IOException) {

                Log.e(TAG, "Writer thread failed, connection likely dropped", e)

                handler.post {
                    closeConnection()
                    ServiceCompat.stopForeground(
                        this@ClipboardSyncService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )
                    listener?.onDisconnected()
                }
            }
        }

        writerThread = thread

        thread.start()
    }

    /**
     * Writes one message as [4-byte big-endian length][UTF-8 payload
     * bytes], with no delimiter character. A newline (or any other
     * character) delimiter breaks as soon as the clipboard text itself
     * contains that character -- e.g. multi-line clipboard text would get
     * split into several "messages" at each embedded newline, and a
     * receiver that overwrites its display per message ends up only
     * showing the last line. Framing by an explicit byte length sent
     * ahead of the payload avoids that: the receiver just reads exactly
     * that many bytes as one message, regardless of what's inside them.
     *
     * The Windows app's read loop needs to match this: read exactly 4
     * bytes, interpret them as a big-endian Int32 length, then read
     * exactly that many bytes as the message (accumulating across
     * multiple socket reads if needed -- a single Stream.Read() call is
     * not guaranteed to return all requested bytes at once).
     */
    private fun writeFramedMessage(stream: OutputStream, text: String) {

        val payload = text.toByteArray(Charsets.UTF_8)
        val length = payload.size

        val header = byteArrayOf(
            ((length ushr 24) and 0xFF).toByte(),
            ((length ushr 16) and 0xFF).toByte(),
            ((length ushr 8) and 0xFF).toByte(),
            (length and 0xFF).toByte()
        )

        stream.write(header)
        stream.write(payload)
        stream.flush()

        Log.d(TAG, "writeFramedMessage: wrote ${payload.size} bytes to socket")
    }

    private fun stopWriterThread() {

        writerThread?.interrupt()

        writerThread = null
    }


    // ============================================================
    // RECEIVE (mirrors the writer thread above, but reading)
    // ============================================================

    /**
     * The only thread that ever reads from [stream]. Blocks reading one
     * framed message at a time and hands each one off to
     * [onTextReceivedFromSocket]. Kept alive independently of
     * MainActivity so incoming text is picked up automatically in the
     * background, exactly like the outgoing writer thread.
     */
    private fun startReaderThread(stream: InputStream) {

        stopReaderThread()

        val thread = Thread {

            try {

                while (true) {

                    val text = readFramedMessage(stream) ?: break

                    onTextReceivedFromSocket(text)
                }

            } catch (e: InterruptedException) {

                // Not actually thrown by InputStream.read() (a blocking
                // socket read isn't interruptible that way), but kept for
                // symmetry with the writer thread / in case this ever
                // changes.

            } catch (e: IOException) {

                // Expected both when the remote end genuinely drops the
                // connection AND when *we* call closeConnection() (which
                // closes the socket to unblock this exact read()). The
                // identity check below tells the two apart.
                Log.d(TAG, "Reader thread stream closed", e)
            }

            handler.post {

                // If closeConnection() already cleared readerThread (a
                // deliberate disconnect, or a fresh connectToDevice()
                // replacing this one), this thread's exit was expected --
                // don't tear things down or notify the UI a second time.
                if (readerThread === Thread.currentThread()) {

                    Log.e(TAG, "Reader thread ended unexpectedly, connection likely dropped")

                    closeConnection()

                    ServiceCompat.stopForeground(
                        this@ClipboardSyncService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE
                    )

                    listener?.onDisconnected()
                }
            }
        }

        readerThread = thread

        thread.start()
    }

    private fun stopReaderThread() {

        readerThread?.interrupt()

        readerThread = null
    }

    /**
     * Reads one message as [4-byte big-endian length][UTF-8 payload
     * bytes] -- the exact framing [writeFramedMessage] produces on the
     * Windows side. Returns null on a clean EOF (remote closed the
     * stream) before any bytes of a new message arrived.
     */
    private fun readFramedMessage(stream: InputStream): String? {

        val header = readFully(stream, 4) ?: return null

        val length =
            ((header[0].toInt() and 0xFF) shl 24) or
            ((header[1].toInt() and 0xFF) shl 16) or
            ((header[2].toInt() and 0xFF) shl 8) or
            (header[3].toInt() and 0xFF)

        if (length < 0 || length > MAX_INCOMING_MESSAGE_BYTES) {
            throw IOException("Received invalid frame length: $length")
        }

        val payload = readFully(stream, length)
            ?: throw IOException("Stream closed mid-message")

        return String(payload, Charsets.UTF_8)
    }

    /**
     * Reads exactly [count] bytes, accumulating across multiple
     * InputStream.read() calls since a single call isn't guaranteed to
     * return everything requested at once. Returns null if the stream
     * hits EOF before any bytes of this call were read (a clean
     * disconnect between messages); throws if EOF happens partway
     * through (a message got cut off).
     */
    private fun readFully(stream: InputStream, count: Int): ByteArray? {

        if (count == 0) return ByteArray(0)

        val buffer = ByteArray(count)
        var offset = 0

        while (offset < count) {

            val read = stream.read(buffer, offset, count - offset)

            if (read == -1) {
                return if (offset == 0) null else throw IOException("Stream closed mid-message")
            }

            offset += read
        }

        return buffer
    }

    /**
     * Called on the reader thread as each message comes in. Hops to the
     * main thread since it touches the clipboard and the UI listener.
     */
    private fun onTextReceivedFromSocket(text: String) {

        Log.d(TAG, "onTextReceivedFromSocket: length=${text.length}")

        handler.post {

            lastReceivedText = text

            val applied = tryApplyToClipboard(text)

            setPendingReceivedText(!applied)

            if (applied) {
                updateNotification("Connected to ${connectedDevice?.name} — received clipboard")
            }
        }
    }

    /**
     * Actually writes [text] to the Android clipboard. Also updates the
     * echo-guard (lastSentClipboardText) on success so the
     * OnPrimaryClipChangedListener this triggers doesn't turn straight
     * around and send the same text back to Windows.
     */
    private fun tryApplyToClipboard(text: String): Boolean {

        return try {

            val clipboardManager =
                getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

            clipboardManager.setPrimaryClip(
                ClipData.newPlainText("WirelessPaste", text)
            )

            // Set *after* setPrimaryClip succeeds, and before returning
            // control to the looper -- the OnPrimaryClipChangedListener
            // callback is dispatched via the main looper's queue, so it
            // can't run until this call returns. That guarantees it sees
            // lastSentClipboardText already matching and skips re-sending.
            lastSentClipboardText = text

            true

        } catch (e: Exception) {

            Log.e(TAG, "Failed to auto-apply received clipboard text", e)

            false
        }
    }

    /**
     * The manual "Receive" button's backup path: forces the last text
     * read off the socket onto the clipboard, in case the automatic
     * apply silently failed or hasn't happened yet. Always clears the
     * pending highlight afterward, even if this attempt also fails,
     * since it's now a deliberate user action rather than something to
     * keep nagging about.
     */
    fun applyLastReceivedTextManually(): Boolean {

        val text = lastReceivedText ?: return false

        val applied = tryApplyToClipboard(text)

        setPendingReceivedText(false)

        return applied
    }

    private fun setPendingReceivedText(pending: Boolean) {

        hasPendingReceivedText = pending

        listener?.onReceivedClipboardStateChanged(pending)
    }


    // ============================================================
    // FOREGROUND NOTIFICATION
    // ============================================================

    private fun createNotificationChannel() {

        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "Clipboard sync connection",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Shows the active Bluetooth clipboard sync connection"
        }

        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {

        val openAppIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("BlueClip")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun startForegroundWithNotification(contentText: String) {

        val notification = buildNotification(contentText)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {

            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )

        } else {

            startForeground(NOTIFICATION_ID, notification)
        }
    }
}
