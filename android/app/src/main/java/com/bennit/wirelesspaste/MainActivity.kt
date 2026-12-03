
package com.bennit.wirelesspaste

import android.Manifest
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.app.ActivityCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.recyclerview.widget.DividerItemDecoration
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity(), ClipboardSyncService.ConnectionListener {

    // ============================================================
    // UI VIEWS
    // ============================================================

    private lateinit var toolbar: Toolbar
    private lateinit var bluetoothStatusText: TextView
    private lateinit var bluetoothStatusDot: View
    private lateinit var pairNewDeviceButton: Button
    private lateinit var deviceRecyclerView: RecyclerView
    private lateinit var emptyStateText: TextView
    private lateinit var scanningContainer: View
    private lateinit var scanProgressBar: ProgressBar
    private lateinit var scanningStatusText: TextView
    private lateinit var connectedDeviceCard: View
    private lateinit var connectedDeviceName: TextView
    private lateinit var connectedDeviceAddress: TextView
    private lateinit var sendClipboardButton: Button
    private lateinit var receiveButton: Button
    private lateinit var receiveBadge: View
    private lateinit var disconnectButton: Button


    // ============================================================
    // BLUETOOTH
    // ============================================================

    private lateinit var bluetoothAdapter: BluetoothAdapter


    // ============================================================
    // DEVICE LIST
    // ============================================================

    private lateinit var deviceAdapter: DeviceAdapter

    private val deviceList = mutableListOf<Device>()

    private val activeDevices =
        LinkedHashMap<String, Device>()


    // ============================================================
    // CLIPBOARD SYNC SERVICE (owns the RFCOMM socket + clipboard
    // listener -- see ClipboardSyncService.kt. MainActivity only binds to
    // it to reflect connection state in the UI; the connection itself
    // lives independently of this Activity so it survives the app being
    // backgrounded.)
    // ============================================================

    private var clipboardSyncService: ClipboardSyncService? = null
    private var isServiceBound = false

    // If the user taps a device before onServiceConnected has fired (a
    // brief window right after launch), we queue it here instead of
    // dropping the tap -- it gets connected as soon as binding completes.
    private var pendingConnectDevice: Device? = null

    private val serviceConnection = object : ServiceConnection {

        override fun onServiceConnected(name: ComponentName, service: IBinder) {

            val binder = service as ClipboardSyncService.LocalBinder

            clipboardSyncService = binder.getService()
            isServiceBound = true

            clipboardSyncService?.setListener(this@MainActivity)

            // The service may already be mid-connection or connected from
            // before this Activity instance existed (e.g. it was
            // recreated after a config change, or the user reopened the
            // app while still connected in the background) -- reflect
            // that immediately instead of waiting for a new callback.
            syncUiWithServiceState()

            pendingConnectDevice?.let { device ->
                pendingConnectDevice = null
                connectToDevice(device)
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {

            clipboardSyncService = null
            isServiceBound = false
        }
    }


    // ============================================================
    // SCAN CONTROL
    // ============================================================

    private val handler =
        Handler(Looper.getMainLooper())

    private var isScanning = false


    // ============================================================
    // CONNECTION MODE
    // ============================================================

    private val connectionModes = listOf(
        "Bluetooth (Classic)",
        "Wi-Fi Direct — coming soon",
        "USB — coming soon"
    )

    private var selectedModeIndex = 0


    // ============================================================
    // CONSTANTS
    // ============================================================

    companion object {

        private const val TAG =
            "BluetoothDebug"

        private const val BLUETOOTH_PERMISSION_REQUEST_CODE =
            100
    }


    // ============================================================
    // ON CREATE
    // ============================================================

    override fun onCreate(
        savedInstanceState: Bundle?
    ) {

        super.onCreate(savedInstanceState)

        setContentView(
            R.layout.activity_main
        )

        bindViews()

        setupToolbar()

        setupBluetooth()

        setupRecyclerView()

        setupListeners()

        registerBluetoothReceiver()

        updateEmptyState(
            scanCompletedWithNoMatches = false
        )

        // Start the service independently of binding to it. Because it's
        // started (not just bound), it keeps running even while
        // MainActivity is unbound in onStop() -- binding is only used
        // here to receive UI callbacks while the Activity is visible.
        startService(
            Intent(this, ClipboardSyncService::class.java)
        )
    }

    override fun onStart() {

        super.onStart()

        val bound = bindService(
            Intent(this, ClipboardSyncService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )

        if (!bound) {

            Log.e(
                TAG,
                "bindService() returned false -- is ClipboardSyncService declared in AndroidManifest.xml?"
            )

            Toast.makeText(
                this,
                "Couldn't start clipboard sync service",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onStop() {

        super.onStop()

        if (isScanning) {
            finishScan()
        }

        clipboardSyncService?.setListener(null)

        if (isServiceBound) {
            unbindService(serviceConnection)
            isServiceBound = false
        }
    }


    // ============================================================
    // BIND UI VIEWS
    // ============================================================

    private fun bindViews() {

        toolbar =
            findViewById(R.id.toolbar)

        bluetoothStatusText =
            findViewById(R.id.bluetoothStatusText)

        bluetoothStatusDot =
            findViewById(R.id.bluetoothStatusDot)

        pairNewDeviceButton =
            findViewById(R.id.pairNewDeviceButton)

        deviceRecyclerView =
            findViewById(R.id.deviceRecyclerView)

        emptyStateText =
            findViewById(R.id.emptyStateText)

        scanningContainer =
            findViewById(R.id.scanningContainer)

        scanProgressBar =
            findViewById(R.id.scanProgressBar)

        scanningStatusText =
            findViewById(R.id.scanningStatusText)

        connectedDeviceCard =
            findViewById(R.id.connectedDeviceCard)

        connectedDeviceName =
            findViewById(R.id.connectedDeviceName)

        connectedDeviceAddress =
            findViewById(R.id.connectedDeviceAddress)

        sendClipboardButton =
            findViewById(R.id.sendClipboardButton)

        receiveButton =
            findViewById(R.id.receiveButton)

        receiveBadge =
            findViewById(R.id.receiveBadge)

        disconnectButton =
            findViewById(R.id.disconnectButton)
    }


    // ============================================================
    // TOOLBAR
    // ============================================================

    private fun setupToolbar() {

        setSupportActionBar(toolbar)
    }

    /**
     * The overflow ("3-dot") icon normally follows the app's day/night
     * theme, which made it render dark-on-dark when the system was in
     * dark mode. The toolbar itself is always the dark primary color
     * regardless of system theme, so the icon needs to be pinned to
     * white to match, rather than left to follow the theme.
     */
    private fun tintOverflowIconWhite() {

        val icon =
            toolbar.overflowIcon ?: return

        val tinted =
            DrawableCompat.wrap(icon).mutate()

        DrawableCompat.setTint(
            tinted,
            Color.WHITE
        )

        toolbar.overflowIcon = tinted
    }

    override fun onCreateOptionsMenu(
        menu: Menu
    ): Boolean {

        menuInflater.inflate(
            R.menu.main_menu,
            menu
        )

        tintOverflowIconWhite()

        return true
    }

    override fun onOptionsItemSelected(
        item: MenuItem
    ): Boolean {

        return when (item.itemId) {

            R.id.action_clipboard -> {

                showClipboardDialog()

                true
            }

            R.id.action_mode -> {

                showModeDialog()

                true
            }

            R.id.action_settings -> {

                startActivity(
                    Intent(
                        this,
                        SettingsActivity::class.java
                    )
                )

                true
            }

            R.id.action_info -> {

                showInfoDialog()

                true
            }

            else -> {

                super.onOptionsItemSelected(
                    item
                )
            }
        }
    }


    // ============================================================
    // CONNECTION MODE DIALOG
    // ============================================================

    private fun showModeDialog() {

        val adapter =
            object : ArrayAdapter<String>(
                this,
                android.R.layout.simple_list_item_single_choice,
                connectionModes
            ) {

                override fun isEnabled(
                    position: Int
                ): Boolean {

                    return position == 0
                }

                override fun getView(
                    position: Int,
                    convertView: View?,
                    parent: android.view.ViewGroup
                ): View {

                    val view =
                        super.getView(
                            position,
                            convertView,
                            parent
                        )

                    val textView =
                        view.findViewById<TextView>(
                            android.R.id.text1
                        )

                    textView.isEnabled =
                        isEnabled(position)

                    textView.setTextColor(

                        if (isEnabled(position)) {

                            Color.parseColor(
                                "#1A1D2B"
                            )

                        } else {

                            Color.parseColor(
                                "#9CA3AF"
                            )
                        }
                    )

                    return view
                }
            }

        AlertDialog.Builder(this)

            .setTitle(
                "Connection mode"
            )

            .setSingleChoiceItems(
                adapter,
                selectedModeIndex
            ) { dialog, which ->

                if (which == 0) {

                    selectedModeIndex =
                        which

                    dialog.dismiss()

                } else {

                    Toast.makeText(
                        this,
                        "This mode is coming soon",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            .setNegativeButton(
                "Cancel",
                null
            )

            .show()
    }


    // ============================================================
    // CLIPBOARD
    // ============================================================

    private fun showClipboardDialog() {

        val clipboardManager =
            getSystemService(
                Context.CLIPBOARD_SERVICE
            ) as ClipboardManager

        val clipText =
            readClipboardText(
                clipboardManager
            )

        val dialogView =
            layoutInflater.inflate(
                R.layout.dialog_clipboard,
                null
            )

        val contentText =
            dialogView.findViewById<TextView>(
                R.id.clipboardContentText
            )

        contentText.text =
            clipText ?: "No text in clipboard"

        AlertDialog.Builder(this)

            .setView(dialogView)

            .setPositiveButton(
                "Close",
                null
            )

            .show()
    }

    private fun readClipboardText(
        clipboardManager: ClipboardManager
    ): String? {

        if (
            !clipboardManager.hasPrimaryClip()
        ) {
            return null
        }

        val clip =
            clipboardManager.primaryClip
                ?: return null

        if (
            clip.itemCount == 0
        ) {
            return null
        }

        val text =
            clip.getItemAt(0)
                .text
                ?.toString()

        return if (
            text.isNullOrEmpty()
        ) {
            null
        } else {
            text
        }
    }

    private fun readCurrentClipboardText(): String? {

        val clipboardManager =
            getSystemService(
                Context.CLIPBOARD_SERVICE
            ) as ClipboardManager

        return readClipboardText(clipboardManager)
    }


    // ============================================================
    // INFO / ABOUT
    // ============================================================

    private fun showInfoDialog() {

        val dialogView =
            layoutInflater.inflate(
                R.layout.dialog_info,
                null
            )

        AlertDialog.Builder(this)

            .setView(dialogView)

            .setPositiveButton(
                "Close",
                null
            )

            .show()
    }


    // ============================================================
    // BLUETOOTH SETUP
    // ============================================================

    private fun setupBluetooth() {

        val bluetoothManager =
            getSystemService(
                Context.BLUETOOTH_SERVICE
            ) as BluetoothManager

        bluetoothAdapter =
            bluetoothManager.adapter

        if (
            !hasBluetoothConnectPermission()
        ) {
            return
        }

        setBluetoothAdapterStatus(
            bluetoothAdapter.isEnabled
        )
    }


    // ============================================================
    // RECYCLERVIEW
    // ============================================================

    private fun setupRecyclerView() {

        deviceAdapter =
            DeviceAdapter(

                devices =
                    deviceList,

                onRemoveClick =
                    { device, position ->

                        activeDevices.remove(
                            device.address
                        )

                        deviceAdapter.removeAt(
                            position
                        )

                        updateEmptyState(
                            deviceList.isEmpty()
                        )

                        Toast.makeText(
                            this,
                            "Removed ${device.name}",
                            Toast.LENGTH_SHORT
                        ).show()
                    },

                onDeviceClick =
                    { device, _ ->

                        connectToDevice(device)
                    }
            )

        deviceRecyclerView.layoutManager =
            LinearLayoutManager(this)

        deviceRecyclerView.adapter =
            deviceAdapter

        deviceRecyclerView.addItemDecoration(

            DividerItemDecoration(
                this,
                DividerItemDecoration.VERTICAL
            )
        )
    }


    // ============================================================
    // BUTTON LISTENER
    // ============================================================

    private fun setupListeners() {

        pairNewDeviceButton.setOnClickListener {

            if (
                !hasBluetoothPermissions()
            ) {

                requestBluetoothPermissions()

            } else if (
                isScanning
            ) {

                finishScan()

            } else {

                startClassicScan()
            }
        }

        sendClipboardButton.setOnClickListener {

            sendCurrentClipboard()
        }

        receiveButton.setOnClickListener {

            receiveNow()
        }

        disconnectButton.setOnClickListener {

            clipboardSyncService?.disconnect()
        }
    }

    /**
     * Manual "Receive" button -- backup for when the automatic
     * background apply (ClipboardSyncService's reader thread writing
     * straight to the clipboard as messages arrive) didn't take, for
     * whatever reason. Forces the last text received over the socket
     * onto the clipboard and clears the highlight.
     */
    private fun receiveNow() {

        val service = clipboardSyncService

        if (service == null || !service.isConnected) {

            Toast.makeText(
                this,
                "Not connected",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        val applied = service.applyLastReceivedTextManually()

        setReceiveBadgeVisible(false)

        Toast.makeText(
            this,
            if (applied) "Clipboard updated" else "No clipboard text received yet",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun setReceiveBadgeVisible(visible: Boolean) {

        receiveBadge.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /**
     * Manual "Send Clipboard" button -- unlike the automatic listener path,
     * this always sends the current clipboard text regardless of whether
     * it matches the last thing sent, since the user explicitly asked for
     * it (e.g. after backgrounding broke the automatic sync).
     */
    private fun sendCurrentClipboard() {

        val service = clipboardSyncService

        if (service == null || !service.isConnected) {

            Toast.makeText(
                this,
                "Not connected",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        val text = readCurrentClipboardText()

        if (text == null) {

            Toast.makeText(
                this,
                "Clipboard is empty",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        service.sendText(text)

        Toast.makeText(
            this,
            "Sent to ${service.connectedDevice?.name ?: "device"}",
            Toast.LENGTH_SHORT
        ).show()
    }


    // ============================================================
    // PERMISSION CHECKING
    // ============================================================

    private fun hasBluetoothPermissions(): Boolean {

        return if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.S
        ) {

            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_SCAN
            ) ==
                    PackageManager.PERMISSION_GRANTED &&

                    ActivityCompat.checkSelfPermission(
                        this,
                        Manifest.permission.BLUETOOTH_CONNECT
                    ) ==
                    PackageManager.PERMISSION_GRANTED

        } else {

            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) ==
                    PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasBluetoothConnectPermission(): Boolean {

        return if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.S
        ) {

            ActivityCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) ==
                    PackageManager.PERMISSION_GRANTED

        } else {

            true
        }
    }


    // ============================================================
    // REQUEST PERMISSIONS
    // ============================================================

    private fun requestBluetoothPermissions() {

        if (
            Build.VERSION.SDK_INT >=
            Build.VERSION_CODES.S
        ) {

            ActivityCompat.requestPermissions(

                this,

                arrayOf(

                    Manifest.permission.BLUETOOTH_SCAN,

                    Manifest.permission.BLUETOOTH_CONNECT
                ),

                BLUETOOTH_PERMISSION_REQUEST_CODE
            )

        } else {

            ActivityCompat.requestPermissions(

                this,

                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION
                ),

                BLUETOOTH_PERMISSION_REQUEST_CODE
            )
        }
    }


    // ============================================================
    // SCAN SETTINGS
    // ============================================================

    private fun getScanPeriodMillis(): Long {

        return SettingsActivity
            .getScanDurationSeconds(this)
            .times(1_000L)
    }


    // ============================================================
    // LOCATION CHECK
    // ============================================================

    private fun isLocationEnabled(): Boolean {

        val locationManager =
            getSystemService(
                Context.LOCATION_SERVICE
            ) as LocationManager

        return locationManager.isProviderEnabled(
            LocationManager.GPS_PROVIDER
        ) ||

                locationManager.isProviderEnabled(
                    LocationManager.NETWORK_PROVIDER
                )
    }


    // ============================================================
    // START BLUETOOTH DISCOVERY
    // ============================================================

    private fun startClassicScan() {

        Log.d(
            TAG,
            "Starting Bluetooth discovery"
        )

        if (
            !hasBluetoothPermissions()
        ) {

            requestBluetoothPermissions()

            return
        }

        if (
            !bluetoothAdapter.isEnabled
        ) {

            Toast.makeText(
                this,
                "Please turn on Bluetooth first",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        if (
            isScanning
        ) {

            return
        }

        if (

            Build.VERSION.SDK_INT <
                    Build.VERSION_CODES.S &&

                    !isLocationEnabled()

        ) {

            Toast.makeText(

                this,

                "Turn on Location in system settings",

                Toast.LENGTH_LONG

            ).show()

            return
        }


        // Clear previous scan results

        activeDevices.clear()

        deviceList.clear()

        deviceAdapter.notifyDataSetChanged()


        // Stop any previous discovery

        if (
            bluetoothAdapter.isDiscovering
        ) {

            bluetoothAdapter.cancelDiscovery()
        }


        // Start discovery

        val started =
            bluetoothAdapter.startDiscovery()

        Log.d(
            TAG,
            "startDiscovery() returned: $started"
        )

        if (
            !started
        ) {

            Toast.makeText(

                this,

                "Could not start Bluetooth discovery",

                Toast.LENGTH_SHORT

            ).show()

            return
        }


        // Mark scanning as active

        isScanning = true


        val scanPeriodMillis =
            getScanPeriodMillis()


        scanningStatusText.text =
            "Scanning for devices..."


        showScanningState()


        pairNewDeviceButton.text =
            "Stop Scanning"


        Toast.makeText(

            this,

            "Scanning for nearby Bluetooth devices...",

            Toast.LENGTH_SHORT

        ).show()


        handler.postDelayed(

            {

                finishScan()

            },

            scanPeriodMillis

        )
    }


    // ============================================================
    // FINISH SCAN
    // ============================================================

    private fun finishScan() {

        if (
            !isScanning
        ) {

            return
        }

        Log.d(
            TAG,
            "Finishing Bluetooth discovery"
        )

        handler.removeCallbacksAndMessages(
            null
        )

        if (

            hasBluetoothPermissions() &&

                    bluetoothAdapter.isDiscovering

        ) {

            bluetoothAdapter.cancelDiscovery()
        }

        isScanning = false

        pairNewDeviceButton.text =
            "Discover Devices"

        hideScanningState()

        updateEmptyState(
            deviceList.isEmpty()
        )

        val message =

            if (
                deviceList.isEmpty()
            ) {

                "No nearby devices were found"

            } else {

                "Found ${deviceList.size} device(s)"
            }

        Toast.makeText(

            this,

            message,

            Toast.LENGTH_SHORT

        ).show()
    }


    // ============================================================
    // CONNECT TO DEVICE
    // ============================================================

    /**
     * Delegates the actual RFCOMM connect to ClipboardSyncService -- see
     * that class for the socket handling. This just kicks it off and lets
     * the ConnectionListener callbacks below drive the UI.
     */
    private fun connectToDevice(device: Device) {

        if (!hasBluetoothConnectPermission()) {

            requestBluetoothPermissions()

            return
        }

        val service = clipboardSyncService

        if (service == null) {

            // Not bound yet -- queue this device and connect automatically
            // once onServiceConnected fires (see serviceConnection above).
            pendingConnectDevice = device

            Toast.makeText(
                this,
                "Still starting up, connecting to ${device.name}…",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        if (service.isConnected && service.connectedDevice?.address == device.address) {

            Toast.makeText(
                this,
                "Already connected to ${device.name}",
                Toast.LENGTH_SHORT
            ).show()

            return
        }

        service.connectToDevice(device)
    }


    // ============================================================
    // CONNECTIONLISTENER CALLBACKS (from ClipboardSyncService)
    // ============================================================

    override fun onConnecting(device: Device) {

        // Reuse the scanning status row to show connection progress: hides
        // the device list and shows a spinner + status line, right where
        // "Scanning for devices…" normally appears.
        scanningStatusText.text =
            "Connecting to ${device.name}…"

        showScanningState()
    }

    override fun onConnected(device: Device) {

        showConnectedUi(device)

        Toast.makeText(
            this,
            "Connected to ${device.name}",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onConnectionFailed(device: Device) {

        hideScanningState()

        pairNewDeviceButton.isEnabled = true

        updateEmptyState(
            scanCompletedWithNoMatches = deviceList.isEmpty()
        )

        Toast.makeText(
            this,
            "Could not connect to ${device.name}",
            Toast.LENGTH_SHORT
        ).show()
    }

    override fun onReceivedClipboardStateChanged(hasPendingText: Boolean) {

        setReceiveBadgeVisible(hasPendingText)
    }

    override fun onDisconnected() {

        connectedDeviceCard.visibility = View.GONE

        setReceiveBadgeVisible(false)

        pairNewDeviceButton.isEnabled = true

        updateEmptyState(
            scanCompletedWithNoMatches = deviceList.isEmpty()
        )

        Toast.makeText(
            this,
            "Disconnected",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showConnectedUi(device: Device) {

        hideScanningState()

        deviceRecyclerView.visibility = View.GONE

        emptyStateText.visibility = View.GONE

        connectedDeviceName.text = device.name

        connectedDeviceAddress.text = device.address

        connectedDeviceCard.visibility = View.VISIBLE

        pairNewDeviceButton.isEnabled = false
    }

    /**
     * Called right after binding, in case the service was already
     * connected (or connecting) from before this Activity instance bound
     * to it -- e.g. the app was reopened while still connected in the
     * background.
     */
    private fun syncUiWithServiceState() {

        val service = clipboardSyncService ?: return

        val device = service.connectedDevice ?: return

        if (service.isConnected) {
            showConnectedUi(device)
            setReceiveBadgeVisible(service.hasPendingReceivedText)
        } else {
            onConnecting(device)
        }
    }


    // ============================================================
    // REAL-TIME CLIPBOARD SYNC CATCH-UP
    // ============================================================

    /**
     * Android only allows reading the clipboard while the app has window
     * focus, so the service's change-listener alone misses copies made in
     * other apps while WirelessPaste didn't have focus to see them.
     * Catching up here, once focus returns, covers the common "copy
     * elsewhere, switch back" flow. (This still only works while the app
     * is in the foreground -- see the note in ClipboardSyncService about
     * true background clipboard capture.)
     */
    override fun onResume() {

        super.onResume()

        val service = clipboardSyncService ?: return

        if (!service.isConnected) {
            return
        }

        val text = readCurrentClipboardText()

        if (text != null) {
            service.sendTextIfNew(text)
        }
    }


    // ============================================================
    // REFRESH DEVICE LIST
    // ============================================================

    private fun refreshDeviceList() {

        deviceList.clear()

        deviceList.addAll(

            activeDevices.values.sortedByDescending {

                it.rssi ?: Int.MIN_VALUE
            }
        )

        deviceAdapter.notifyDataSetChanged()

        updateEmptyState(
            scanCompletedWithNoMatches = false
        )
    }


    // ============================================================
    // EXTRACT DEVICE
    // ============================================================

    private fun extractDevice(

        intent: Intent

    ): BluetoothDevice? {

        return if (

            Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.TIRAMISU

        ) {

            intent.getParcelableExtra(

                BluetoothDevice.EXTRA_DEVICE,

                BluetoothDevice::class.java
            )

        } else {

            @Suppress(
                "DEPRECATION"
            )

            intent.getParcelableExtra(

                BluetoothDevice.EXTRA_DEVICE
            )
        }
    }


    // ============================================================
    // EXTRACT RSSI
    // ============================================================

    private fun extractRssi(

        intent: Intent

    ): Int? {

        val rssi =

            intent.getShortExtra(

                BluetoothDevice.EXTRA_RSSI,

                Short.MIN_VALUE
            )


        return if (

            rssi ==
                    Short.MIN_VALUE

        ) {

            null

        } else {

            rssi.toInt()
        }
    }


    // ============================================================
    // CONVERT TO APP DEVICE
    // ============================================================

    private fun BluetoothDevice.toAppDevice(

        rssi: Int?

    ): Device {

        val deviceName =

            if (
                hasBluetoothConnectPermission()
            ) {

                name ?: "Unknown device"

            } else {

                "Unknown device"
            }


        return Device(

            name =
                deviceName,

            address =
                address,

            isConnected =

                bondState ==
                        BluetoothDevice.BOND_BONDED,

            rssi =
                rssi
        )
    }


    // ============================================================
    // BLUETOOTH STATUS UI
    // ============================================================

    private fun setBluetoothAdapterStatus(

        isOn: Boolean

    ) {

        if (
            isOn
        ) {

            bluetoothStatusText.text =
                "Bluetooth is On"

            bluetoothStatusDot.setBackgroundResource(

                R.drawable.dot_connected
            )

        } else {

            bluetoothStatusText.text =
                "Bluetooth is Off"

            bluetoothStatusDot.setBackgroundResource(

                R.drawable.dot_disconnected
            )
        }
    }


    // ============================================================
    // PERMISSION RESULT
    // ============================================================

    override fun onRequestPermissionsResult(

        requestCode: Int,

        permissions: Array<out String>,

        grantResults: IntArray

    ) {

        super.onRequestPermissionsResult(

            requestCode,

            permissions,

            grantResults
        )


        if (

            requestCode ==
                    BLUETOOTH_PERMISSION_REQUEST_CODE

        ) {

            if (

                grantResults.isNotEmpty() &&

                        grantResults.all {

                            it ==
                                    PackageManager.PERMISSION_GRANTED
                        }

            ) {

                startClassicScan()

            } else {

                Toast.makeText(

                    this,

                    "Bluetooth permission is required",

                    Toast.LENGTH_SHORT

                ).show()
            }
        }
    }


    // ============================================================
    // SCANNING UI
    // ============================================================

    private fun showScanningState() {

        scanningContainer.visibility =
            View.VISIBLE

        deviceRecyclerView.visibility =
            View.GONE

        emptyStateText.visibility =
            View.GONE

        connectedDeviceCard.visibility =
            View.GONE
    }

    private fun hideScanningState() {

        scanningContainer.visibility =
            View.GONE
    }


    // ============================================================
    // EMPTY STATE
    // ============================================================

    private fun updateEmptyState(

        scanCompletedWithNoMatches: Boolean

    ) {

        if (

            deviceList.isEmpty()

        ) {

            emptyStateText.text =

                if (

                    scanCompletedWithNoMatches

                ) {

                    "No nearby devices were found.\n" +
                            "Tap \"Discover Devices\" to scan again."

                } else {

                    "No devices yet.\n" +
                            "Tap \"Discover Devices\" to get started."
                }


            emptyStateText.visibility =
                View.VISIBLE

            deviceRecyclerView.visibility =
                View.GONE

        } else {

            emptyStateText.visibility =
                View.GONE

            deviceRecyclerView.visibility =
                View.VISIBLE
        }
    }


    // ============================================================
    // BLUETOOTH BROADCAST RECEIVER
    // ============================================================

    private val bluetoothReceiver =

        object : BroadcastReceiver() {

            override fun onReceive(

                context: Context,

                intent: Intent

            ) {

                Log.d(

                    TAG,

                    "Broadcast received: ${intent.action}"
                )


                when (
                    intent.action
                ) {


                    // ----------------------------------------
                    // DEVICE FOUND
                    // ----------------------------------------

                    BluetoothDevice.ACTION_FOUND -> {

                        Log.d(

                            TAG,

                            "ACTION_FOUND received"
                        )


                        val device =
                            extractDevice(
                                intent
                            )


                        if (
                            device == null
                        ) {

                            Log.d(

                                TAG,

                                "Could not extract BluetoothDevice"
                            )

                            return
                        }


                        Log.d(

                            TAG,

                            "Found device: ${device.address}"
                        )


                        val rssi =
                            extractRssi(
                                intent
                            )


                        activeDevices[

                            device.address

                        ] =
                            device.toAppDevice(
                                rssi
                            )


                        refreshDeviceList()
                    }


                    // ----------------------------------------
                    // DISCOVERY FINISHED
                    // ----------------------------------------

                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {

                        Log.d(

                            TAG,

                            "Discovery finished"
                        )


                        if (
                            isScanning
                        ) {

                            finishScan()
                        }
                    }


                    // ----------------------------------------
                    // BLUETOOTH STATE CHANGED
                    // ----------------------------------------

                    BluetoothAdapter.ACTION_STATE_CHANGED -> {

                        val state =

                            intent.getIntExtra(

                                BluetoothAdapter.EXTRA_STATE,

                                -1
                            )


                        setBluetoothAdapterStatus(

                            state ==
                                    BluetoothAdapter.STATE_ON
                        )
                    }
                }
            }
        }


    // ============================================================
    // REGISTER BLUETOOTH RECEIVER
    // ============================================================

    private fun registerBluetoothReceiver() {

        val filter =
            IntentFilter().apply {

                addAction(
                    BluetoothDevice.ACTION_FOUND
                )

                addAction(
                    BluetoothAdapter.ACTION_DISCOVERY_FINISHED
                )

                addAction(
                    BluetoothAdapter.ACTION_STATE_CHANGED
                )
            }


        if (

            Build.VERSION.SDK_INT >=
                    Build.VERSION_CODES.TIRAMISU

        ) {

            registerReceiver(

                bluetoothReceiver,

                filter,

                Context.RECEIVER_EXPORTED
            )

        } else {

            registerReceiver(

                bluetoothReceiver,

                filter
            )
        }


        Log.d(

            TAG,

            "Bluetooth receiver registered"
        )
    }


    // ============================================================
    // ACTIVITY LIFECYCLE
    // ============================================================

    override fun onDestroy() {

        super.onDestroy()

        handler.removeCallbacksAndMessages(
            null
        )

        // Note: we deliberately do NOT stop ClipboardSyncService here --
        // it was started independently in onCreate() and should keep
        // running (and the connection stay open) even after this Activity
        // is destroyed. It only gets torn down when the user taps
        // Disconnect, which calls service.disconnect() directly.

        runCatching {

            unregisterReceiver(
                bluetoothReceiver
            )
        }
    }
}
