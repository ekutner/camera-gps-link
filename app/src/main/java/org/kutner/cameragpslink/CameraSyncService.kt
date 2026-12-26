package org.kutner.cameragpslink

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.bluetooth.*
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.abs

data class CameraConnection(
    val device: BluetoothDevice,
    var gatt: BluetoothGatt? = null,
    var isConnected: Boolean = false,
    var isConnecting: Boolean = false,
    var isBonded: Boolean = true,
    var locationUpdateRunnable: Runnable? = null,
    var disconnectTimestamp: Long? = null,
    var quickConnectRunnable: Runnable? = null,
    var isRcProbeErrorReceived: Boolean = false,
    var retries: Long = 0,
    var isRemoteControlEnabled: Boolean = false,
    var bondAttempts: Int = 0,
    // Time is synced right after the first location write completes, so that write isn't delayed
    var isTimeSyncPending: Boolean = false
) {
    // Override equals and hashCode to ensure updates are detected
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CameraConnection) return false
        return device.address == other.device.address &&
                isConnected == other.isConnected &&
                isConnecting == other.isConnecting &&
                isBonded == other.isBonded
    }

    override fun hashCode(): Int {
        var result = device.address.hashCode()
        result = 31 * result + isConnected.hashCode()
        result = 31 * result + isConnecting.hashCode()
        result = 31 * result + isBonded.hashCode()
        return result
    }
}

data class FoundDevice(
    val device: BluetoothDevice,
    val protocolVersion: Int,
    val isRemoteControlEnabled: Boolean,
    val isLocationLinkingEnabled: Boolean,
    val isPairingEnabled: Boolean
)


class CameraSyncService : Service() {

    // --- Constants ---
    companion object {
        private const val TAG = "CameraSyncService"
        private const val FOREGROUND_NOTIFICATION_POST_DELAY = 15000L
        private const val FOREGROUND_NOTIFICATION_CHECK_INTERVAL = 15 * 60 * 1000L
        // All other constants have been moved to Constants.kt
    }

    // --- Service components ---
    private val binder = LocalBinder()
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var notificationHelper: NotificationHelper

    // --- Bluetooth & Location ---
    private lateinit var bluetoothManager: BluetoothManager
    private lateinit var bluetoothAdapter: BluetoothAdapter
    private lateinit var bleScanner: android.bluetooth.le.BluetoothLeScanner
    private lateinit var fusedLocationClient: FusedLocationProviderClient

    // --- Multiple camera connections ---
    private val cameraConnections = Collections.synchronizedMap(mutableMapOf<String, CameraConnection>())
    private val autoScanCallbacks = mutableMapOf<String, ScanCallback>()

    // --- State for UI ---
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log

    private val _connectedCameras = MutableStateFlow<List<CameraConnection>>(emptyList())
    val connectedCameras: StateFlow<List<CameraConnection>> = _connectedCameras

    private val _foundDevices = MutableStateFlow<List<FoundDevice>>(emptyList())
    val foundDevices: StateFlow<List<FoundDevice>> = _foundDevices

    private var lastKnownLocation: Location? = null
    private lateinit var locationCallback: LocationCallback

    private val _isManualScanning = MutableStateFlow(false)
    val isManualScanning: StateFlow<Boolean> = _isManualScanning

    private val _isRemoteControlEnabled = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isRemoteControlEnabled: StateFlow<Map<String, Boolean>> = _isRemoteControlEnabled

    private val _isFocusAcquired = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isFocusAcquired: StateFlow<Map<String, Boolean>> = _isFocusAcquired

    private val _isShutterReady = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isShutterReady: StateFlow<Map<String, Boolean>> = _isShutterReady

    private val _isRecordingVideo = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val isRecordingVideo: StateFlow<Map<String, Boolean>> = _isRecordingVideo

    private val _shutterTriggeredFromNotification = MutableStateFlow<String?>(null)
    private val shutterTriggeredFromNotification: StateFlow<String?> = _shutterTriggeredFromNotification

    private val _shutterErrorMessage = MutableStateFlow<String?>(null)
    val shutterErrorMessage: StateFlow<String?> = _shutterErrorMessage

    private val _showBondingErrorDialog = MutableStateFlow<String?>(null)
    val showBondingErrorDialog: StateFlow<String?> = _showBondingErrorDialog

    private var isForegroundServiceStarted = false
    private var foregroundServiceStartTime = 0L
    private var isFetchingLocation = false

    inner class LocalBinder : Binder() {
        fun getService(): CameraSyncService = this@CameraSyncService
    }

    override fun onBind(intent: Intent): IBinder = binder

    // --- Broadcast Receiver for Bluetooth State ---
    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
                    forgetAutoScans(state)
                    disconnectAllCameras(state)
                }
                if (state == BluetoothAdapter.STATE_ON) {
                    diag("Bluetooth turned on, initializing BLE scanner...")
                    bluetoothAdapter.bluetoothLeScanner?.let {
                        bleScanner = it
                        log("BLE scanner initialized. Restarting scans for saved cameras...")
                        cameraConnections.values.forEach { connection ->
                            if (!connection.isConnected && !connection.isConnecting) {
                                startAutoScan(connection.device.address)
                            }
                        }
                    }
                }
            }
        }
    }

    // --- Broadcast Receiver for the user dismissing the foreground service notification ---
    private val foregroundNotificationDismissedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            diag("Foreground notification dismissed by the user, posting it again.")
            if (isForegroundServiceStarted) {
                notificationHelper.notify(Constants.NOTIFICATION_ID_FOREGROUND_SERVICE, notificationHelper.createSearchingNotification())
            }
        }
    }

    // Also catches the notification being removed by something other than the user, which doesn't
    // trigger the delete intent. Doesn't hold a wake lock, so it only runs when the phone is awake anyway.
    private val foregroundNotificationCheck = object : Runnable {
        override fun run() {
            restoreForegroundNotification()
            handler.postDelayed(this, FOREGROUND_NOTIFICATION_CHECK_INTERVAL)
        }
    }

    // --- Broadcast Receiver for Bonding ---
    private val bondStateReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == BluetoothDevice.ACTION_BOND_STATE_CHANGED) {
                val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                } ?: return

                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR)
                val previousState = intent.getIntExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.ERROR)

                // Check if the state changed from BONDING to BONDED
                if (state == BluetoothDevice.BOND_BONDED && previousState == BluetoothDevice.BOND_BONDING) {
                    log("Bond established with ${device.address}.")

                    val connection = cameraConnections[device.address]
                    // If we have an active GATT connection, proceed to discover services
                    // This resumes the flow interrupted in onConnectionStateChange or onMtuChanged
                    if (connection?.gatt != null) {
                        connection.bondAttempts = 0 // Reset attempts counter
                        connection.isBonded = true
                        log("Proceeding with service discovery for ${device.address}...")

                        // Add a small delay to allow the Bluetooth stack to stabilize after bonding
                        handler.postDelayed({
                            try {
                                connection.gatt?.discoverServices()
                            } catch (e: Exception) {
                                log("Error discovering services after bond: ${e.message}")
                            }
                        }, 500)
                    }
                } else if (state == BluetoothDevice.BOND_NONE && previousState == BluetoothDevice.BOND_BONDING) {
                    log("Bonding failed for ${device.address}.")
                    val connection = cameraConnections[device.address]
                    connection?.isBonded = false
                }
                updateConnectionsList()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.installCrashHandler(this)
        DiagnosticsLog.logProcessExitReasons(this)
        DiagnosticsLog.logEnvironment(this)
        diag("Service onCreate (pid=${android.os.Process.myPid()}).")
        val localizedContext = LanguageManager.wrapContext(baseContext)
        notificationHelper = NotificationHelper(localizedContext)

        // Register the Bond State Receiver
        val filter = IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        registerReceiver(bondStateReceiver, filter)

        // Register the Bluetooth State Receiver (to recover if BT was off at startup)
        val btStateFilter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        registerReceiver(bluetoothStateReceiver, btStateFilter)

        ContextCompat.registerReceiver(
            this,
            foregroundNotificationDismissedReceiver,
            IntentFilter(Constants.ACTION_FOREGROUND_NOTIFICATION_DISMISSED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        initializeBluetoothAndLocation()
        loadSavedCameras()
        if (cameraConnections.isNotEmpty()) {
            startService()
        }
        log("Service created.")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        diag("Service received start command (action=${intent?.action}, flags=$flags, startId=$startId${if (intent == null) ", restarted by system" else ""}).")

        // Always start foreground immediately to avoid ANR
        if (!startService()) {
            // Without a location foreground service the app can't sync GPS, so instead of
            // running uselessly (or crashing and being restarted again), ask the user to reopen it.
            diag("Cannot run in the background, stopping and notifying the user.")
            notificationHelper.showBootNotification(R.string.notification_service_stopped_message)
            stopSelf()
            return START_NOT_STICKY
        }

        // Handle shutter action from notification
        if (intent?.action == Constants.ACTION_TRIGGER_SHUTTER) {
            val deviceAddress = intent.getStringExtra(Constants.EXTRA_DEVICE_ADDRESS)
            if (deviceAddress != null) {
                triggerShutter(deviceAddress, fromNotification = true)
            } else {
                log("Received shutter action without device address.")
            }
            return START_STICKY
        }

        if (!hasRequiredPermissions()) {
            diag("Permissions not granted. Stopping.")
            stopService()
            return START_NOT_STICKY
        }

        // Try to reconnect to saved cameras if we have any
        if (cameraConnections.isNotEmpty()) {
            cameraConnections.values.forEach { connection ->
                if (!connection.isConnected && !connection.isConnecting) {
                    startAutoScan(connection.device.address)
                }
            }
        } else {
            // No saved cameras, stop the service
            diag("No saved cameras, stopping service.")
            stopService()
            return START_NOT_STICKY
        }

        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    override fun onDestroy() {
        super.onDestroy()
        // Unregister broadcast receivers
        try {
            unregisterReceiver(bondStateReceiver)
        } catch (e: IllegalArgumentException) {
            // Receiver not registered or already unregistered
        }
        try {
            unregisterReceiver(bluetoothStateReceiver)
        } catch (e: IllegalArgumentException) {
            // Receiver not registered or already unregistered
        }
        try {
            unregisterReceiver(foregroundNotificationDismissedReceiver)
        } catch (e: IllegalArgumentException) {
            // Receiver not registered or already unregistered
        }

        stopAutoScan()
        cameraConnections.values.forEach { connection ->
            stopLocationUpdates(connection)
            cancelQuickConnectTimer(connection.device.address)
            connection.gatt?.close()
        }
        cameraConnections.clear()
        stopService()
        diag("Service destroyed.")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        diag("Task removed (app swiped away from recents).")
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        diag("onTrimMemory(level=$level).")
    }

    @Deprecated("Deprecated in Java")
    override fun onLowMemory() {
        @Suppress("DEPRECATION")
        super.onLowMemory()
        diag("onLowMemory.")
    }

    /** Returns false if the system doesn't allow the foreground service to start. */
    private fun startService(): Boolean {
        if (!isForegroundServiceStarted) {
            log("Starting foreground service...")
            try {
                startForeground(Constants.NOTIFICATION_ID_FOREGROUND_SERVICE, notificationHelper.createSearchingNotification())
            } catch (e: Exception) {
                // A location foreground service can't be started from the background while location
                // is only granted "while using the app", e.g. when the system restarts the sticky service.
                diag("Failed to start foreground service: $e")
                return false
            }
            isForegroundServiceStarted = true
            foregroundServiceStartTime = SystemClock.elapsedRealtime()
            handler.postDelayed(foregroundNotificationCheck, FOREGROUND_NOTIFICATION_CHECK_INTERVAL)
            updateProcessStateSummary()
            diag("Foreground service started.")
        }
        else {
            log("Foreground service already started.")
            restoreForegroundNotification()
        }
        return true
    }

    /**
     * Android lets the user dismiss the notification of a foreground service while the service keeps
     * running, and startForeground() is only called once, so nothing else would ever bring it back.
     */
    private fun restoreForegroundNotification() {
        // Android can defer showing the notification by about 10 seconds after calling startForeground()
        val isJustStarted = SystemClock.elapsedRealtime() - foregroundServiceStartTime < FOREGROUND_NOTIFICATION_POST_DELAY
        if (isForegroundServiceStarted && !isJustStarted && notificationHelper.postForegroundNotificationIfMissing()) {
            diag("Foreground notification was missing without being dismissed by the user, posted it again.")
        }
    }

    private fun stopService() {
        if (isForegroundServiceStarted) {
            diag("Stopping foreground service...")
            handler.removeCallbacks(foregroundNotificationCheck)
            stopBackgroundLocationFetching()
            stopForeground(STOP_FOREGROUND_REMOVE)
            isForegroundServiceStarted = false
            stopSelf()
        }
    }

    // --- Core Logic ---

    fun dismissBondingErrorDialog() {
        _showBondingErrorDialog.value = null
    }

    private fun parseCameraFeatureState(packetData: ByteArray, tagId:Byte, featureMask: Int, defaultValue: Boolean): Boolean {
        // Start scanning at position 13.
        // Each tag is 3 bytes: [1 byte ID] [2 bytes Value (Little Endian)].
        // We loop as long as there is room for a full 3-byte tag.
        var i = 6
        while (i <= packetData.size - 3) {
            if (packetData[i] == tagId) {
                // Found the group. Extract the 2-byte value in Little Endian order.
                // byte[i+1] is the Low Byte, byte[i+2] is the High Byte.
                val lowByte = packetData[i + 1].toInt() and 0xFF
                val highByte = packetData[i + 2].toInt() and 0xFF

                val tagValue = (highByte shl 8) or lowByte

                // Perform bitwise AND with the mask and return true if any bits match
                return (tagValue and featureMask) != 0
            }

            // Move to the next 3-byte tag
            i += 3
        }
        return defaultValue
    }
    private fun createAutoScanCallback(deviceAddress: String): ScanCallback {
        return object : ScanCallback() {
            @SuppressLint("MissingPermission")
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                log("Found saved device ${getDeviceDisplayString(deviceAddress)}. Connecting...")
                result
                val connection = cameraConnections[deviceAddress] ?: return
                if (connection.isConnected || connection.isConnecting) {
                    // This is meant to handle scenarios where the device is discovered multiple time
                    // it seems to be quite common when using LOW_POWER mode
                    log("Device ${getDeviceDisplayString(connection)} is already connected or connecting. Not connecting again.")
                    return
                }

                val sonyData = result.scanRecord?.getManufacturerSpecificData(Constants.SONY_MANUFACTURER_ID)
                if (sonyData != null) {
                    val hexString = sonyData.joinToString(separator = " ") { String.format("%02X", it) }
                    log("Sony manufacturer data: ${getDeviceDisplayString(deviceAddress)}: $hexString")

                    // When "Cnct. while power off" is enabled the camera will still be discoverable even when it's off
                    val isCameraOn = parseCameraFeatureState(sonyData, 0x21, 0x40, true)
                    if (!isCameraOn) {
                        log("The camera ${getDeviceDisplayString(connection)} is powered off. Not connecting.")
                        return
                    }
                    connection.isRemoteControlEnabled = parseCameraFeatureState(sonyData, 0x22, 0x04, false)
                    updateStatusMap(_isRemoteControlEnabled, deviceAddress, connection.isRemoteControlEnabled)
                    log("Device ${getDeviceDisplayString(connection)} Remote Control Enabled: ${connection.isRemoteControlEnabled}")
                }

                stopAutoScan(deviceAddress)
                connectToDevice(result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                log("Auto-scan failed for ${getDeviceDisplayString(deviceAddress)}: $errorCode. Retrying...")
                // The scan is not running, keeping it here would make startAutoScan() skip the retry
                autoScanCallbacks.remove(deviceAddress)
                handler.postDelayed({ startAutoScan(deviceAddress) }, 3000)
            }
        }
    }


    @SuppressLint("MissingPermission")
    fun startAutoScan(deviceAddress: String) {
        if (!isAdapterAndScannerReady()) return
        val connection = cameraConnections[deviceAddress] ?: return
        if (connection.gatt != null) {

            // Check if deviceAddress is currently connected
            val bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
            val connectedDevices = bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)
            val isConnected = connectedDevices.contains(connection.device)
            if (isConnected) {
                log("startAutoScan() found previous active gatt connection for ${getDeviceDisplayString(deviceAddress)} disconnecting it")
                connection.gatt?.disconnect()
                return
            }
            log("startAutoScan() found previous gatt connection for ${getDeviceDisplayString(deviceAddress)} but it's not connected so destroying it")
            connection.gatt?.close()
            connection.gatt = null
            connection.isConnected = false
            connection.isConnecting = false
        }

        val cameraSettings = AppSettingsManager.getCameraSettings(this, deviceAddress)

        if (cameraSettings.connectionMode == 1) { // Mode 1
            if (!autoScanCallbacks.containsKey(deviceAddress)) {
                    // Make sure gatt connection is closed just in case we're switching from mode 2 to mode 1

                val scanMode = determineScanMode(connection, cameraSettings)

                val scanModeText = when (scanMode) {
                    ScanSettings.SCAN_MODE_LOW_LATENCY -> "LOW_LATENCY (Quick Connect)"
                    else -> "LOW_POWER"
                }
                log("Connection mode 1: Starting auto-scan for ${getDeviceDisplayString(deviceAddress)} deviceAddress with scan mode: $scanModeText")

                val callback = createAutoScanCallback(deviceAddress)
                autoScanCallbacks[deviceAddress] = callback

                val scanFilter = ScanFilter.Builder().setDeviceAddress(deviceAddress).build()
                val scanSettings = ScanSettings.Builder().setScanMode(scanMode).build()
                bleScanner.startScan(listOf(scanFilter), scanSettings, callback)

                // Set up quick connect timer if needed
                createQuickConnectTimer(connection, cameraSettings, deviceAddress)
            }
            else {
                log("Auto-scan already in progress for ${getDeviceDisplayString(deviceAddress)}.")
            }
        }
        else {
            // connectionMode == 2
            // Cancel quick connect timer in case we switched from mode 1
            cancelQuickConnectTimer(deviceAddress)

            val device: BluetoothDevice =
                bluetoothManager.adapter.getRemoteDevice(deviceAddress)
            connection.gatt = device.connectGatt(
                this,
                true,
                createGattCallback(deviceAddress),
                BluetoothDevice.TRANSPORT_AUTO
            )
            log("Connection mode 2: Created GATT connection with autoConnect=true for ${getDeviceDisplayString(deviceAddress)}")
        }
    }
    @SuppressLint("MissingPermission")
    private fun stopAutoScan(deviceAddress: String? = null) {
        log("Stopping auto-scan for ${deviceAddress ?: "all"}...")
        if (deviceAddress != null) {
            // Cancel pending BT scan
            autoScanCallbacks[deviceAddress]?.let { callback ->
                try {
                    bleScanner.stopScan(callback)
                } catch (e: Exception) {
                    log("Error stopping auto scan for ${getDeviceDisplayString(deviceAddress)}: ${e.message}")
                }
                autoScanCallbacks.remove(deviceAddress)
            }
            cancelQuickConnectTimer(deviceAddress)

            val connection = cameraConnections[deviceAddress]
            connection?.gatt?.close()
            connection?.gatt = null
        }
        else {
            autoScanCallbacks.values.forEach { callback ->
                try {
                    bleScanner.stopScan(callback)
                } catch (e: Exception) {
                    log("Error stopping auto scan: ${e.message}")
                }
            }
            autoScanCallbacks.clear()
            connectedCameras.value.forEach { connection ->
                connection.gatt?.close()
                connection.gatt = null
                connection.isConnected = false
                connection.isConnecting = false
            }
        }
    }

    /**
     * Scans don't survive Bluetooth being turned off. Forget them so that startAutoScan() starts new
     * ones when it's back on, instead of assuming they're still running and never finding the camera.
     */
    @SuppressLint("MissingPermission")
    private fun forgetAutoScans(bluetoothState: Int) {
        diag("Bluetooth turning off (state=$bluetoothState), forgetting ${autoScanCallbacks.size} auto-scan(s).")
        autoScanCallbacks.forEach { (deviceAddress, callback) ->
            cancelQuickConnectTimer(deviceAddress)
            try {
                bleScanner.stopScan(callback)
            } catch (e: Exception) {
                log("Error stopping auto scan for ${getDeviceDisplayString(deviceAddress)}: ${e.message}")
            }
        }
        autoScanCallbacks.clear()
    }

    /**
     * Close GATT connections when Bluetooth turns off instead of waiting for onConnectionStateChange(),
     * which may not arrive, so the location updates stop writing to a dead connection. The auto-scans
     * are restarted when Bluetooth turns back on.
     */
    private fun disconnectAllCameras(bluetoothState: Int) {
        val connections = cameraConnections.filterValues { it.gatt != null }
        if (connections.isEmpty()) return
        diag("Bluetooth turning off (state=$bluetoothState), closing ${connections.size} camera connection(s).")
        connections.forEach { (deviceAddress, connection) ->
            cleanUpDisconnectedCamera(connection, deviceAddress)
        }
        updateConnectionsList()
        notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
    }

    fun resetAutoScan(deviceAddress: String) {
        stopAutoScan(deviceAddress)
        startAutoScan(deviceAddress)
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(device: BluetoothDevice, foundDevice: FoundDevice? = null) {
        // This method is used both for initiating a connection in mode 1
        // and for adding a new camera in either mode 1 or 2
        if (!hasRequiredPermissions() || !isAdapterAndScannerReady()) return

        val address = device.address

        // Don't connect if already connected or connecting
        cameraConnections[address]?.let { connection ->
            if (connection.isConnected || connection.isConnecting) {
                log("connectToDevice() already connected or connecting to ${getDeviceDisplayString(device)}")
                return
            }
        }

        val connection = cameraConnections.getOrPut(address) {
            CameraConnection(device = device)
        }

        connection.isConnecting = true
        connection.gatt = device.connectGatt(this, false, createGattCallback(address), BluetoothDevice.TRANSPORT_AUTO)


        // Start fetching location in the background so it's
        // ready when the connection is established
        startBackgroundLocationFetching()

        // Save immediately when connecting to a new camera
        if (!AppSettingsManager.hasSavedCamera(this, address)) {
            val protocolVersion = foundDevice?.protocolVersion?:0
            connection.isRemoteControlEnabled = foundDevice?.isRemoteControlEnabled?:false
            updateStatusMap(_isRemoteControlEnabled, address, connection.isRemoteControlEnabled)
            log("Saving camera settings for $address with protocol version $protocolVersion and remote control enabled ${connection.isRemoteControlEnabled}")
            AppSettingsManager.addSavedCamera(this, address, protocolVersion )
        }

        updateConnectionsList()
//        notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
    }

    /**
     * Tears down a camera connection that is gone and restarts the auto-scan so it reconnects when the
     * camera is available again. Callers update the connections list and notifications afterwards.
     */
    @SuppressLint("MissingPermission")
    private fun cleanUpDisconnectedCamera(connection: CameraConnection, deviceAddress: String) {
        connection.isConnected = false
        connection.isConnecting = false
        connection.isTimeSyncPending = false
        connection.gatt?.close()
        connection.gatt = null

        // Record disconnect timestamp for quick connect
        val timestamp = System.currentTimeMillis()
        connection.disconnectTimestamp = timestamp
        AppSettingsManager.updateDisconnectTimestamp(this, deviceAddress, timestamp)

        stopLocationUpdates(connection)
        stopBackgroundLocationFetching()

        notificationHelper.clearShutterErrorNotification(deviceAddress)

        // Restart auto-scan for this device
        startAutoScan(deviceAddress)
    }

    /**
     * A GATT write threw, which means the connection is unusable. Typically the Bluetooth process died
     * (DeadObjectException), and then onConnectionStateChange() may never report the disconnect, so
     * clean up here. Posted to the handler so it never runs in the middle of the caller's work.
     */
    private fun handleConnectionLost(deviceAddress: String, gatt: BluetoothGatt) {
        handler.post {
            val connection = cameraConnections[deviceAddress] ?: return@post
            // Already cleaned up, or a new connection has replaced the failed one
            if (connection.gatt !== gatt) return@post
            diag("Connection to ${getDeviceDisplayString(deviceAddress)} lost after a failed write, cleaning up.")
            cleanUpDisconnectedCamera(connection, deviceAddress)
            updateConnectionsList()
            notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
        }
    }

    private fun createGattCallback(deviceAddress: String): BluetoothGattCallback {
        return object : BluetoothGattCallback() {
            @SuppressLint("MissingPermission")
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                val connection = cameraConnections[deviceAddress] ?: return
                val cameraSettings = AppSettingsManager.getCameraSettings(this@CameraSyncService, deviceAddress)

                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connection.isConnected = true
                    connection.isConnecting = false
                    connection.retries = 0
                    updateStatusMap(_isFocusAcquired, deviceAddress, false)
                    updateStatusMap(_isShutterReady, deviceAddress, false)
                    updateStatusMap(_isRecordingVideo, deviceAddress, false)

                    if (cameraSettings.connectionMode == 1) {
                        log("Connection mode 1: Connected to ${getDeviceDisplayString(gatt.device)}. Requesting MTU...")
                        gatt.requestMtu(Constants.REQUEST_MTU_SIZE)

                    }
                    else {
                        log("Connection mode 2: Connected to ${getDeviceDisplayString(gatt.device)}. Discovering services (skipping MTU)...")
                        startBackgroundLocationFetching()       // In mode 2 background location wasn't started in connectToDevice()
                        if (gatt.device.bondState == BluetoothDevice.BOND_BONDED) {
                            handler.postDelayed({ gatt.discoverServices() }, 100)
                        }
                        else {
                            log("onConnectionStateChange: Device not bonded. Starting pairing...")
                            gatt.device.createBond()
                            connection.bondAttempts += 1
                            connection.isBonded = false
                            if (connection.bondAttempts >= 3) {
                                _showBondingErrorDialog.value = deviceAddress
                                connection.bondAttempts = 0
                            }
                        }
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    log("Disconnected from ${getDeviceDisplayString(gatt.device)}.")
                    cleanUpDisconnectedCamera(connection, deviceAddress)
                }

                updateConnectionsList()
                notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted, ) { log(it) }
            }

            @SuppressLint("MissingPermission")
            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                val connection = cameraConnections[deviceAddress] ?: return
                if (gatt.device.bondState == BluetoothDevice.BOND_BONDED) {
                    log("MTU set to $mtu for ${getDeviceDisplayString(gatt.device)}. Discovering services...")
                    gatt.discoverServices()
                } else {
                    log("onMtuChanged: Device not bonded. Starting pairing...")
                    gatt.device.createBond()
                    connection.bondAttempts += 1
                    connection.isBonded = false
                    if (connection.bondAttempts >= 3) {
                        _showBondingErrorDialog.value = deviceAddress
                        connection.bondAttempts = 0
                    }
                    updateConnectionsList()
                }
            }

            @SuppressLint("MissingPermission")
            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                val cameraSettings = AppSettingsManager.getCameraSettings(this@CameraSyncService, deviceAddress)
                if (cameraSettings.protocolVersion == Constants.PROTOCOL_VERSION_CREATORS_APP) {
                    // Protocol version 0x65 (101) requires the endpoint lock and enable calls to be made before sending location data
                    log("Services discovered for ${getDeviceDisplayString(gatt.device)}. with protocol version ${cameraSettings.protocolVersion} Locking endpoint...")
                    lockLocationEndpoint(gatt, deviceAddress)
                }
                else {
                    // Previous protocol using Imaging Edge didn't need the location endpoint lock and enable commands
                    log("Services discovered for ${getDeviceDisplayString(gatt.device)}. with protocol version ${cameraSettings.protocolVersion} Sending location...")
                    sendLocationData(deviceAddress)
                    handler.postDelayed({ startLocationUpdates(deviceAddress) }, 500)
                }
                // These delays were empirically tested with A7R5 and may not work correctly for other cameras
                handler.postDelayed({ setupStatusNotifications(gatt, cameraSettings) }, 100)
            }

            @SuppressLint("MissingPermission")
            private fun setupStatusNotifications(gatt: BluetoothGatt, cameraSettings: CameraSettings) : Boolean {
                val deviceAddress = gatt.device.address
                val service = gatt.getService(Constants.REMOTE_CONTROL_SERVICE_UUID)
                val statusChar = service?.getCharacteristic(Constants.REMOTE_CONTROL_STATUS_UUID)

                if (statusChar != null) {
                    log("Enabling status notifications for ${getDeviceDisplayString(gatt.device)}")
                    gatt.setCharacteristicNotification(statusChar, true)

                    val descriptor = statusChar.getDescriptor(Constants.CLIENT_CHARACTERISTIC_CONFIG_UUID)
                    if (descriptor != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                        } else {
                            @Suppress("DEPRECATION")
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            @Suppress("DEPRECATION")
                            gatt.writeDescriptor(descriptor)
                        }

                        // Check if remote control is enabled when we can't read it from the manufacturer data
                        if (cameraSettings.connectionMode == 2 || cameraSettings.protocolVersion != Constants.PROTOCOL_VERSION_CREATORS_APP) {
                            updateStatusMap(_isRemoteControlEnabled, deviceAddress, false)
                            handler.postDelayed({ probeRemoteControl(deviceAddress) }, 100)
                        }
                        return true
                    }
                    else {
                        log("Status characteristic descriptor not found for ${getDeviceDisplayString(gatt.device)}")
                    }
                } else {
                    log("Remote control status characteristic not found for ${getDeviceDisplayString(gatt.device)}")
                }
                val connection = cameraConnections[deviceAddress] ?: return false
                connection.isRcProbeErrorReceived = true
                updateStatusMap(_isRemoteControlEnabled, deviceAddress, false )
                return false
            }

            override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
                val connection = cameraConnections[deviceAddress] ?: return

                if (status == BluetoothGatt.GATT_SUCCESS) {
                    connection.retries = 0

                    when (characteristic.uuid) {
                        Constants.LOCK_LOCATION_ENDPOINT_UUID -> {
                            log("Endpoint locked for ${getDeviceDisplayString(gatt.device)} -> Enabling location updates...")
                            enableLocationUpdates(gatt, deviceAddress)
                        }
                        Constants.ENABLE_LOCATION_UPDATES_UUID -> {
                            log("Location updates enabled for ${getDeviceDisplayString(gatt.device)} -> Sending location...")
                            // The first location update is sometimes ignored by the camera so we
                            // start the update schedule at a 500ms delay, which will send another update
                            // Only one GATT write can be in flight, so the time is synced once this first
                            // location write completes. Without a location to send, sync it right away.
                            if (sendLocationData(deviceAddress)) {
                                connection.isTimeSyncPending = true
                            } else {
                                connection.isTimeSyncPending = !synchronizeTime(gatt, deviceAddress)
                            }
                            handler.postDelayed({ startLocationUpdates(deviceAddress) }, 500)
                        }
                        Constants.LOCATION_CHARACTERISTIC_UUID -> {
                            if (connection.isTimeSyncPending) {
                                connection.isTimeSyncPending = !synchronizeTime(gatt, deviceAddress)
                            }
                        }
                        Constants.TIME_CHARACTERISTIC_UUID -> {
                            log("Time synced for ${getDeviceDisplayString(gatt.device)}.")
                        }
                    }
                } else {
                    log("Write failed for ${characteristic.uuid} on ${getDeviceDisplayString(gatt.device)} with status $status")

                    when (characteristic.uuid) {
                        Constants.TIME_CHARACTERISTIC_UUID -> {
                            // Retry after the next successful location write
                            connection.isTimeSyncPending = true
                        }
                        Constants.ENABLE_LOCATION_UPDATES_UUID -> {
                            if (connection.retries < Constants.MAX_BT_RETRIES) {
                                connection.retries++
                                handler.postDelayed({ enableLocationUpdates(gatt, deviceAddress) },500 * connection.retries)
                            }
                        }
                        Constants.LOCK_LOCATION_ENDPOINT_UUID -> {
                            if (connection.retries < Constants.MAX_BT_RETRIES) {
                                handler.postDelayed({ lockLocationEndpoint(gatt, deviceAddress) },500 * connection.retries)
                                connection.retries++
                            }
                        }
                        Constants.REMOTE_CONTROL_CHARACTERISTIC_UUID -> {
                            if (status == 144 || status == 133) {
                                // Check if this shutter was triggered from notification
//                                if (_shutterTriggeredFromNotification.value == deviceAddress) {
//                                    _shutterTriggeredFromNotification.value = null
//                                    notificationHelper.showShutterErrorNotification(deviceAddress, connection)
//                                } else {
//                                    _shutterErrorMessage.value = this@CameraSyncService.getString(R.string.error_shutter_message_long)
//                                }
                                val connection = cameraConnections[deviceAddress] ?: return
                                connection.isRcProbeErrorReceived = true
                                updateStatusMap(_isRemoteControlEnabled, deviceAddress, false )
                                log("Remote control error received for ${getDeviceDisplayString(gatt.device)}")
                            }
                        }
                    }
                }
            }
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (characteristic.uuid == Constants.REMOTE_CONTROL_STATUS_UUID) {
                    val address = gatt.device.address
                    val cameraStatus = CameraStatus.fromBytes(value)

                    // Mark remote control as enabled as soon as any status change is received
                    if (!_isRemoteControlEnabled.value.getOrDefault(address, false) &&
                        cameraStatus != CameraStatus.REMOTE_CONTROL_DISABLED) {
                        updateStatusMap(_isRemoteControlEnabled, address, true)
                        notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
                        log("Remote control is ENABLED for $address")
                    }

                    when (cameraStatus) {
                        // Focus Status
                        CameraStatus.FOCUS_ACQUIRED -> {
                            updateStatusMap(_isFocusAcquired, address, true)
                        }
                        CameraStatus.FOCUS_LOST -> {
                            updateStatusMap(_isFocusAcquired, address, false)
                        }

                        // Shutter Status
                        CameraStatus.SHUTTER_READY -> {
                            updateStatusMap(_isShutterReady, address, true)
                        }
                        CameraStatus.SHUTTER_ACTIVE -> {
                            updateStatusMap(_isShutterReady, address, false)
                        }

                        // Video Recording Status
                        CameraStatus.VIDEO_STARTED -> {
                            updateStatusMap(_isRecordingVideo, address, true)
                        }
                        CameraStatus.VIDEO_STOPPED -> {
                            updateStatusMap(_isRecordingVideo, address, false)
                        }

                        CameraStatus.REMOTE_CONTROL_DISABLED -> {
                            updateStatusMap(_isRemoteControlEnabled, address, false)
                            notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
                            log("Remote control is DISABLED for $address")
                        }
                        else -> {
                            log("Received unknown status packet: ${value.toHexString()}")
                        }
                    }
                }
            }


            // Compatibility for older Android versions
            @Suppress("OVERRIDE_DEPRECATION")
            @Deprecated("Deprecated in Java")
            override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION")
                onCharacteristicChanged(gatt, characteristic, characteristic.value)
            }

        }
    }

    fun probeRemoteControl(deviceAddress: String) {
        val connection = cameraConnections[deviceAddress] ?: return
        connection.isRcProbeErrorReceived = false

        probeRemoteControlInternal(deviceAddress, 5)
    }

    private fun probeRemoteControlInternal(deviceAddress: String, retryCount: Int) {
        var isRemoteControlDisabled = false
        val connection = cameraConnections[deviceAddress]
        if (connection!=null && connection.isRcProbeErrorReceived) {
            updateStatusMap(_isRemoteControlEnabled, deviceAddress, false)
            isRemoteControlDisabled = true
        }
        if (retryCount > 0 && !isRemoteControlDisabled) {
            sendRemoteCommand(deviceAddress, RemoteControlCommand.REMOTE_CONTROL_PROBE)
            handler.postDelayed(
                {
                    probeRemoteControlInternal(deviceAddress, retryCount - 1)
                }, 250
            )
        }
        else {
            if (!isRemoteControlDisabled) {
                updateStatusMap(_isRemoteControlEnabled, deviceAddress, true)
            }
            notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted,) { log(it) }
        }
    }

    // Helper to update maps
    private fun updateStatusMap(flow: MutableStateFlow<Map<String, Boolean>>, address: String, newValue: Boolean) {
        val currentMap = flow.value.toMutableMap()
        if (currentMap[address] != newValue) {
            currentMap[address] = newValue
            flow.value = currentMap
        }
    }

    private fun determineScanMode(connection: CameraConnection, cameraSettings: CameraSettings): Int {
        if (!cameraSettings.quickConnectEnabled) {
            return ScanSettings.SCAN_MODE_LOW_POWER
        }

        // If duration is 0, always use low latency
        if (cameraSettings.quickConnectDurationMinutes == 0) {
            return ScanSettings.SCAN_MODE_LOW_LATENCY
        }

        // Check if we're within the quick connect window
        val disconnectTime = connection.disconnectTimestamp
        if (disconnectTime != null) {
            val elapsedMinutes = (System.currentTimeMillis() - disconnectTime) / (60 * 1000)
            if (elapsedMinutes < cameraSettings.quickConnectDurationMinutes) {
                return ScanSettings.SCAN_MODE_LOW_LATENCY
            }
        }

        return ScanSettings.SCAN_MODE_LOW_POWER
    }


    private fun createQuickConnectTimer(connection: CameraConnection, cameraSettings: CameraSettings, deviceAddress: String) {
        // Cancel any existing timer
        cancelQuickConnectTimer(deviceAddress)

        if (!cameraSettings.quickConnectEnabled || cameraSettings.quickConnectDurationMinutes == 0) {
            return
        }

        val disconnectTime = connection.disconnectTimestamp ?: return
        val elapsedMillis = System.currentTimeMillis() - disconnectTime
        val durationMillis = cameraSettings.quickConnectDurationMinutes * 60 * 1000L
        val remainingMillis = durationMillis - elapsedMillis

        if (remainingMillis > 0) {
            log("Quick Connect timer set for ${getDeviceDisplayString(deviceAddress)}: ${remainingMillis / 1000} seconds remaining")
            val runnable = Runnable {
                log("Quick Connect period expired for ${getDeviceDisplayString(deviceAddress)}, switching to low power scan")
                // Restart scan with low power mode
                resetAutoScan(deviceAddress)
            }
            connection.quickConnectRunnable = runnable
            handler.postDelayed(runnable, remainingMillis)
        }
    }

    private fun cancelQuickConnectTimer(deviceAddress: String) {
        val connection = cameraConnections[deviceAddress]
        connection?.quickConnectRunnable?.let { runnable ->
            handler.removeCallbacks(runnable)
            connection.quickConnectRunnable = null
        }
    }


    // --- Public Functions for UI to Call ---

    @SuppressLint("MissingPermission")
    fun forgetDevice(deviceAddress: String) {
        log("Forgetting device ${getDeviceDisplayString(deviceAddress)}...")

        cameraConnections[deviceAddress]?.let { connection ->
            // Cancel quick connect timer
            connection.quickConnectRunnable?.let { runnable ->
                handler.removeCallbacks(runnable)
            }

            // Stop all device related activities
            stopLocationUpdates(connection)
            stopAutoScan(deviceAddress)

            notificationHelper.cancel(connection.device.address.hashCode())
            notificationHelper.clearShutterErrorNotification(deviceAddress)

            // Remove from connections map
            cameraConnections.remove(deviceAddress)

            // Remove all camera settings (Quick Connect + disconnect timestamp)
            AppSettingsManager.removeSavedCamera(this, deviceAddress)

            // Update UI
            updateConnectionsList()

            log("Device ${getDeviceDisplayString(deviceAddress)} forgotten successfully")

            // Stop service if no more cameras
            if (cameraConnections.isEmpty()) {
                log("No more cameras, stopping service")
                stopService()
            }
        } ?: log("Device ${getDeviceDisplayString(deviceAddress)} not found in connections")

        notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
    }

    fun onSettingsChanged(deviceAddress: String) {
        val connection = cameraConnections[deviceAddress]
        connection?.let {
            if (!connection.isConnecting && !connection.isConnected) {
                // Don't interrupt an active connection but if there isn't one
                // we rest the auto scan to apply the new settings
                resetAutoScan(deviceAddress)
            }
        }
        // update the notifications in case the camera name has changed
        notificationHelper.updateNotifications(cameraConnections.values, isRemoteControlEnabled.value, isForegroundServiceStarted) { log(it) }
    }

    // --- New device scan ---
    @SuppressLint("MissingPermission")
    fun startManualScan() {
        if (!hasRequiredPermissions() || !isAdapterAndScannerReady()) return
        if (_isManualScanning.value) return

        log("Starting manual scan for new cameras...")
        _isManualScanning.value = true
        _foundDevices.value = emptyList()

        val scanFilter = ScanFilter.Builder().setManufacturerData(Constants.SONY_MANUFACTURER_ID, Constants.SONY_DEVICE_TYPE_CAMERA).build()
        val scanSettings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        bleScanner.startScan(listOf(scanFilter), scanSettings, manualScanCallback)

        handler.postDelayed({ stopManualScan() }, Constants.MANUAL_SCAN_PERIOD)
    }

    private val manualScanCallback = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val currentDevices = _foundDevices.value.toMutableList()
            if (currentDevices.none { it.device.address == result.device.address } &&
                !cameraConnections.containsKey(result.device.address)) {
                // Extract protocol version from manufacturer data
                val sonyData = result.scanRecord?.getManufacturerSpecificData(Constants.SONY_MANUFACTURER_ID)
                if (sonyData != null) {
                    val protocolVersion = sonyData?.getOrNull(2)?.toInt() ?: 0
                    val isRemoteControlEnabled = parseCameraFeatureState(sonyData, 0x22, 0x04, false)
                    val isLocationLinkingEnabled = true // parseCameraFeatureState(sonyData, 0x22, 0x10)
                    val isPairingEnabled = parseCameraFeatureState(sonyData, 0x22, 0x40, true)

                    val device = FoundDevice(result.device, protocolVersion = protocolVersion,
                        isRemoteControlEnabled = isRemoteControlEnabled, isLocationLinkingEnabled = isLocationLinkingEnabled,
                        isPairingEnabled = isPairingEnabled)
                    val hexString = sonyData.joinToString(separator = " ") { String.format("%02X", it) }
                    log("Found manual device: ${getDeviceDisplayString(result.device)} with data: $hexString\nParsed data: $device")
                    currentDevices.add(device)
                    _foundDevices.value = currentDevices
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            log("Manual scan failed: $errorCode")
            _isManualScanning.value = false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopManualScan() {
        if (_isManualScanning.value && isAdapterAndScannerReady()) {
            log("Manual scan stopped.")
            _isManualScanning.value = false
            bleScanner.stopScan(manualScanCallback)
        }
    }

    // --- Characteristic Writes ---
    @SuppressLint("MissingPermission")
    private fun lockLocationEndpoint(gatt: BluetoothGatt, deviceAddress: String) {
        val lockChar = gatt.getService(Constants.PICT_SERVICE_UUID)?.getCharacteristic(Constants.LOCK_LOCATION_ENDPOINT_UUID)
        if (lockChar == null) {
            log("Lock Location Endpoint characteristic (dd30) not found for ${getDeviceDisplayString(deviceAddress)}!")
            return
        }
        writeCharacteristic(deviceAddress, gatt, lockChar, byteArrayOf(0x01), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }

    @SuppressLint("MissingPermission")
    private fun enableLocationUpdates(gatt: BluetoothGatt, deviceAddress: String) {
        val enableChar = gatt.getService(Constants.PICT_SERVICE_UUID)?.getCharacteristic(Constants.ENABLE_LOCATION_UPDATES_UUID)
        if (enableChar == null) {
            log("Enable Location Updates characteristic (dd31) not found for ${getDeviceDisplayString(deviceAddress)}!")
            return
        }
        writeCharacteristic(deviceAddress, gatt, enableChar, byteArrayOf(0x01), BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }

    @SuppressLint("MissingPermission")
    /** Returns false if the write could not be started and should be retried. */
    private fun synchronizeTime(gatt: BluetoothGatt, deviceAddress: String): Boolean {
        val timeChar = gatt.getService(Constants.TIME_SERVICE_UUID)?.getCharacteristic(Constants.TIME_CHARACTERISTIC_UUID)
        if (timeChar == null) {
            log("Time characteristic not found for ${getDeviceDisplayString(gatt.device)} -> Skipping sync.")
            return true
        }
        log("Syncing time for ${getDeviceDisplayString(gatt.device)} ...")

        val cal = Calendar.getInstance()
        val localTimezone = TimeZone.getDefault()
        val currentTimeMillis = System.currentTimeMillis()
        val dstActive = if (localTimezone.inDaylightTime(Date(currentTimeMillis))) {
            1.toShort()
        } else {
            0.toShort()
        }

        // The TZ hours byte is signed (two's complement, e.g. UTC-6 = 0xFA). Sending 24 + hours for
        // zones behind UTC (UTC-6 = 18) makes the camera read the zone as UTC+18, and its clock ends up
        // exactly one day behind (issue #4).
        val (tzOffsetHours, tzOffsetMinutes) = getRawUtcOffset()
        val payload = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .put(byteArrayOf(0x0c, 0x00, 0x00.toByte()))
            .putShort(cal.get(Calendar.YEAR).toShort())
            .put((cal.get(Calendar.MONTH) + 1).toByte())
            .put(cal.get(Calendar.DAY_OF_MONTH).toByte())
            .put(cal.get(Calendar.HOUR_OF_DAY).toByte())
            .put(cal.get(Calendar.MINUTE).toByte())
            .put(cal.get(Calendar.SECOND).toByte())
            .put(dstActive.toByte())
            .put(tzOffsetHours.toByte())
            .put(tzOffsetMinutes.toByte())
            .array()

        return writeCharacteristic(deviceAddress, gatt, timeChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }

    fun getRawUtcOffset(): Pair<Int, Int> {
        val timeZone: TimeZone = TimeZone.getDefault()
        val rawOffsetMillis: Int = timeZone.rawOffset

        val totalSeconds = (rawOffsetMillis / 1000)

        val sign = if (totalSeconds < 0) -1 else 1
        val absSeconds = abs(totalSeconds)

        val hours = (absSeconds / 3600) * sign
        val minutes = (absSeconds % 3600) / 60

        return Pair(hours, minutes)
    }

    @SuppressLint("MissingPermission")
    private fun startLocationUpdates(deviceAddress: String) {
        if (!hasRequiredPermissions()) {
            log("Cannot start location updates: Permissions not granted")
            return
        }

        val connection = cameraConnections[deviceAddress] ?: let {
            log("Cannot start location updates: Camera ${getDeviceDisplayString(deviceAddress)} not connected")
            return
        }

        log("Starting to stream location data to ${getDeviceDisplayString(deviceAddress)} ...")

        val runnable = object : Runnable {
            override fun run() {
                sendLocationData(deviceAddress)
                handler.postDelayed(this, Constants.LOCATION_UPDATE_INTERVAL)
            }
        }

        connection.locationUpdateRunnable = runnable
        handler.post(runnable)
    }

    @SuppressLint("MissingPermission")
    /** Returns true if a location write was started. */
    private fun sendLocationData(deviceAddress: String): Boolean {
        val  location = lastKnownLocation
        if (location == null) {
            log("No pre-fetched location data to send to ${getDeviceDisplayString(deviceAddress)} skipping location update.")
            return false
        }

        val connection = cameraConnections[deviceAddress] ?: let {
            log("Cannot send location data: Camera ${getDeviceDisplayString(deviceAddress)} not in connections list")
            return false
        }
        val gatt = connection.gatt ?: let {
            log("Cannot send location data: Camera ${getDeviceDisplayString(deviceAddress)} GATT not connected")
            return false
        }

        val locationChar = gatt.getService(Constants.PICT_SERVICE_UUID)?.getCharacteristic(Constants.LOCATION_CHARACTERISTIC_UUID)
        if (locationChar == null) {
            log("Location characteristic not found for ${getDeviceDisplayString(deviceAddress)}.")
            return false
        }

        val buffer = ByteBuffer.allocate(95).order(ByteOrder.BIG_ENDIAN)
        val utcCalendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        val localTimezone = TimeZone.getDefault()
        val currentTimeMillis = System.currentTimeMillis()

        buffer.putShort(0x005D)
        buffer.put(byteArrayOf(0x08, 0x02, 0xFC.toByte()))
        buffer.put(0x03.toByte())
        buffer.put(byteArrayOf(0x00, 0x00, 0x10, 0x10, 0x10))
        buffer.putInt((location.latitude * 10_000_000).toInt())
        buffer.putInt((location.longitude * 10_000_000).toInt())
        buffer.putShort(utcCalendar.get(Calendar.YEAR).toShort())
        buffer.put((utcCalendar.get(Calendar.MONTH) + 1).toByte())
        buffer.put(utcCalendar.get(Calendar.DAY_OF_MONTH).toByte())
        buffer.put(utcCalendar.get(Calendar.HOUR_OF_DAY).toByte())
        buffer.put(utcCalendar.get(Calendar.MINUTE).toByte())
        buffer.put(utcCalendar.get(Calendar.SECOND).toByte())
        buffer.position(91)
        buffer.putShort((localTimezone.rawOffset / 60000).toShort())
        val dstOffset = if (localTimezone.inDaylightTime(Date(currentTimeMillis))) {
            (localTimezone.dstSavings / 60000).toShort()
        } else {
            0.toShort()
        }
        buffer.putShort(dstOffset)

        val payload = buffer.array()

        if (!writeCharacteristic(deviceAddress, gatt, locationChar, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)) {
            return false
        }
        log("Location data sent to ${getDeviceDisplayString(deviceAddress)}")
        return true
    }

    @SuppressLint("MissingPermission")
    fun triggerShutter(deviceAddress: String? = null, fromNotification: Boolean = false) {
        if (deviceAddress != null) {
            if (fromNotification) {
                _shutterTriggeredFromNotification.value = deviceAddress
            }

            log("Triggering shutter for ${getDeviceDisplayString(deviceAddress)}...")
            sendRemoteCommand(deviceAddress, RemoteControlCommand.FULL_SHUTTER_DOWN)
            handler.postDelayed({
                sendRemoteCommand(deviceAddress, RemoteControlCommand.FULL_SHUTTER_UP)
            }, 200)
        }
    }

    @SuppressLint("MissingPermission")
    fun sendRemoteCommand(deviceAddress: String, command: RemoteControlCommand) {
        val connection = cameraConnections[deviceAddress]
        if (connection == null || !connection.isConnected) {
            log("Cannot send remote command: Camera ${getDeviceDisplayString(deviceAddress)} not connected when sending command ${command.name}")
            return
        }

        val gatt = connection.gatt ?: return
        val remoteControlChar = gatt.getService(Constants.REMOTE_CONTROL_SERVICE_UUID)
            ?.getCharacteristic(Constants.REMOTE_CONTROL_CHARACTERISTIC_UUID)
        if (remoteControlChar == null) {
            log("Remote control characteristic not found for ${getDeviceDisplayString(deviceAddress)} when sending command  ${command.name}")
            connection.isRcProbeErrorReceived = true
            connection.isRemoteControlEnabled = false
            updateStatusMap(_isRemoteControlEnabled, deviceAddress, false)
            return
        }

        log("Sending remote command ${command.name} to ${getDeviceDisplayString(connection)}: ${command.bytes.joinToString(" ") { "0x%02x".format(it) }}")
        writeCharacteristic(deviceAddress, gatt, remoteControlChar, command.bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
    }

    @SuppressLint("MissingPermission")
    /** Returns false if the write could not be started. */
    private fun writeCharacteristic(deviceAddress: String, gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, payload: ByteArray, writeType: Int): Boolean {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val status = gatt.writeCharacteristic(characteristic, payload, writeType)
                if (status != BluetoothStatusCodes.SUCCESS) {
                    log("Write to ${characteristic.uuid} for ${getDeviceDisplayString(deviceAddress)} failed with status $status")
                    return false
                }
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = payload
                @Suppress("DEPRECATION")
                characteristic.writeType = writeType
                @Suppress("DEPRECATION")
                if (!gatt.writeCharacteristic(characteristic)) {
                    log("Write to ${characteristic.uuid} for ${getDeviceDisplayString(deviceAddress)} failed")
                    return false
                }
            }
            return true
        } catch (e: Exception) {
            // On Android 13+ a dead Bluetooth process surfaces here as RuntimeException(DeadObjectException)
            diag("Write to ${characteristic.uuid} for ${getDeviceDisplayString(deviceAddress)} threw: $e")
            handleConnectionLost(deviceAddress, gatt)
            return false
        }
    }


    private fun initializeBluetoothAndLocation() {
        bluetoothManager = getSystemService(BLUETOOTH_SERVICE) as BluetoothManager
        bluetoothAdapter = bluetoothManager.adapter
        bluetoothAdapter.bluetoothLeScanner?.let {
            bleScanner = it
        } ?: log("BLE scanner unavailable - Bluetooth may be disabled")

        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        // Define the callback that will receive location updates
        locationCallback = object : LocationCallback() {
            override fun onLocationResult(locationResult: LocationResult) {
                for (location in locationResult.locations) {
                    log("Pre-fetched current location: Lat=${"%.2f".format(location.latitude)}, Lon=${"%.2f".format(location.longitude)}")
                    lastKnownLocation = location
                }
            }
        }
    }
    @SuppressLint("MissingPermission")
    private fun startBackgroundLocationFetching() {
        if (!hasRequiredPermissions()) {
            log("Cannot start location updates: Permissions not granted")
            return
        }
        if (isFetchingLocation) {
            log("Not starting background location fetching - it's already running")
            return
        }
        // Fetch last known location so we have something immediately and then start fetching more accurate updates
        if (lastKnownLocation == null) {
            fusedLocationClient.getLastLocation().addOnSuccessListener { location ->
                if (location != null) {
                    lastKnownLocation = location
                    log("Pre-fetched last location: Lat=${"%.2f".format(location.latitude)}, Lon=${"%.2f".format(location.longitude)}")
                } else {
                    log("No last known location available yet")
                }
            }
        }
        log("Starting background location fetching")
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, Constants.LOCATION_UPDATE_INTERVAL)
            .build()
        fusedLocationClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
        isFetchingLocation = true
    }

    private fun stopBackgroundLocationFetching() {
        val anyCameraConnected = cameraConnections.values.any { it.isConnected }
        if (anyCameraConnected) {
            log("stopBackgroundLocationFetching() called, but active connections remain. Continuing location updates.")
            return
        }

        if (!isFetchingLocation) {
            return
        }

        log("Stopping background location fetching (no active cameras)")
        fusedLocationClient.removeLocationUpdates(locationCallback)
        lastKnownLocation = null
        isFetchingLocation = false
    }

    // --- Utility Methods ---
    fun clearShutterError() {
        _shutterErrorMessage.value = null
    }

    @SuppressLint("MissingPermission")
    private fun loadSavedCameras() {
        val savedAddresses = AppSettingsManager.getSavedCameras(this)
        if (savedAddresses.isNotEmpty()) {
            savedAddresses.forEach { address ->
                if (address.isNotBlank()) {
                    try {
                        if (!::bluetoothAdapter.isInitialized) {
                            log("Bluetooth adapter not initialized yet, deferring camera loading")
                            return@forEach
                        }
                        val device = bluetoothAdapter.getRemoteDevice(address)
                        val connection = CameraConnection(device = device)

                        // Load saved camera settings
                        val cameraSettings = AppSettingsManager.getCameraSettings(this, address)
                        connection.disconnectTimestamp = cameraSettings.lastDisconnectTimestamp

                        cameraConnections[address] = connection
                        log("Loaded saved camera: ${getDeviceDisplayString(device)}")

                        // Log if within quick connect period
                        if (connection.disconnectTimestamp != null) {
                            val scanMode = determineScanMode(connection, cameraSettings)
                            if (scanMode == ScanSettings.SCAN_MODE_LOW_LATENCY) {
                                log("Camera $address is within Quick Connect period")
                            }
                        }
                    } catch (e: Exception) {
                        log("Failed to load saved camera $address: ${e.message}")
                    }
                }
            }

            // Add mock cameras for testing the UI
//            for (i in 55 until 55 ) {
//                val mockAddress = "00:11:22:33:44:$i"
//                val mockDevice = bluetoothAdapter.getRemoteDevice(mockAddress)
//                val mockConnection = CameraConnection(device = mockDevice)
//                cameraConnections[mockAddress] = mockConnection
//            }

            updateConnectionsList()
        }
    }
    private fun updateConnectionsList() {
        val newList = cameraConnections.values.map { conn ->
            CameraConnection(
                device = conn.device,
                gatt = conn.gatt,
                isConnected = conn.isConnected,
                isConnecting = conn.isConnecting,
                isBonded = conn.isBonded,
                bondAttempts = conn.bondAttempts,
                retries = conn.retries,
                quickConnectRunnable = conn.quickConnectRunnable,
                disconnectTimestamp = conn.disconnectTimestamp,
                locationUpdateRunnable = conn.locationUpdateRunnable
            )
        }
        _connectedCameras.value = newList
        updateProcessStateSummary()
        restoreForegroundNotification()
        log("Updated connections list: ${cameraConnections.size} cameras, connected: ${newList.count { it.isConnected }}, details: ${newList.map { "${it.device.address}: connected=${it.isConnected}, connecting=${it.isConnecting}" }}")
    }


    private fun updateProcessStateSummary() {
        val cameras = cameraConnections.values.toList()
        DiagnosticsLog.setProcessStateSummary(this, "fgs=$isForegroundServiceStarted cams=${cameras.size} connected=${cameras.count { it.isConnected }}")
    }

    private fun hasRequiredPermissions(): Boolean {
        val requiredPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.BLUETOOTH_ADMIN)
        }
        return requiredPermissions.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun isAdapterAndScannerReady(): Boolean {
        if (!::bluetoothAdapter.isInitialized || !bluetoothAdapter.isEnabled) {
            log("Bluetooth adapter not initialized or not enabled.")
            return false
        }
        if (!::bleScanner.isInitialized) {
            log("BLE scanner not initialized.")
            return false
        }
        return true
    }

    private fun stopLocationUpdates(connection: CameraConnection) {
        connection.locationUpdateRunnable?.let {
            log("Stopping location updates for ${getDeviceDisplayString(connection)}.")
            handler.removeCallbacks(it)
            connection.locationUpdateRunnable = null
        }
    }

    @SuppressLint("MissingPermission")
    private fun getDeviceDisplayString(device: BluetoothDevice): String {
        val name = AppSettingsManager.getCameraName(baseContext, device.address, device.name, false)
        if (!name.isEmpty()) {
            return "$name [${device.address}]"
        }
        return "[${device.address}]"
    }
    private fun getDeviceDisplayString(address: String): String {
        val connection = cameraConnections[address] ?: return "[$address]"
        val device = connection.device
        return getDeviceDisplayString(device)
    }
    private fun getDeviceDisplayString(connection: CameraConnection): String {
        return getDeviceDisplayString(connection.device)
    }


    @SuppressLint("MissingPermission")
    fun log(message: String) {
        Log.d(TAG, message)
        val currentLog = _log.value.toMutableList()
        currentLog.add(0, "[${SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault()).format(Date())}] $message")
        if (currentLog.size > 200) {
            currentLog.removeAt(currentLog.size - 1)
        }
        _log.value = currentLog
    }

    /** Logs to the activity log and also to the persistent diagnostics log. */
    private fun diag(message: String) {
        log(message)
        DiagnosticsLog.append(this, message)
    }

    fun clearLog() {
        _log.value = emptyList()
        log("Log cleared.")
    }

    fun getLogAsString(): String {
        return _log.value.joinToString("\n") +
                "\n\n--- Diagnostics ---\n" + DiagnosticsLog.read(this)
    }
}