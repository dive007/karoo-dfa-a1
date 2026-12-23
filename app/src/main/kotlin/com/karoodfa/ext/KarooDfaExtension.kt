package com.karoodfa.ext

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.widget.RemoteViews
import io.hammerhead.karooext.KarooSystemService
import io.hammerhead.karooext.extension.DataTypeImpl
import io.hammerhead.karooext.extension.KarooExtension
import io.hammerhead.karooext.internal.Emitter
import io.hammerhead.karooext.internal.ViewEmitter
import io.hammerhead.karooext.models.*
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.roundToInt

private val FIELD_TYPEFACE: Typeface by lazy {
    Typeface.create("sans-serif-condensed", Typeface.BOLD)
}

internal fun resolveSlotPixels(context: Context, config: ViewConfig): Pair<Int, Int> {
    val dm = context.resources.displayMetrics
    val screenW = dm.widthPixels.takeIf { it > 100 } ?: 480
    val screenH = dm.heightPixels.takeIf { it > 100 } ?: 800
    val colSpan = config.gridSize.first.coerceIn(10, 60)
    val rowSpan = config.gridSize.second.coerceIn(8, 60)

    val estFullW = (screenW * (colSpan / 60f)).roundToInt()
    val estFullH = ((screenH * 0.86f) * (rowSpan / 60f)).roundToInt()

    var rawW = config.viewSize.first.takeIf { it > 30 } ?: estFullW
    var rawH = config.viewSize.second.takeIf { it > 25 } ?: estFullH

    if (rawW < (estFullW * 0.72f).roundToInt()) {
        rawW = (rawW * dm.density).roundToInt()
        rawH = (rawH * dm.density).roundToInt()
    }

    val headerPx = (18f * dm.density).roundToInt().coerceIn(26, 42)
    val slotW = rawW.coerceIn(80, 480)
    val slotH = if ((rawH.toFloat() / rowSpan.toFloat()) > 10.2f) {
        (rawH - headerPx).coerceAtLeast((rawH * 0.73f).roundToInt())
    } else {
        rawH
    }.coerceIn(48, 520)

    return Pair(slotW, slotH)
}

internal fun buildFieldRemoteViews(
    context: Context,
    config: ViewConfig,
    text: String,
    heightFill: Float,
    logTag: String? = null,
): RemoteViews {
    val (slotW, slotH) = resolveSlotPixels(context, config)
    val bmp = Bitmap.createBitmap(slotW, slotH, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)

    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        color = Color.WHITE
        typeface = FIELD_TYPEFACE
        textScaleX = 0.82f
    }

    val capRect = Rect()
    paint.textSize = 100f
    paint.getTextBounds("0", 0, 1, capRect)
    val capAt100 = capRect.height().coerceAtLeast(1)
    val targetCapPx = (slotH * heightFill).coerceAtLeast(28f)
    paint.textSize = 100f * (targetCapPx / capAt100.toFloat())

    val textRect = Rect()
    paint.getTextBounds(text, 0, text.length, textRect)
    val maxTextW = slotW * 0.90f
    if (textRect.width() > maxTextW && textRect.width() > 0) {
        paint.textSize *= (maxTextW / textRect.width().toFloat())
        paint.getTextBounds(text, 0, text.length, textRect)
    }
    paint.getTextBounds("0", 0, 1, capRect)

    val padX = slotW * 0.05f
    val drawX = when (config.alignment) {
        ViewConfig.Alignment.LEFT -> padX - textRect.left
        ViewConfig.Alignment.CENTER -> (slotW - textRect.width()) * 0.5f - textRect.left
        ViewConfig.Alignment.RIGHT -> slotW - padX - textRect.width() - textRect.left
    }
    val drawY = (slotH - capRect.height()) * 0.46f - capRect.top

    canvas.drawText(text, drawX, drawY, paint)

    if (logTag != null) {
        DiagLogger.i(
            "UI",
            "canvas[$logTag] grid=${config.gridSize} view=${config.viewSize} baseSp=${config.textSize} -> slot=${slotW}x${slotH} capPx=${capRect.height()}"
        )
    }

    val rv = RemoteViews(context.packageName, R.layout.karoo_field_bmp)
    rv.setImageViewBitmap(R.id.field_bmp_img, bmp)
    return rv
}

class KarooDfaExtension : KarooExtension("karoo_dfa", BuildConfig.VERSION_NAME) {

    companion object {
        private const val POLAR_HR_DEVICE_UID = "karoo-dfa-polar"
        private const val FIT_UINT32: Short = 134
        private const val FIT_FLOAT32: Short = 136
        internal fun packRrPairU32(rr1Ms: Int, rr2Ms: Int = 0): Long {
            val lo = (rr1Ms.coerceIn(0, 65_534).toLong()) and 0xFFFFL
            val hi = (rr2Ms.coerceIn(0, 65_534).toLong()) and 0xFFFFL
            return lo or (hi shl 16)
        }
        var instance: KarooDfaExtension? = null
    }

    lateinit var karooSystem: KarooSystemService
    val hrv = HRVProcessor()
    var polar: PolarConnector? = null
    @Volatile private var sensorEmitter: Emitter<DeviceEvent>? = null

    @Volatile var currentRideState: RideState = RideState.Idle
    @Volatile var fitActive: Boolean = false
    @Volatile var fitRecordsWritten: Int = 0

    private val consumerIds = mutableListOf<String>()
    internal val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var isForeground = false
    private val notifChannelId = "karoo_dfa_capture"
    private val notifId = 4815

    private val fitDfaField = DeveloperField(0.toShort(), FIT_FLOAT32, "dfa_a1", "a1")
    private val fitRespField = DeveloperField(1.toShort(), FIT_FLOAT32, "respiration_rate", "brpm")
    private val fitArtifactField = DeveloperField(2.toShort(), FIT_FLOAT32, "hrv_artifacts", "%")
    private val fitRmssdField = DeveloperField(3.toShort(), FIT_FLOAT32, "hrv_rmssd", "ms")

    private val fitSessionDfaField = DeveloperField(4.toShort(), FIT_FLOAT32, "avg_dfa_a1", "a1")
    private val fitSessionRespField = DeveloperField(5.toShort(), FIT_FLOAT32, "avg_respiration_rate", "brpm")
    private val fitSessionArtifactField = DeveloperField(6.toShort(), FIT_FLOAT32, "avg_hrv_artifacts", "%")
    private val fitSessionRmssdField = DeveloperField(7.toShort(), FIT_FLOAT32, "avg_hrv_rmssd", "ms")

    private val fitRrPack0Field = DeveloperField(8.toShort(), FIT_UINT32, "rr_pack_0", "ms_packed")
    private val fitRrPack1Field = DeveloperField(9.toShort(), FIT_UINT32, "rr_pack_1", "ms_packed")

    override val types by lazy {
        listOf(
            DfaAlpha1DataType(this),
            RespirationDataType(this),
            HrvSummaryDataType(this),
        )
    }

    private fun mapBatteryStatus(pct: Int): BatteryStatus = when {
        pct < 0 -> BatteryStatus.GOOD
        pct >= 50 -> BatteryStatus.GOOD
        pct >= 25 -> BatteryStatus.OK
        pct >= 10 -> BatteryStatus.LOW
        else -> BatteryStatus.CRITICAL
    }

    private fun wirePolarCallbacks(p: PolarConnector) {
        p.onHRUpdate = { hr ->
            sensorEmitter?.onNext(
                OnDataPoint(
                    DataPoint(
                        DataType.Source.HEART_RATE,
                        mapOf(DataType.Field.HEART_RATE to hr.toDouble()),
                        POLAR_HR_DEVICE_UID,
                    )
                )
            )
        }
        p.onConnected = {
            sensorEmitter?.let { em ->
                em.onNext(OnConnectionStatus(ConnectionStatus.CONNECTED))
                em.onNext(OnBatteryStatus(mapBatteryStatus(p.h10Battery)))
                em.onNext(OnManufacturerInfo(ManufacturerInfo("Polar", "H10/H9", "Karoo DFA a1")))
            }
        }
        p.onDisconnected = {
            sensorEmitter?.onNext(OnConnectionStatus(ConnectionStatus.DISCONNECTED))
        }
        p.onBatteryUpdate = { level ->
            sensorEmitter?.onNext(OnBatteryStatus(mapBatteryStatus(level)))
        }
    }

    @Synchronized
    fun ensurePolarConnected(forceReconnect: Boolean = false) {
        if (!SettingsActivity.hasBlePermissions(this)) {
            if (polar != null) {
                runCatching { polar?.disconnect() }
                polar = null
            }
            return
        }
        val prefs = getSharedPreferences(SettingsActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val savedId = prefs.getString(SettingsActivity.KEY_POLAR_ID, SettingsActivity.DEFAULT_POLAR_ID)
            ?: SettingsActivity.DEFAULT_POLAR_ID
        if (forceReconnect && polar != null) {
            DiagLogger.i("EXT", "ensurePolarConnected(forceReconnect=true) id='$savedId'")
            runCatching { polar?.disconnect() }
            polar = null
        }
        if (polar == null) {
            val newPolar = PolarConnector(this, hrv)
            wirePolarCallbacks(newPolar)
            polar = newPolar
            newPolar.connect(savedId.ifBlank { null })
        } else if (polar?.needsReconnect() == true) {
            DiagLogger.i("EXT", "ensurePolarConnected: retrying failed PolarConnector id='$savedId'")
            polar?.connect(savedId.ifBlank { null })
        }
    }

    override fun startScan(emitter: Emitter<Device>) {
        DiagLogger.i("EXT", "startScan requested by Karoo")
        val job = serviceScope.launch {
            delay(500)
            emitter.onNext(
                Device(
                    extension,
                    POLAR_HR_DEVICE_UID,
                    listOf(DataType.Source.HEART_RATE),
                    "Polar H10/H9 (DFA a1)",
                )
            )
        }
        emitter.setCancellable { job.cancel() }
    }

    override fun connectDevice(uid: String, emitter: Emitter<DeviceEvent>) {
        if (uid != POLAR_HR_DEVICE_UID) return
        DiagLogger.i("EXT", "KAROO_SENSOR connectDevice($uid) bound (polarConnected=${polar?.isConnected})")
        sensorEmitter = emitter
        emitter.onNext(OnConnectionStatus(ConnectionStatus.SEARCHING))
        ensurePolarConnected()

        val p = polar
        if (p != null) {
            wirePolarCallbacks(p)
            if (p.isConnected) {
                emitter.onNext(OnConnectionStatus(ConnectionStatus.CONNECTED))
                emitter.onNext(OnBatteryStatus(mapBatteryStatus(p.h10Battery)))
                emitter.onNext(OnManufacturerInfo(ManufacturerInfo("Polar", "H10/H9", "Karoo DFA a1")))
            }
        }

        emitter.setCancellable {
            DiagLogger.w("EXT", "KAROO_SENSOR connectDevice($uid) unbound by Karoo")
            if (sensorEmitter === emitter) {
                sensorEmitter = null
            }
        }
    }

    override fun startFit(emitter: Emitter<FitEffect>) {
        DiagLogger.i("FIT", "FIT_START attached (rideState=$currentRideState)")
        ensurePolarConnected()
        fitActive = true

        var localRideState: RideState = currentRideState
        val rideConsumerId = karooSystem.addConsumer<RideState> { st ->
            localRideState = st
            currentRideState = st
        }

        val job = serviceScope.launch {
            var dfaSum = 0.0; var dfaCnt = 0
            var dfaAllSum = 0.0; var dfaAllCnt = 0
            var respSum = 0.0; var respCnt = 0
            var respAllSum = 0.0; var respAllCnt = 0
            var artSum = 0.0; var artCnt = 0
            var rmssdSum = 0.0; var rmssdCnt = 0
            var ticksSinceSessionCommit = 0
            var recActiveTicks = 0
            var fitSkipStreakSec = 0
            var fitGapLogged = false
            var wasIdle = true
            var pausedSummarySent = false

            fun buildSessionFields(): List<FieldValue> {
                val out = ArrayList<FieldValue>(4)
                val effDfaAvg = if (dfaCnt > 0) (dfaSum / dfaCnt) else if (dfaAllCnt > 0) (dfaAllSum / dfaAllCnt) else Double.NaN
                val effRespAvg = if (respCnt > 0) (respSum / respCnt) else if (respAllCnt > 0) (respAllSum / respAllCnt) else Double.NaN
                if (!effDfaAvg.isNaN()) out.add(FieldValue(fitSessionDfaField, (effDfaAvg * 1000.0).roundToInt() / 1000.0))
                if (!effRespAvg.isNaN()) out.add(FieldValue(fitSessionRespField, (effRespAvg * 10.0).roundToInt() / 10.0))
                if (artCnt > 0) out.add(FieldValue(fitSessionArtifactField, ((artSum / artCnt) * 10.0).roundToInt() / 10.0))
                if (rmssdCnt > 0) out.add(FieldValue(fitSessionRmssdField, ((rmssdSum / rmssdCnt) * 10.0).roundToInt() / 10.0))
                return out
            }

            while (isActive) {
                when (localRideState) {
                    is RideState.Idle -> {
                        hrv.clearPendingFitRrs()
                        if (!wasIdle) {
                            val finalSummary = buildSessionFields()
                            if (finalSummary.isNotEmpty()) {
                                runCatching { emitter.onNext(WriteToSessionMesg(finalSummary)) }
                                    .onFailure { DiagLogger.e("FIT", "Final WriteToSessionMesg error: ${it.message}") }
                            }
                            DiagLogger.i("FIT", "Ride ended -> Idle (fitRecordsWritten=$fitRecordsWritten dfaSamples=$dfaCnt)")
                            dfaSum = 0.0; dfaCnt = 0
                            dfaAllSum = 0.0; dfaAllCnt = 0
                            respSum = 0.0; respCnt = 0
                            respAllSum = 0.0; respAllCnt = 0
                            artSum = 0.0; artCnt = 0
                            rmssdSum = 0.0; rmssdCnt = 0
                            recActiveTicks = 0
                            fitSkipStreakSec = 0
                            fitGapLogged = false
                            fitRecordsWritten = 0
                            wasIdle = true
                            pausedSummarySent = false
                        }
                    }
                    is RideState.Paused -> {
                        hrv.clearPendingFitRrs()
                        if (!pausedSummarySent) {
                            val summary = buildSessionFields()
                            if (summary.isNotEmpty()) {
                                runCatching { emitter.onNext(WriteToSessionMesg(summary)) }
                            }
                            pausedSummarySent = true
                        }
                    }
                    is RideState.Recording -> {
                        wasIdle = false
                        pausedSummarySent = false
                        recActiveTicks++
                        val connected = polar?.isConnected == true
                        val fresh = hrv.hasRecentBeats(15_000L)
                        var wroteThisTick = false

                        if (connected && fresh) {
                            val recFields = ArrayList<FieldValue>(6)
                            val a1 = hrv.dfaAlpha1
                            val rf = hrv.respirationRate
                            val art = hrv.artifactPct
                            val rm = hrv.rmssd
                            val beats = hrv.validBeatCount

                            val rawBatch = hrv.drainPendingFitRrs(4)
                            if (rawBatch.isNotEmpty()) {
                                val r0 = rawBatch[0]
                                val r1 = if (rawBatch.size >= 2) rawBatch[1] else 0
                                val p0 = packRrPairU32(r0, r1)
                                if (p0 > 0L) {
                                    recFields.add(FieldValue(fitRrPack0Field, p0.toDouble()))
                                }
                                if (rawBatch.size >= 3) {
                                    val r2 = rawBatch[2]
                                    val r3 = if (rawBatch.size >= 4) rawBatch[3] else 0
                                    val p1 = packRrPairU32(r2, r3)
                                    if (p1 > 0L) {
                                        recFields.add(FieldValue(fitRrPack1Field, p1.toDouble()))
                                    }
                                }
                            }

                            if (!a1.isNaN() && a1 in 0.10..2.50 && art <= 15.0) {
                                recFields.add(FieldValue(fitDfaField, (a1 * 1000.0).roundToInt() / 1000.0))
                                dfaAllSum += a1; dfaAllCnt++
                                if (art <= 5.0) {
                                    dfaSum += a1; dfaCnt++
                                }
                            }
                            if (!rf.isNaN() && rf in 9.0..70.0 && art <= 15.0) {
                                recFields.add(FieldValue(fitRespField, (rf * 10.0).roundToInt() / 10.0))
                                respAllSum += rf; respAllCnt++
                                if (art <= 5.0) {
                                    respSum += rf; respCnt++
                                }
                            }
                            if (beats >= 10 && art in 0.0..100.0) {
                                recFields.add(FieldValue(fitArtifactField, (art * 10.0).roundToInt() / 10.0))
                                artSum += art; artCnt++
                            }
                            if (beats >= 10 && rm > 0.0 && rm < 350.0) {
                                recFields.add(FieldValue(fitRmssdField, (rm * 10.0).roundToInt() / 10.0))
                                rmssdSum += rm; rmssdCnt++
                            }

                            if (recFields.isNotEmpty()) {
                                runCatching {
                                    emitter.onNext(WriteToRecordMesg(recFields))
                                    fitRecordsWritten++
                                    wroteThisTick = true
                                }.onFailure {
                                    DiagLogger.e("FIT", "WriteToRecordMesg error: ${it.message}")
                                }
                            }

                            ticksSinceSessionCommit++
                            if (ticksSinceSessionCommit >= 15) {
                                ticksSinceSessionCommit = 0
                                val summary = buildSessionFields()
                                if (summary.isNotEmpty()) {
                                    runCatching { emitter.onNext(WriteToSessionMesg(summary)) }
                                }
                            }
                        }

                        if (wroteThisTick) {
                            if (fitGapLogged) {
                                DiagLogger.i("FIT", "FIT_RECORD_RESUMED after ${fitSkipStreakSec}s gap (written=$fitRecordsWritten)")
                            }
                            fitSkipStreakSec = 0
                            fitGapLogged = false
                        } else if (recActiveTicks > 70) {
                            fitSkipStreakSec++
                            if (fitSkipStreakSec == 10 && !fitGapLogged) {
                                fitGapLogged = true
                                DiagLogger.w(
                                    "FIT",
                                    "FIT_RECORD_GAP: No FIT values written for 10s (connected=$connected fresh=$fresh beats=${hrv.validBeatCount} a1=${hrv.dfaAlpha1})"
                                )
                            }
                        }
                    }
                }
                delay(1000L)
            }
        }

        emitter.setCancellable {
            DiagLogger.i("FIT", "FIT_STOP detached (recordsWritten=$fitRecordsWritten)")
            fitActive = false
            job.cancel()
            runCatching { karooSystem.removeConsumer(rideConsumerId) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagLogger.init(this)
        DiagLogger.i("EXT", "=== EXT_CREATE v=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) sdk=${Build.VERSION.SDK_INT} model=${Build.MODEL} ===")
        instance = this
        karooSystem = KarooSystemService(this)
        karooSystem.connect { connected ->
            if (connected) {
                DiagLogger.i("EXT", "KAROO_SYS connected=true")
                if (consumerIds.isEmpty()) {
                    val id = karooSystem.addConsumer<RideState> { event ->
                        if (event != currentRideState) {
                            DiagLogger.i("EXT", "RIDE_STATE -> $event")
                        }
                        currentRideState = event
                        when (event) {
                            is RideState.Recording -> {
                                enterForeground()
                                ensurePolarConnected()
                            }
                            is RideState.Idle -> exitForeground()
                            else -> {}
                        }
                    }
                    consumerIds.add(id)
                }
            } else {
                DiagLogger.w("EXT", "KAROO_SYS connected=false (IPC disconnected)")
                consumerIds.forEach { runCatching { karooSystem.removeConsumer(it) } }
                consumerIds.clear()
            }
        }

        if (SettingsActivity.hasBlePermissions(this)) {
            ensurePolarConnected()
        }

        serviceScope.launch {
            while (isActive) {
                runCatching {
                    if (polar == null && SettingsActivity.hasBlePermissions(this@KarooDfaExtension)) {
                        ensurePolarConnected()
                    } else {
                        polar?.checkWatchdog()
                    }
                }
                delay(2000L)
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW && level != ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            DiagLogger.w("EXT", "ON_TRIM_MEMORY level=$level isForeground=$isForeground fitActive=$fitActive")
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        DiagLogger.e("EXT", "ON_LOW_MEMORY! isForeground=$isForeground fitActive=$fitActive")
    }

    private fun enterForeground() {
        if (isForeground) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(notifChannelId) == null) {
                    nm.createNotificationChannel(
                        NotificationChannel(notifChannelId, "Karoo DFA a1", NotificationManager.IMPORTANCE_LOW)
                    )
                }
            }
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                Notification.Builder(this, notifChannelId) else @Suppress("DEPRECATION") Notification.Builder(this)
            val n = builder
                .setContentTitle("Karoo DFA a1")
                .setContentText("Polar H10/H9 HRV/DFA + FIT active")
                .setSmallIcon(R.drawable.ic_karoo_dfa)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(notifId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(notifId, n)
            }
            isForeground = true
            DiagLogger.i("EXT", "Foreground service active")
        } catch (e: Exception) {
            DiagLogger.e("EXT", "Foreground start failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun exitForeground() {
        if (!isForeground) return
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        isForeground = false
        DiagLogger.i("EXT", "Foreground service stopped (Idle)")
    }

    override fun onDestroy() {
        DiagLogger.w("EXT", "EXT_DESTROY called (isForeground=$isForeground fitActive=$fitActive recordsWritten=$fitRecordsWritten)")
        serviceScope.cancel()
        polar?.disconnect()
        consumerIds.forEach { runCatching { karooSystem.removeConsumer(it) } }
        consumerIds.clear()
        runCatching { karooSystem.disconnect() }
        instance = null
        super.onDestroy()
    }
}

class DfaAlpha1DataType(private val ext: KarooDfaExtension) : DataTypeImpl(ext.extension, "dfa_a1") {
    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        emitter.onNext(UpdateGraphicConfig(showHeader = true))
        val job = ext.serviceScope.launch {
            ext.ensurePolarConnected()
            var loggedOnce = false
            var lastText = ""
            while (isActive) {
                val hrv = ext.hrv
                val connected = ext.polar?.isConnected == true
                val stale = hrv.lastBeatMs > 0L && !hrv.hasRecentBeats(15_000L)
                val warmup = hrv.dfaWarmupRemainingSec()
                val text = when {
                    !connected || stale -> "--"
                    hrv.dfaAlpha1.isNaN() -> if (warmup > 0) "${warmup}s" else "--"
                    hrv.dfaLowQuality || hrv.artifactPct > 5.0 -> String.format(Locale.US, "%.2f!", hrv.dfaAlpha1)
                    else -> String.format(Locale.US, "%.2f", hrv.dfaAlpha1)
                }
                if (text != lastText) {
                    lastText = text
                    val tag = if (!loggedOnce) { loggedOnce = true; typeId } else null
                    emitter.updateView(buildFieldRemoteViews(context, config, text, 0.84f, tag))
                }
                delay(1000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }

    override fun startStream(emitter: Emitter<StreamState>) {
        val job = ext.serviceScope.launch {
            while (isActive) {
                val connected = ext.polar?.isConnected == true
                val fresh = ext.hrv.hasRecentBeats(15_000L)
                val v = ext.hrv.dfaAlpha1
                if (connected && fresh && !v.isNaN()) {
                    emitter.onNext(StreamState.Streaming(DataPoint(dataTypeId = dataTypeId, values = mapOf(DataType.Field.SINGLE to v))))
                } else {
                    emitter.onNext(StreamState.Idle)
                }
                delay(2000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }
}

class RespirationDataType(private val ext: KarooDfaExtension) : DataTypeImpl(ext.extension, "respiration_rate") {
    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        emitter.onNext(UpdateGraphicConfig(showHeader = true))
        val job = ext.serviceScope.launch {
            ext.ensurePolarConnected()
            var loggedOnce = false
            var lastText = ""
            while (isActive) {
                val hrv = ext.hrv
                val connected = ext.polar?.isConnected == true
                val stale = hrv.lastBeatMs > 0L && !hrv.hasRecentBeats(15_000L)
                val rf = hrv.respirationRate
                val warmup = hrv.respWarmupRemainingSec()
                val text = when {
                    !connected || stale -> "--"
                    rf.isNaN() -> if (warmup > 0) "${warmup}s" else "--"
                    hrv.respirationLowQuality || hrv.artifactPct > 5.0 -> String.format(Locale.US, "%.0f!", rf)
                    else -> String.format(Locale.US, "%.0f", rf)
                }
                if (text != lastText) {
                    lastText = text
                    val tag = if (!loggedOnce) { loggedOnce = true; typeId } else null
                    emitter.updateView(buildFieldRemoteViews(context, config, text, 0.84f, tag))
                }
                delay(1000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }

    override fun startStream(emitter: Emitter<StreamState>) {
        val job = ext.serviceScope.launch {
            while (isActive) {
                val connected = ext.polar?.isConnected == true
                val fresh = ext.hrv.hasRecentBeats(15_000L)
                val rf = ext.hrv.respirationRate
                if (connected && fresh && !rf.isNaN()) {
                    emitter.onNext(StreamState.Streaming(DataPoint(dataTypeId = dataTypeId, values = mapOf(DataType.Field.SINGLE to rf))))
                } else {
                    emitter.onNext(StreamState.Idle)
                }
                delay(2000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }
}

class HrvSummaryDataType(private val ext: KarooDfaExtension) : DataTypeImpl(ext.extension, "hrv_summary") {
    override fun startView(context: Context, config: ViewConfig, emitter: ViewEmitter) {
        emitter.onNext(UpdateGraphicConfig(showHeader = true))
        val job = ext.serviceScope.launch {
            ext.ensurePolarConnected()
            var loggedOnce = false
            var lastText = ""
            while (isActive) {
                val hrv = ext.hrv
                val connected = ext.polar?.isConnected == true
                val stale = hrv.lastBeatMs > 0L && !hrv.hasRecentBeats(15_000L)
                val warmup = hrv.dfaWarmupRemainingSec()
                val text = when {
                    !connected || stale -> "Polar --"
                    hrv.dfaAlpha1.isNaN() -> if (warmup > 0) "${warmup}s (${hrv.validBeatCount})" else String.format(Locale.US, "-- | %.0f%%", hrv.artifactPct)
                    hrv.dfaLowQuality || hrv.artifactPct > 5.0 -> String.format(Locale.US, "%.2f! | %.0f%%", hrv.dfaAlpha1, hrv.artifactPct)
                    else -> String.format(Locale.US, "%.2f | %.0f%%", hrv.dfaAlpha1, hrv.artifactPct)
                }
                if (text != lastText) {
                    lastText = text
                    val tag = if (!loggedOnce) { loggedOnce = true; typeId } else null
                    emitter.updateView(buildFieldRemoteViews(context, config, text, 0.72f, tag))
                }
                delay(1000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }

    override fun startStream(emitter: Emitter<StreamState>) {
        val job = ext.serviceScope.launch {
            while (isActive) {
                val connected = ext.polar?.isConnected == true
                val fresh = ext.hrv.hasRecentBeats(15_000L)
                val a1 = ext.hrv.dfaAlpha1
                if (connected && fresh && !a1.isNaN()) {
                    emitter.onNext(StreamState.Streaming(DataPoint(dataTypeId = dataTypeId, values = mapOf(DataType.Field.SINGLE to a1))))
                } else {
                    emitter.onNext(StreamState.Idle)
                }
                delay(2000)
            }
        }
        emitter.setCancellable { job.cancel() }
    }
}