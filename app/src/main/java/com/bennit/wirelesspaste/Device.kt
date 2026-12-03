package com.bennit.wirelesspaste

/**
 * UI-layer model for a classic Bluetooth device, built from a discovered
 * android.bluetooth.BluetoothDevice while a scan is in progress. See
 * MainActivity.MIN_GOOD_SIGNAL_RSSI_DBM and BluetoothDevice.toAppDevice().
 *
 * Devices are no longer filtered by advertised service UUID -- every device
 * the system reports during discovery is shown, as long as its signal is
 * strong enough to be considered "active" and usable (see rssi below).
 *
 * isConnected here means "already bonded/paired with this phone"
 * (BluetoothDevice.bondState == BOND_BONDED) rather than a live connection,
 * since classic discovery doesn't expose a live connection state.
 */
data class Device(
    val name: String,
    val address: String, // MAC address, e.g. "AA:BB:CC:DD:EE:FF"
    val isConnected: Boolean = false,
    val rssi: Int? = null // Signal strength in dBm at time of discovery, closer to 0 is stronger. Null if unknown.
)
