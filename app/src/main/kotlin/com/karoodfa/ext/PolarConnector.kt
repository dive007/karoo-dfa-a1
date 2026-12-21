package com.karoodfa.ext

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.polar.sdk.api.PolarBleApi
import com.polar.sdk.api.PolarBleApiCallback
import com.polar.sdk.api.PolarBleApiDefaultImpl
import com.polar.sdk.api.model.PolarDeviceInfo
import com.polar.sdk.api.model.PolarHrData
import io.reactivex.rxjava3.disposables.CompositeDisposable
import io.reactivex.rxjava3.disposables.Disposable
import java.util.Locale
import java.util.UUID

class PolarConnector(
    context: Context,
    private val hrv: HRVProcessor,
) {
    private val appCtx = context.applicationContext

    private val api: PolarBleApi = PolarBleApiDefaultImpl.defaultImplementation(
        appCtx,
        setOf(
            PolarBleApi.PolarBleSdkFeature.FEATURE_HR,
            PolarBleApi.PolarBleSdkFeature.FEATURE_POLAR_ONLINE_STREAMING,
            PolarBleApi.PolarBleSdkFeature.FEATURE_DEVICE_INFO,
            PolarBleApi.PolarBleSdkFeature.FEATURE_BATTERY_INFO,
        )
    )

    private val disposables = CompositeDisposable()
    @Volatile private var scanDisposable: Disposable? = null
    @Volatile var connectedDeviceId: String? = null
    @Volatile var isConnected: Boolean = false
    @Volatile var isScanning: Boolean = false
        private set
    @Volatile var isConnecting: Boolean = false
        private set
    @Volatile private var targetDeviceId: String? = null
    @Volatile private var lastAttemptMs: Long = 0L
    @Volatile private var scanFailed: Boolean = false
    @Volatile var pairingPending: Boolean = false
    @Volatile var lastStatus: String = "Ready"
    @Volatile var h10Battery: Int = -1
    @Volatile var lastHr: Int = 0
    @Volatile private var streamActive: Boolean = false
    @Volatile private var lastPacketMs: Long = 0L
    @Volatile private var connectedSinceMs: Long = 0L
    @Volatile private var stallLogged8s: Boolean = false
    @Volatile private var stallLogged25s: Boolean = false
    @Volatile private var consecutiveNoRr: Int = 0
    @Volatile private var lastNoRrLogMs: Long = 0L
    @Volatile private var lastStreamRetryMs: Long = 0L

    var onHRUpdate: ((Int) -> Unit)? = null
    var onConnected: (() -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null
    var onBatteryUpdate: ((Int) -> Unit)? = null

    fun needsReconnect(): Boolean = !isConnected && !isScanning && !isConnecting && scanFailed

    private fun btStateName(st: Int): String = when (st) {
        BluetoothAdapter.STATE_OFF -> "OFF(10)"
        BluetoothAdapter.STATE_TURNING_ON -> "TURNING_ON(11)"
        BluetoothAdapter.STATE_ON -> "ON(12)"
        BluetoothAdapter.STATE_TURNING_OFF -> "TURNING_OFF(13)"
        else -> "UNKNOWN($st)"
    }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    DiagLogger.w("Polar", "BT_ADAPTER state=${btStateName(st)}")
                }
                BluetoothDevice.ACTION_ACL_CONNECTED,
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    val name = runCatching { dev?.name }.getOrNull().orEmpty()
                    val addr = dev?.address.orEmpty()
                    val isPolar = name.contains("Polar", ignoreCase = true) ||
                        name.contains("H10", ignoreCase = true) ||
                        name.contains("H9", ignoreCase = true) ||
                        (connectedDeviceId != null && name.contains(connectedDeviceId!!, ignoreCase = true))
                    if (isPolar || name.isEmpty()) {
                        val ev = if (intent.action == BluetoothDevice.ACTION_ACL_CONNECTED) "ACL_CONNECTED" else "ACL_DISCONNECTED"
                        val pktAgo = if (lastPacketMs > 0L) "${(System.currentTimeMillis() - lastPacketMs) / 1000L}s" else "n/a"
                        DiagLogger.w("Polar", "$ev name='$name' addr=$addr isConnected=$isConnected streamActive=$streamActive lastHr=$lastHr lastPktAgo=$pktAgo")
                    }
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    @Suppress("DEPRECATION")
                    val dev = intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
                    val name = runCatching { dev?.name }.getOrNull() ?: dev?.address ?: "Polar Sensor"
                    when (state) {
                        BluetoothDevice.BOND_BONDING -> {
                            pairingPending = true
                            lastStatus = "Pairing request for $name - swipe down & tap PAIR"
                            DiagLogger.i("Polar", "BOND_BONDING $name")
                        }
                        BluetoothDevice.BOND_BONDED -> {
                            pairingPending = false
                            lastStatus = "Paired with $name"
                            DiagLogger.i("Polar", "BOND_BONDED $name")
                        }
                        BluetoothDevice.BOND_NONE -> {
                            DiagLogger.w("Polar", "BOND_NONE $name (pairingPending=$pairingPending)")
                            if (pairingPending) {
                                pairingPending = false
                                lastStatus = "Pairing timeout for $name - please retry"
                            }
                        }
                    }
                }
            }
        }
    }

    init {
        DiagLogger.init(appCtx)
        DiagLogger.i("Polar", "=== PolarConnector INIT ===")
        runCatching {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(appCtx, btReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        }.onFailure {
            DiagLogger.e("Polar", "registerReceiver failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    fun connect(preferredDeviceId: String? = null) {
        val cleanId = preferredDeviceId?.trim()?.uppercase().orEmpty()
        targetDeviceId = cleanId.ifEmpty { null }

        if (!SettingsActivity.hasBlePermissions(appCtx)) {
            isScanning = false
            isConnecting = false
            scanFailed = true
            lastStatus = "Waiting for Bluetooth permission..."
            return
        }

        lastAttemptMs = System.currentTimeMillis()
        scanFailed = false
        DiagLogger.i("Polar", "connect() requested preferredDeviceId='$cleanId'")

        api.setApiCallback(object : PolarBleApiCallback() {
            override fun blePowerStateChanged(powered: Boolean) {
                DiagLogger.w("Polar", "blePowerStateChanged powered=$powered")
            }

            override fun deviceConnecting(polarDeviceInfo: PolarDeviceInfo) {
                isConnecting = true
                isScanning = false
                lastStatus = "Connecting to ${polarDeviceInfo.deviceId}..."
                DiagLogger.i("Polar", "deviceConnecting id=${polarDeviceInfo.deviceId} addr=${polarDeviceInfo.address} rssi=${polarDeviceInfo.rssi}")
            }

            override fun deviceConnected(polarDeviceInfo: PolarDeviceInfo) {
                connectedDeviceId = polarDeviceInfo.deviceId
                isConnected = true
                isConnecting = false
                isScanning = false
                scanFailed = false
                streamActive = false
                connectedSinceMs = System.currentTimeMillis()
                lastPacketMs = 0L
                stallLogged8s = false
                stallLogged25s = false
                consecutiveNoRr = 0
                lastStatus = "Connected to ${polarDeviceInfo.deviceId}"
                DiagLogger.i("Polar", "deviceConnected id=${polarDeviceInfo.deviceId} addr=${polarDeviceInfo.address} rssi=${polarDeviceInfo.rssi}")
                onConnected?.invoke()
            }

            override fun deviceDisconnected(polarDeviceInfo: PolarDeviceInfo) {
                val gapSec = if (lastPacketMs > 0L) (System.currentTimeMillis() - lastPacketMs) / 1000L else -1L
                isConnected = false
                isConnecting = false
                streamActive = false
                connectedSinceMs = 0L
                disposables.clear()
                lastStatus = "Disconnected (${polarDeviceInfo.deviceId})"
                DiagLogger.w(
                    "Polar",
                    "deviceDisconnected id=${polarDeviceInfo.deviceId} lastHr=$lastHr bat=$h10Battery% " +
                        "lastPktAgo=${gapSec}s art=${String.format(Locale.US, "%.1f", hrv.artifactPct)}% " +
                        "win=${hrv.windowFillSec}s beats=${hrv.validBeatCount}"
                )
                onDisconnected?.invoke()
            }

            override fun bleSdkFeatureReady(identifier: String, feature: PolarBleApi.PolarBleSdkFeature) {
                DiagLogger.i("Polar", "bleSdkFeatureReady id=$identifier feature=$feature")
                if (feature == PolarBleApi.PolarBleSdkFeature.FEATURE_HR) {
                    startHRStreaming(identifier)
                }
            }

            override fun hrNotificationReceived(identifier: String, data: PolarHrData.PolarHrSample) {
                if (streamActive) return
                onIncomingSample(data.hr, data.rrAvailable, data.rrsMs, "notify")
            }

            override fun disInformationReceived(identifier: String, uuid: UUID, value: String) {}

            override fun batteryLevelReceived(identifier: String, level: Int) {
                val changed = level != h10Battery
                h10Battery = level
                if (changed) {
                    val lvl = if (level in 1..20) "W" else "I"
                    DiagLogger.log(lvl, "Polar", "batteryLevelReceived id=$identifier level=$level%")
                    onBatteryUpdate?.invoke(level)
                }
            }
        })

        scanDisposable?.dispose()
        scanDisposable = null

        if (cleanId.isNotEmpty()) {
            isScanning = false
            isConnecting = true
            lastStatus = "Connecting directly to Polar $cleanId..."
            DiagLogger.i("Polar", "api.connectToDevice($cleanId)")
            runCatching { api.connectToDevice(cleanId) }
                .onFailure {
                    isConnecting = false
                    scanFailed = true
                    lastStatus = "Connection error: ${it.message}"
                    DiagLogger.e("Polar", "connectToDevice($cleanId) exception: ${it.javaClass.simpleName}: ${it.message}")
                }
        } else {
            isScanning = true
            isConnecting = false
            connectedDeviceId = null
            lastStatus = "Scanning for Polar H10/H9..."
            DiagLogger.i("Polar", "api.searchForDevice() started")
            scanDisposable = api.searchForDevice().subscribe(
                { info ->
                    val isSupportedPolar = info.name.contains("H10", ignoreCase = true) || info.name.contains("H9", ignoreCase = true)
                    if (isSupportedPolar && connectedDeviceId == null) {
                        connectedDeviceId = info.deviceId
                        isScanning = false
                        isConnecting = true
                        scanDisposable?.dispose()
                        scanDisposable = null
                        lastStatus = "Found: ${info.deviceId} - connecting..."
                        DiagLogger.i("Polar", "searchForDevice found Polar id=${info.deviceId} rssi=${info.rssi} (scan stopped)")
                        runCatching { api.connectToDevice(info.deviceId) }
                            .onFailure { e ->
                                isConnecting = false
                                scanFailed = true
                                lastStatus = "Connection error: ${e.message}"
                                DiagLogger.e("Polar", "connectToDevice(${info.deviceId}) error: ${e.javaClass.simpleName}: ${e.message}")
                            }
                    }
                },
                { e ->
                    isScanning = false
                    isConnecting = false
                    scanFailed = true
                    lastStatus = "Scan error: ${e.message}"
                    DiagLogger.e("Polar", "searchForDevice error: ${e.javaClass.simpleName}: ${e.message}")
                },
                {
                    if (!isConnected && !isConnecting) {
                        isScanning = false
                        scanFailed = true
                        lastStatus = "No Polar H10/H9 found yet - retrying..."
                    }
                }
            )
            scanDisposable?.let { disposables.add(it) }
        }
    }

    private fun onIncomingSample(hr: Int, rrAvail: Boolean, rrsMs: List<Int>, source: String) {
        val now = System.currentTimeMillis()
        val prev = lastPacketMs
        if (prev > 0L && (now - prev) >= 5_000L) {
            val gapS = String.format(Locale.US, "%.1f", (now - prev) / 1000.0)
            DiagLogger.w("Polar", "HR_DATA_GAP ${gapS}s via $source (resumed hr=$hr rrAvail=$rrAvail rrCount=${rrsMs.size})")
        }
        lastPacketMs = now
        stallLogged8s = false
        stallLogged25s = false

        if (hr > 0 && !rrAvail) {
            consecutiveNoRr++
            if (consecutiveNoRr >= 10 && (now - lastNoRrLogMs) >= 60_000L) {
                lastNoRrLogMs = now
                DiagLogger.w("Polar", "NO_RR_DATA: $consecutiveNoRr HR packets without RR intervals (hr=$hr src=$source - second BLE client or dry strap contact?)")
            }
        } else if (rrAvail) {
            if (consecutiveNoRr >= 10) {
                DiagLogger.i("Polar", "RR_DATA_RESUMED after $consecutiveNoRr packets without RR (rrCount=${rrsMs.size})")
            }
            consecutiveNoRr = 0
        }

        lastHr = hr
        onHRUpdate?.invoke(hr)
        if (rrAvail) {
            for (rr in rrsMs) {
                hrv.addRR(rr)
            }
        }
    }

    fun checkWatchdog() {
        val now = System.currentTimeMillis()
        val devId = connectedDeviceId
        if (!isConnected) {
            if (scanFailed && !isScanning && !isConnecting && (now - lastAttemptMs) >= 10_000L) {
                if (SettingsActivity.hasBlePermissions(appCtx)) {
                    DiagLogger.i("Polar", "Watchdog: auto-retrying BLE scan/connect")
                    connect(targetDeviceId)
                }
            }
            return
        }

        val lastPkt = lastPacketMs
        if (lastPkt > 0L) {
            val silenceMs = now - lastPkt
            if (silenceMs >= 8_000L && !stallLogged8s) {
                stallLogged8s = true
                DiagLogger.w(
                    "Polar",
                    "STREAM_STALL ${(silenceMs / 1000L)}s: Kein HR/RR-Paket trotz isConnected=true streamActive=$streamActive lastHr=$lastHr bat=$h10Battery%"
                )
            }
            if (silenceMs >= 25_000L && !stallLogged25s) {
                stallLogged25s = true
                DiagLogger.e("Polar", "STREAM_STALL ${(silenceMs / 1000L)}s: GATT-Stream haengt -> Auto-Restart startHRStreaming($devId)")
                if (!devId.isNullOrEmpty()) {
                    lastStreamRetryMs = now
                    runCatching { startHRStreaming(devId) }
                }
            }
        } else if (!streamActive && connectedSinceMs > 0L && (now - connectedSinceMs) >= 12_000L && (now - lastStreamRetryMs) >= 20_000L) {
            lastStreamRetryMs = now
            DiagLogger.w("Polar", "STREAM_INACTIVE: 12s verbunden ohne aktiven HR-Stream -> Retry startHRStreaming($devId)")
            if (!devId.isNullOrEmpty()) {
                runCatching { startHRStreaming(devId) }
            }
        }
    }

    private fun startHRStreaming(deviceId: String) {
        disposables.clear()
        DiagLogger.i("Polar", "startHRStreaming($deviceId)")
        val d = api.startHrStreaming(deviceId).subscribe(
            { hrData ->
                val first = !streamActive
                streamActive = true
                for (sample in hrData.samples) {
                    if (first) {
                        DiagLogger.i("Polar", "HR_STREAM_FIRST hr=${sample.hr} rrAvail=${sample.rrAvailable} rrCount=${sample.rrsMs.size}")
                    }
                    onIncomingSample(sample.hr, sample.rrAvailable, sample.rrsMs, "stream")
                }
            },
            { e ->
                streamActive = false
                lastStatus = "HR stream error: ${e.message}"
                DiagLogger.e("Polar", "startHrStreaming error: ${e.javaClass.simpleName}: ${e.message} cause=${e.cause}")
            }
        )
        disposables.add(d)
    }

    fun disconnect() {
        DiagLogger.i("Polar", "disconnect() called (connectedDeviceId=$connectedDeviceId isConnected=$isConnected lastHr=$lastHr)")
        scanDisposable?.dispose()
        scanDisposable = null
        isScanning = false
        isConnecting = false
        scanFailed = false
        disposables.clear()
        runCatching { appCtx.unregisterReceiver(btReceiver) }
        connectedDeviceId?.let { runCatching { api.disconnectFromDevice(it) } }
        isConnected = false
        streamActive = false
        runCatching { api.shutDown() }
    }
}