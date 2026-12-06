package dev.joely.bmsmon.data

import android.content.Context
import android.util.Log
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.joely.bmsmon.wifi.WifiRoles
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.joely.bmsmon.model.Band
import dev.joely.bmsmon.model.Battery
import dev.joely.bmsmon.model.BatteryState
import dev.joely.bmsmon.model.DEFAULT_DIM_LEVEL
import dev.joely.bmsmon.model.DEFAULT_SEIZE_SOC
import dev.joely.bmsmon.model.Group
import dev.joely.bmsmon.model.RangeParams
import dev.joely.bmsmon.model.EstSource
import dev.joely.bmsmon.model.Roster
import dev.joely.bmsmon.model.DrainModel
import dev.joely.bmsmon.model.PersistedEst
import dev.joely.bmsmon.model.SocCorrection
import dev.joely.bmsmon.model.StageTarget
import dev.joely.bmsmon.model.Telemetry
import dev.joely.bmsmon.model.TempThresholds
import dev.joely.bmsmon.model.normalizeSeizeSoc
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import dev.joely.bmsmon.model.PhoneAlertLocal
import dev.joely.bmsmon.model.PhoneAlertSent
import dev.joely.bmsmon.model.PhoneAlertSync
import dev.joely.bmsmon.model.reconcilePhoneAlert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import org.json.JSONArray
import org.json.JSONObject

private const val TAG = "SettingsStore"

private val Context.dataStore by preferencesDataStore(
    name = "bms_settings",
    // DATA-21: a corrupt file becomes defaults instead of a crash loop on every start.
    corruptionHandler = settingsCorruptionHandler { e ->
        Log.e(TAG, "bms_settings is corrupt — replaced with defaults (re-enable monitoring / re-enroll)", e)
    },
)

data class Persisted(
    val accentArgb: Int?,
    val powerArgb: Int?,
    val manualMode: Boolean,
    val darkMode: Boolean,
    val dailyDriverId: String?,
    val lastStage: StageTarget?,
    val dynamicStage: Boolean?,
    val stageHoldMinutes: Int?,
    val monitoring: Boolean,
    val logging: Boolean,
    val alertsOn: Boolean,
    val enabledThresholds: Set<Int>?,
    val criticalThreshold: Int?,
    val seizeLowToStage: Boolean,
    val keepScreenOn: Boolean,
    val sortKey: String?,
    val filters: Set<String>?,
    val filterBaseId: String?,
    val lastTelemetry: Map<String, Telemetry>,
    val tempFahrenheit: Boolean,
    val roster: Roster?,
    val appearance: String?,
    val autoLuxThreshold: Float?,
    val locked: Boolean,
    val csvImported: Boolean,
    val lockShowTime: Boolean,
    val lockShowWifi: Boolean,
    val lockShowBattery: Boolean,
    val lockRequireAuth: Boolean,
    val lockLowRefresh: Boolean,
    val lockDimScreen: Boolean,
    val lockDimLevel: Float,
    val gpsPauseParked: Boolean,
    val disabledAddrs: Set<String>?,
    val cloudEnabled: Boolean,
    val apiBaseUrl: String?,
    val deviceId: String?,
    val enrolled: Boolean,
    val gpsEnabled: Boolean?,
    val importDone: Boolean,
    val tempThresholdsByProfile: Map<String, TempThresholds>,
    val chargeTailMinByAddress: Map<String, Float> = emptyMap(),
    val chargeTailRunEndByAddress: Map<String, Long> = emptyMap(),
    val rangeParamsByAddress: Map<String, RangeParams> = emptyMap(),
    /** Held per-pack SOC-estimate corrections and last raw Ah; see model/SocEstimate.kt. */
    val socCorrections: Map<String, PersistedEst> = emptyMap(),
    /** True once the estimator has been replayed over local history (so it runs once). */
    val socEstimatorSeeded: Boolean = false,
    val tempAlertsEnabled: Boolean,
    val showTempGauge: Boolean,
    val tempGaugeSide: String?,
    val cloudSyncAlerts: Boolean,
    val pendingTempConfig: String?,
    /** The low-pack seize level (UI-19), normalized on read; [DEFAULT_SEIZE_SOC] when never set. */
    val seizeSoc: Int = DEFAULT_SEIZE_SOC,
    /** This phone's copy of the server's phone-battery alarm threshold (see [PhoneAlertLocal]). */
    val phoneAlert: PhoneAlertLocal = PhoneAlertLocal(),
)

/** Persists user preferences (colors, appearance override, BMS addresses) via DataStore. */
class SettingsStore(private val context: Context) {

    private object K {
        val ACCENT = intPreferencesKey("accent")
        val POWER = intPreferencesKey("power")
        val MANUAL = booleanPreferencesKey("manual_mode")
        val DARK = booleanPreferencesKey("dark_mode")
        val DAILY_DRIVER = stringPreferencesKey("daily_driver")
        val LAST_STAGE = stringPreferencesKey("last_stage")
        val DYNAMIC_STAGE = booleanPreferencesKey("dynamic_stage")
        val STAGE_HOLD = intPreferencesKey("stage_hold_min")
        val MONITORING = booleanPreferencesKey("monitoring")
        val LOGGING = booleanPreferencesKey("logging")
        val ALERTS_ON = booleanPreferencesKey("alerts_on")
        val THRESHOLDS = stringSetPreferencesKey("alert_thresholds")
        val CRITICAL_THRESHOLD = intPreferencesKey("alert_critical_threshold")
        val SEIZE_LOW_TO_STAGE = booleanPreferencesKey("seize_low_to_stage")
        val SEIZE_SOC = intPreferencesKey("seize_soc")
        val PHONE_LOW_PCT = intPreferencesKey("phone_low_pct")   // absent = Off
        val PHONE_LOW_KNOWN = booleanPreferencesKey("phone_low_known")
        val PHONE_LOW_CHANGED_MS = longPreferencesKey("phone_low_changed_ms")
        val PHONE_LOW_DIRTY = booleanPreferencesKey("phone_low_dirty")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val SORT_KEY = stringPreferencesKey("all_sort")
        val FILTERS = stringSetPreferencesKey("all_filters")
        val FILTER_BASE = stringPreferencesKey("all_filter_base")
        val LAST_TELEMETRY = stringPreferencesKey("last_telemetry")
        val TEMP_FAHRENHEIT = booleanPreferencesKey("temp_fahrenheit")
        val ROSTER = stringPreferencesKey("roster")
        val APPEARANCE = stringPreferencesKey("appearance")
        val AUTO_LUX = floatPreferencesKey("auto_lux_threshold")
        val LOCKED = booleanPreferencesKey("locked")
        val CSV_IMPORTED = booleanPreferencesKey("csv_imported")
        val LOCK_SHOW_TIME = booleanPreferencesKey("lock_show_time")
        val LOCK_SHOW_WIFI = booleanPreferencesKey("lock_show_wifi")
        val LOCK_SHOW_BATTERY = booleanPreferencesKey("lock_show_battery")
        val LOCK_REQUIRE_AUTH = booleanPreferencesKey("lock_require_auth")
        val LOCK_LOW_REFRESH = booleanPreferencesKey("lock_low_refresh")
        val LOCK_DIM_SCREEN = booleanPreferencesKey("lock_dim_screen")
        val LOCK_DIM_LEVEL = floatPreferencesKey("lock_dim_level")
        val GPS_PAUSE_PARKED = booleanPreferencesKey("gps_pause_parked")
        val DISABLED = stringSetPreferencesKey("disabled_addrs")
        val CLOUD_ENABLED = booleanPreferencesKey("cloud_enabled")
        val API_BASE_URL = stringPreferencesKey("api_base_url")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val ENROLLED = booleanPreferencesKey("enrolled")
        val GPS_ENABLED = booleanPreferencesKey("gps_enabled")
        val IMPORT_DONE = booleanPreferencesKey("import_done")
        val INSTALL_UUID = stringPreferencesKey("install_uuid")
        val TEMP_THRESHOLDS = stringPreferencesKey("temp_thresholds_by_profile")
        val CHARGE_TAIL_MIN = stringPreferencesKey("charge_tail_min_by_address")
        val CHARGE_TAIL_RUN_END = stringPreferencesKey("charge_tail_run_end_by_address")
        val SOC_CORRECTIONS = stringPreferencesKey("soc_corrections_by_address")
        val SOC_ESTIMATOR_SEEDED = booleanPreferencesKey("soc_estimator_seeded")
        val RANGE_PARAMS = stringPreferencesKey("range_params_by_address")
        val TEMP_ALERTS_ENABLED = booleanPreferencesKey("temp_alerts_enabled")
        val SHOW_TEMP_GAUGE = booleanPreferencesKey("show_temp_gauge")
        val TEMP_GAUGE_SIDE = stringPreferencesKey("temp_gauge_side")
        val CLOUD_SYNC_ALERTS = booleanPreferencesKey("cloud_sync_alerts")
        val PENDING_TEMP_CONFIG = stringPreferencesKey("pending_temp_config")
        val SERVER_FAULT_SKIPS = longPreferencesKey("server_fault_skips")
        val WIFI_CONDO_SSID = stringPreferencesKey("wifi_condo_ssid")
        val WIFI_HOTSPOT_SSID = stringPreferencesKey("wifi_hotspot_ssid")
        val RESYNC_STATE = stringPreferencesKey("resync_state")
        val OUTBOX_EVICTED = longPreferencesKey("outbox_evicted")
    }

    suspend fun load(): Persisted =
        decode(context.dataStore.data.orEmptyOnIoError(::logReadFailure).first())

    private fun logReadFailure(e: IOException) {
        Log.w(TAG, "bms_settings read failed", e)
    }

    /**
     * Live view of the persisted settings: emits the current snapshot immediately on collect and
     * again on every change. Lets long-lived consumers (the TelemetryReporter) keep a cached
     * volatile copy instead of re-decoding the whole blob on a polling loop (DATA-5/DATA-7).
     */
    val persisted: Flow<Persisted> =
        context.dataStore.data.retryOnIoError(onError = ::logReadFailure).map(::decode)

    /**
     * Live count of samples the uploader skipped because the server kept crashing on them (DATA-22),
     * for the Cloud sync page. Maps this one key, so the page does not re-decode the whole settings
     * blob on every unrelated write.
     */
    val serverFaultSkips: Flow<Long> =
        context.dataStore.data.retryOnIoError(onError = ::logReadFailure)
            .map { it[K.SERVER_FAULT_SKIPS] ?: 0L }
            .distinctUntilChanged()

    /**
     * The Wi-Fi keeper's network roles, null until both are set (over the agent receiver's
     * `wifi-roles` op). Kept only on the phone: the SSIDs never go into the public repo.
     */
    val wifiRoles: Flow<WifiRoles?> =
        context.dataStore.data.retryOnIoError(onError = ::logReadFailure)
            .map { p ->
                val c = p[K.WIFI_CONDO_SSID]
                val h = p[K.WIFI_HOTSPOT_SSID]
                if (c != null && h != null) WifiRoles(c, h) else null
            }
            .distinctUntilChanged()

    suspend fun setWifiRoles(roles: WifiRoles) = context.dataStore.edit {
        it[K.WIFI_CONDO_SSID] = roles.condo
        it[K.WIFI_HOTSPOT_SSID] = roles.hotspot
    }.let {}

    /** Live all-time count of outbox rows evicted at the cap (DATA-19), for the Cloud sync page. */
    val outboxEvicted: Flow<Long> =
        context.dataStore.data.retryOnIoError(onError = ::logReadFailure)
            .map { it[K.OUTBOX_EVICTED] ?: 0L }
            .distinctUntilChanged()

    private fun decode(p: Preferences): Persisted {
        return Persisted(
            accentArgb = p[K.ACCENT],
            powerArgb = p[K.POWER],
            manualMode = p[K.MANUAL] ?: false,
            darkMode = p[K.DARK] ?: false,
            dailyDriverId = p[K.DAILY_DRIVER],
            lastStage = decodeStage(p[K.LAST_STAGE]),
            dynamicStage = p[K.DYNAMIC_STAGE],
            stageHoldMinutes = p[K.STAGE_HOLD],
            monitoring = p[K.MONITORING] ?: false,
            logging = p[K.LOGGING] ?: false,
            alertsOn = p[K.ALERTS_ON] ?: true,
            enabledThresholds = p[K.THRESHOLDS]?.mapNotNull { it.toIntOrNull() }?.toSet(),
            criticalThreshold = p[K.CRITICAL_THRESHOLD],
            seizeLowToStage = p[K.SEIZE_LOW_TO_STAGE] ?: true,
            keepScreenOn = p[K.KEEP_SCREEN_ON] ?: true,
            sortKey = p[K.SORT_KEY],
            filters = p[K.FILTERS],
            filterBaseId = p[K.FILTER_BASE],
            lastTelemetry = p[K.LAST_TELEMETRY]?.let(::decodeTelemetry) ?: emptyMap(),
            tempFahrenheit = p[K.TEMP_FAHRENHEIT] ?: true,
            roster = p[K.ROSTER]?.let(::decodeRoster),
            appearance = p[K.APPEARANCE],
            autoLuxThreshold = p[K.AUTO_LUX],
            locked = p[K.LOCKED] ?: false,
            csvImported = p[K.CSV_IMPORTED] ?: false,
            lockShowTime = p[K.LOCK_SHOW_TIME] ?: true,
            lockShowWifi = p[K.LOCK_SHOW_WIFI] ?: true,
            lockShowBattery = p[K.LOCK_SHOW_BATTERY] ?: true,
            lockRequireAuth = p[K.LOCK_REQUIRE_AUTH] ?: false,
            lockLowRefresh = p[K.LOCK_LOW_REFRESH] ?: true,
            lockDimScreen = p[K.LOCK_DIM_SCREEN] ?: false,
            lockDimLevel = p[K.LOCK_DIM_LEVEL] ?: DEFAULT_DIM_LEVEL,
            gpsPauseParked = p[K.GPS_PAUSE_PARKED] ?: true,
            disabledAddrs = p[K.DISABLED],
            cloudEnabled = p[K.CLOUD_ENABLED] ?: false,
            apiBaseUrl = p[K.API_BASE_URL],
            deviceId = p[K.DEVICE_ID],
            enrolled = p[K.ENROLLED] ?: false,
            gpsEnabled = p[K.GPS_ENABLED],
            importDone = p[K.IMPORT_DONE] ?: false,
            tempThresholdsByProfile = p[K.TEMP_THRESHOLDS]?.let(::decodeTempThresholds) ?: emptyMap(),
            chargeTailMinByAddress = p[K.CHARGE_TAIL_MIN]?.let(::decodeChargeTail) ?: emptyMap(),
            chargeTailRunEndByAddress = p[K.CHARGE_TAIL_RUN_END]?.let(::decodeChargeTailRunEnd) ?: emptyMap(),
            socCorrections = p[K.SOC_CORRECTIONS]?.let(::decodeSocCorrections) ?: emptyMap(),
            socEstimatorSeeded = p[K.SOC_ESTIMATOR_SEEDED] ?: false,
            rangeParamsByAddress = p[K.RANGE_PARAMS]?.let(::decodeRangeParams) ?: emptyMap(),
            tempAlertsEnabled = p[K.TEMP_ALERTS_ENABLED] ?: true,
            showTempGauge = p[K.SHOW_TEMP_GAUGE] ?: true,
            tempGaugeSide = p[K.TEMP_GAUGE_SIDE],
            cloudSyncAlerts = p[K.CLOUD_SYNC_ALERTS] ?: true,
            pendingTempConfig = p[K.PENDING_TEMP_CONFIG],
            seizeSoc = normalizeSeizeSoc(p[K.SEIZE_SOC]),
            phoneAlert = p.phoneAlert(),
        )
    }

    suspend fun setAccent(argb: Int) = context.dataStore.edit { it[K.ACCENT] = argb }.let {}
    suspend fun setPower(argb: Int) = context.dataStore.edit { it[K.POWER] = argb }.let {}
    suspend fun setAppearance(name: String) = context.dataStore.edit { it[K.APPEARANCE] = name }.let {}
    suspend fun setAutoLuxThreshold(lux: Float) = context.dataStore.edit { it[K.AUTO_LUX] = lux }.let {}
    suspend fun setDailyDriver(id: String) = context.dataStore.edit { it[K.DAILY_DRIVER] = id }.let {}
    suspend fun setLastStage(target: StageTarget) =
        context.dataStore.edit { it[K.LAST_STAGE] = encodeStage(target) }.let {}
    suspend fun setDynamicStage(enabled: Boolean) = context.dataStore.edit { it[K.DYNAMIC_STAGE] = enabled }.let {}
    suspend fun setStageHold(minutes: Int) = context.dataStore.edit { it[K.STAGE_HOLD] = minutes }.let {}
    suspend fun setMonitoring(on: Boolean) = context.dataStore.edit { it[K.MONITORING] = on }.let {}
    suspend fun setLogging(on: Boolean) = context.dataStore.edit { it[K.LOGGING] = on }.let {}
    suspend fun setAlertsOn(on: Boolean) = context.dataStore.edit { it[K.ALERTS_ON] = on }.let {}
    suspend fun setThresholds(values: Set<Int>) =
        context.dataStore.edit { it[K.THRESHOLDS] = values.map(Int::toString).toSet() }.let {}
    suspend fun setCriticalThreshold(t: Int) =
        context.dataStore.edit { it[K.CRITICAL_THRESHOLD] = t }.let {}
    suspend fun setSeizeLowToStage(on: Boolean) =
        context.dataStore.edit { it[K.SEIZE_LOW_TO_STAGE] = on }.let {}
    suspend fun setSeizeSoc(v: Int) = context.dataStore.edit { it[K.SEIZE_SOC] = normalizeSeizeSoc(v) }.let {}
    suspend fun setKeepScreenOn(on: Boolean) = context.dataStore.edit { it[K.KEEP_SCREEN_ON] = on }.let {}
    suspend fun setSort(name: String) = context.dataStore.edit { it[K.SORT_KEY] = name }.let {}
    suspend fun setFilters(names: Set<String>) = context.dataStore.edit { it[K.FILTERS] = names }.let {}
    suspend fun setFilterBase(id: String) = context.dataStore.edit { it[K.FILTER_BASE] = id }.let {}
    suspend fun setLastTelemetry(map: Map<String, Telemetry>) =
        context.dataStore.edit { it[K.LAST_TELEMETRY] = encodeTelemetry(map) }.let {}
    suspend fun setTempFahrenheit(on: Boolean) = context.dataStore.edit { it[K.TEMP_FAHRENHEIT] = on }.let {}
    suspend fun setRoster(roster: Roster) =
        context.dataStore.edit { it[K.ROSTER] = encodeRoster(roster) }.let {}
    suspend fun setLocked(on: Boolean) = context.dataStore.edit { it[K.LOCKED] = on }.let {}
    suspend fun setCsvImported(on: Boolean) = context.dataStore.edit { it[K.CSV_IMPORTED] = on }.let {}
    suspend fun setLockShowTime(on: Boolean) = context.dataStore.edit { it[K.LOCK_SHOW_TIME] = on }.let {}
    suspend fun setLockShowWifi(on: Boolean) = context.dataStore.edit { it[K.LOCK_SHOW_WIFI] = on }.let {}
    suspend fun setLockShowBattery(on: Boolean) = context.dataStore.edit { it[K.LOCK_SHOW_BATTERY] = on }.let {}
    suspend fun setLockRequireAuth(on: Boolean) = context.dataStore.edit { it[K.LOCK_REQUIRE_AUTH] = on }.let {}
    suspend fun setLockLowRefresh(on: Boolean) = context.dataStore.edit { it[K.LOCK_LOW_REFRESH] = on }.let {}
    suspend fun setLockDimScreen(on: Boolean) = context.dataStore.edit { it[K.LOCK_DIM_SCREEN] = on }.let {}
    suspend fun setLockDimLevel(level: Float) = context.dataStore.edit { it[K.LOCK_DIM_LEVEL] = level }.let {}
    suspend fun setGpsPauseParked(on: Boolean) = context.dataStore.edit { it[K.GPS_PAUSE_PARKED] = on }.let {}
    suspend fun setDisabled(addrs: Set<String>) = context.dataStore.edit { it[K.DISABLED] = addrs }.let {}
    suspend fun setCloudEnabled(on: Boolean) = context.dataStore.edit { it[K.CLOUD_ENABLED] = on }.let {}
    /** Persist the cloud API base URL, forced to https (see [normalizeApiBaseUrl]). */
    suspend fun setApiBaseUrl(url: String) =
        context.dataStore.edit { it[K.API_BASE_URL] = normalizeApiBaseUrl(url) }.let {}
    suspend fun setDeviceId(id: String) = context.dataStore.edit { it[K.DEVICE_ID] = id }.let {}
    suspend fun setEnrolled(on: Boolean) = context.dataStore.edit { it[K.ENROLLED] = on }.let {}
    suspend fun setGpsEnabled(on: Boolean) = context.dataStore.edit { it[K.GPS_ENABLED] = on }.let {}
    suspend fun setImportDone(on: Boolean) = context.dataStore.edit { it[K.IMPORT_DONE] = on }.let {}
    suspend fun setTempThresholds(map: Map<String, TempThresholds>) =
        context.dataStore.edit { it[K.TEMP_THRESHOLDS] = encodeTempThresholds(map) }.let {}
    /** One accepted tail fold: the new EMA plus the learned run's end ts (run-identity dedup),
     *  written in a single edit so the two maps can never drift apart. */
    suspend fun setChargeTailLearned(address: String, minutes: Float, runEndMs: Long) =
        context.dataStore.edit { prefs ->
            val mins = prefs[K.CHARGE_TAIL_MIN]?.let(::decodeChargeTail) ?: emptyMap()
            prefs[K.CHARGE_TAIL_MIN] = encodeChargeTail(mins + (address to minutes))
            val ends = prefs[K.CHARGE_TAIL_RUN_END]?.let(::decodeChargeTailRunEnd) ?: emptyMap()
            prefs[K.CHARGE_TAIL_RUN_END] = encodeChargeTailRunEnd(ends + (address to runEndMs))
        }.let {}
    suspend fun setSocCorrections(map: Map<String, PersistedEst>) =
        context.dataStore.edit { it[K.SOC_CORRECTIONS] = encodeSocCorrections(map) }.let {}
    suspend fun setSocEstimatorSeeded(done: Boolean) =
        context.dataStore.edit { it[K.SOC_ESTIMATOR_SEEDED] = done }.let {}
    suspend fun setRangeParams(map: Map<String, RangeParams>) =
        context.dataStore.edit { it[K.RANGE_PARAMS] = encodeRangeParams(map) }.let {}
    suspend fun setTempAlertsEnabled(on: Boolean) = context.dataStore.edit { it[K.TEMP_ALERTS_ENABLED] = on }.let {}
    suspend fun setShowTempGauge(on: Boolean) = context.dataStore.edit { it[K.SHOW_TEMP_GAUGE] = on }.let {}
    suspend fun setTempGaugeSide(side: String) = context.dataStore.edit { it[K.TEMP_GAUGE_SIDE] = side }.let {}
    suspend fun setCloudSyncAlerts(on: Boolean) = context.dataStore.edit { it[K.CLOUD_SYNC_ALERTS] = on }.let {}
    suspend fun setPendingTempConfig(json: String) =
        context.dataStore.edit { it[K.PENDING_TEMP_CONFIG] = json }.let {}
    private fun Preferences.phoneAlert() = PhoneAlertLocal(
        lowPct = this[K.PHONE_LOW_PCT],
        known = this[K.PHONE_LOW_KNOWN] ?: false,
        changedMs = this[K.PHONE_LOW_CHANGED_MS] ?: 0L,
        dirty = this[K.PHONE_LOW_DIRTY] ?: false,
    )
    private fun MutablePreferences.writePhoneAlert(a: PhoneAlertLocal) {
        if (a.lowPct == null) remove(K.PHONE_LOW_PCT) else this[K.PHONE_LOW_PCT] = a.lowPct
        this[K.PHONE_LOW_KNOWN] = a.known
        this[K.PHONE_LOW_CHANGED_MS] = a.changedMs
        this[K.PHONE_LOW_DIRTY] = a.dirty
    }
    /** A user pick of the phone-battery alarm level (null = Off): value, now, dirty. */
    suspend fun setPhoneAlert(lowPct: Int?, changedMs: Long) = context.dataStore.edit {
        it.writePhoneAlert(PhoneAlertLocal(lowPct, known = true, changedMs = changedMs, dirty = true))
    }.let {}
    /** Apply a server answer through [reconcilePhoneAlert] in one edit; true if the stored copy changed. */
    suspend fun reconcilePhoneAlertWith(server: PhoneAlertSync): Boolean {
        var changed = false
        context.dataStore.edit {
            val before = it.phoneAlert()
            val after = reconcilePhoneAlert(before, server)
            if (after != before) { it.writePhoneAlert(after); changed = true }
        }
        return changed
    }
    /** Clear the dirty flag only if the pick is still the one that was sent (value and change time). */
    suspend fun clearPhoneAlertDirtyIf(sent: PhoneAlertSent): Boolean {
        var cleared = false
        context.dataStore.edit {
            val cur = it.phoneAlert()
            if (cur.dirty && cur.lowPct == sent.lowPct && cur.changedMs == sent.changedMs) {
                it.writePhoneAlert(cur.copy(dirty = false)); cleared = true
            }
        }
        return cleared
    }
    /** Clear the pending config push only if it is still the one that was sent (DATA-18); true if it was removed. */
    suspend fun clearPendingTempConfigIf(sent: String): Boolean {
        var removed = false
        context.dataStore.edit { removed = it.removeIfEquals(K.PENDING_TEMP_CONFIG, sent) }
        return removed
    }
    /**
     * The re-sync windows blob, or null when none is stored. cloud/Resync.kt owns the format; this store
     * only keeps the string. Unlike [load], a read failure THROWS (IOException) instead of reading as
     * "none": the caller's next write would otherwise overwrite the saved windows with an empty state.
     */
    suspend fun loadResyncJson(): String? =
        context.dataStore.data.first()[K.RESYNC_STATE]
    suspend fun setResyncJson(json: String) =
        context.dataStore.edit { it[K.RESYNC_STATE] = json }.let {}
    /** [n] more outbox rows evicted at the cap — read-modify-write in one edit. */
    suspend fun addOutboxEvicted(n: Long) =
        context.dataStore.edit { it[K.OUTBOX_EVICTED] = (it[K.OUTBOX_EVICTED] ?: 0L) + n }.let {}
    /** [n] more samples skipped for a persistent server fault (DATA-22) — read-modify-write in one edit. */
    suspend fun addServerFaultSkips(n: Long) =
        context.dataStore.edit { it[K.SERVER_FAULT_SKIPS] = (it[K.SERVER_FAULT_SKIPS] ?: 0L) + n }.let {}

    suspend fun installUuid(): String {
        val existing = context.dataStore.data.first()[K.INSTALL_UUID]
        if (existing != null) return existing
        val fresh = java.util.UUID.randomUUID().toString()
        context.dataStore.edit { it[K.INSTALL_UUID] = fresh }
        return fresh
    }
}

/**
 * Cloud sync is HTTPS-only (DATA-11): the platform already blocks cleartext
 * (`usesCleartextTraffic="false"`), but make the intent explicit at the entry point too — an
 * `http://` URL is upgraded to `https://`, and a bare host gets the scheme prepended, instead of
 * being stored and failing opaquely at upload time.
 */
fun normalizeApiBaseUrl(url: String): String {
    val trimmed = url.trim()
    return when {
        trimmed.isEmpty() -> trimmed
        trimmed.startsWith("https://", ignoreCase = true) -> trimmed
        trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring("http://".length)
        else -> "https://$trimmed"
    }
}

/** Persist the last main-stage target so the next launch can restore + prioritize it. */
private fun encodeStage(target: StageTarget): String = when (target) {
    is StageTarget.Base -> "base:${target.groupId}"
    is StageTarget.Single -> "single:${target.address}"
}

private fun decodeStage(s: String?): StageTarget? = when {
    s == null -> null
    s.startsWith("base:") -> StageTarget.Base(s.removePrefix("base:"))
    s.startsWith("single:") -> StageTarget.Single(s.removePrefix("single:"))
    else -> null
}

/** Per-profile temperature thresholds (profileId -> the four °C values). */
private fun encodeTempThresholds(map: Map<String, TempThresholds>): String {
    val root = JSONObject()
    map.forEach { (id, t) ->
        root.put(id, JSONObject()
            .put("coldCautionC", t.coldCautionC).put("hotCautionC", t.hotCautionC)
            .put("coldCritC", t.coldCritC).put("hotCritC", t.hotCritC))
    }
    return root.toString()
}

private fun decodeTempThresholds(json: String): Map<String, TempThresholds> = runCatching {
    val root = JSONObject(json)
    buildMap {
        root.keys().forEach { id ->
            val o = root.getJSONObject(id)
            put(id, TempThresholds(
                coldCautionC = o.optInt("coldCautionC", 5),
                hotCautionC = o.optInt("hotCautionC", 45),
                coldCritC = o.optInt("coldCritC", -12),
                hotCritC = o.optInt("hotCritC", 53),
            ))
        }
    }
}.getOrDefault(emptyMap())

/** Per-pack learned charge tail-time (address -> minutes), for the time-to-full estimator. */
private fun encodeChargeTail(map: Map<String, Float>): String {
    val root = JSONObject()
    map.forEach { (addr, m) -> root.put(addr, m.jsonSafe()) }
    return root.toString()
}

private fun decodeChargeTail(json: String): Map<String, Float> = runCatching {
    val root = JSONObject(json)
    buildMap {
        root.keys().forEach { addr -> put(addr, root.getDouble(addr).toFloat()) }
    }
}.getOrDefault(emptyMap())

/** Per-pack end ts (ms) of the last charge run whose tail was folded — run-identity dedup, so a
 *  re-scan that finds the same run (blip, restart) can never fold the same tail twice. */
private fun encodeChargeTailRunEnd(map: Map<String, Long>): String {
    val root = JSONObject()
    map.forEach { (addr, ts) -> root.put(addr, ts) }
    return root.toString()
}

private fun decodeChargeTailRunEnd(json: String): Map<String, Long> = runCatching {
    val root = JSONObject(json)
    buildMap {
        root.keys().forEach { addr -> put(addr, root.getLong(addr)) }
    }
}.getOrDefault(emptyMap())

/** Per-pack held SOC corrections:
 *  `addr=correctionAh|SOURCE|setAtMs|lastRawAh|anchorAtMs|ahPerDay|anchorRawAh|parkedAhPerDay|parkedMs|parkedSinceMs`
 *  entries joined by `;` (every field after correctionAh may be empty for none; the last six are
 *  the standby-drain model). A three-part entry (written before the last raw was kept) decodes
 *  with no last raw, a four-part one (before the drain model) with no drain model, a seven-part one
 *  (before the daily-driver/parked split) with no parked fields. A malformed entry
 *  is dropped, never fatal; a bad last raw, anchor or rate costs only itself, never the correction. */
internal fun encodeSocCorrections(map: Map<String, PersistedEst>): String =
    map.entries.joinToString(";") { (addr, p) ->
        val c = p.correction
        val raw = p.lastRawAh?.takeIf { it.isFinite() }?.toString() ?: ""
        val rate = p.drain.ahPerDay?.takeIf { it.isFinite() && it >= 0f }?.toString() ?: ""
        val anchorRaw = p.drain.anchorRawAh?.takeIf { it.isFinite() }?.toString() ?: ""
        val parkedRate = p.drain.parkedAhPerDay?.takeIf { it.isFinite() && it >= 0f }?.toString() ?: ""
        "$addr=${if (c.correctionAh.isFinite()) c.correctionAh else 0f}|${c.source?.name ?: ""}|${c.setAtMs}|$raw" +
            "|${p.drain.anchorAtMs ?: ""}|$rate|$anchorRaw" +
            "|$parkedRate|${p.drain.parkedMs ?: ""}|${p.drain.parkedSinceMs ?: ""}"
    }

internal fun decodeSocCorrections(s: String): Map<String, PersistedEst> = buildMap {
    s.split(';').forEach { entry ->
        runCatching {
            val eq = entry.lastIndexOf('=')
            require(eq > 0)
            val parts = entry.substring(eq + 1).split('|')
            require(parts.size == 3 || parts.size == 4 || parts.size == 7 || parts.size == 10)
            val ah = parts[0].toFloat()
            require(ah.isFinite())
            val src = if (parts[1].isEmpty()) null else EstSource.valueOf(parts[1])
            val raw = parts.getOrNull(3)?.toFloatOrNull()?.takeIf { it.isFinite() }
            val drain = DrainModel(
                anchorAtMs = parts.getOrNull(4)?.toLongOrNull(),
                ahPerDay = parts.getOrNull(5)?.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f },
                anchorRawAh = parts.getOrNull(6)?.toFloatOrNull()?.takeIf { it.isFinite() },
                parkedAhPerDay = parts.getOrNull(7)?.toFloatOrNull()?.takeIf { it.isFinite() && it >= 0f },
                parkedMs = parts.getOrNull(8)?.toLongOrNull()?.takeIf { it >= 0L },
                parkedSinceMs = parts.getOrNull(9)?.toLongOrNull(),
            )
            put(entry.substring(0, eq), PersistedEst(SocCorrection(ah, src, parts[2].toLong()), raw, drain))
        }
    }
}

/** Per-pack learned range bands (address -> the six band edges + provenance). */
private fun encodeRangeParams(map: Map<String, RangeParams>): String {
    val root = JSONObject()
    map.forEach { (addr, r) ->
        root.put(addr, JSONObject()
            .put("wdLo", r.whPerDay.lo.jsonSafe()).put("wdHi", r.whPerDay.hi.jsonSafe())
            .put("awLo", r.activeW.lo.jsonSafe()).put("awHi", r.activeW.hi.jsonSafe())
            .put("wmLo", r.whPerMile.lo.jsonSafe()).put("wmHi", r.whPerMile.hi.jsonSafe())
            .put("days", r.learnedDays).put("ts", r.updatedMs))
    }
    return root.toString()
}

private fun decodeRangeParams(json: String): Map<String, RangeParams> = runCatching {
    val root = JSONObject(json)
    buildMap {
        root.keys().forEach { addr ->
            val o = root.getJSONObject(addr)
            put(addr, RangeParams(
                whPerDay = Band(o.getDouble("wdLo").toFloat(), o.getDouble("wdHi").toFloat()),
                activeW = Band(o.getDouble("awLo").toFloat(), o.getDouble("awHi").toFloat()),
                whPerMile = Band(o.getDouble("wmLo").toFloat(), o.getDouble("wmHi").toFloat()),
                learnedDays = o.optInt("days", 0),
                updatedMs = o.optLong("ts", 0L),
            ))
        }
    }
}.getOrDefault(emptyMap())

/** JSON forbids NaN/Infinity; coerce any non-finite reading to 0 before writing. */
private fun Float.jsonSafe(): Double = if (isFinite()) toDouble() else 0.0

/**
 * Compact JSON for the last-known per-battery telemetry (address -> the row's display fields).
 * The seed is the fleet's effective telemetry, so with an estimate in soc/capacityAh the BMS's own
 * values and the estimate's source ride along (optional keys, written only when set); without them
 * a restart would show the estimate labelled as the BMS reading.
 */
internal fun encodeTelemetry(map: Map<String, Telemetry>): String {
    val root = JSONObject()
    map.forEach { (addr, t) ->
        root.put(addr, JSONObject().apply {
            put("name", t.name)
            put("soc", t.soc.jsonSafe())
            put("powerW", t.powerW.jsonSafe())
            put("current", t.current.jsonSafe())
            put("voltage", t.voltage.jsonSafe())
            put("capacityAh", t.capacityAh.jsonSafe())
            put("fullChargeAh", t.fullChargeAh.jsonSafe())
            put("cellV", t.cellV.jsonSafe())
            put("temp", t.temp.jsonSafe())
            put("soh", t.soh)
            put("cycles", t.cycles)
            put("state", t.state.name)
            t.bmsSoc?.let { put("bmsSoc", it.jsonSafe()) }
            t.bmsCapacityAh?.let { put("bmsCapacityAh", it.jsonSafe()) }
            t.estSource?.let { put("estSource", it.name) }
        })
    }
    return root.toString()
}

/** Compact JSON for the editable roster (groups + batteries). */
private fun encodeRoster(r: Roster): String {
    val groups = JSONArray()
    r.groups.forEach { g -> groups.put(JSONObject().put("id", g.id).put("name", g.name)) }
    val batteries = JSONArray()
    r.batteries.forEach { b ->
        batteries.put(JSONObject()
            .put("address", b.address)
            .put("advertisedName", b.advertisedName)
            .put("alias", b.alias)
            .put("groupId", b.groupId ?: JSONObject.NULL))
    }
    return JSONObject().put("groups", groups).put("batteries", batteries).toString()
}

private fun decodeRoster(json: String): Roster? = runCatching {
    val root = JSONObject(json)
    val ga = root.getJSONArray("groups")
    val groups = (0 until ga.length()).map { i ->
        val o = ga.getJSONObject(i)
        Group(o.getString("id"), o.optString("name"))
    }
    val ba = root.getJSONArray("batteries")
    val batteries = (0 until ba.length()).map { i ->
        val o = ba.getJSONObject(i)
        Battery(
            address = o.getString("address"),
            advertisedName = o.optString("advertisedName"),
            alias = o.optString("alias"),
            groupId = if (o.isNull("groupId")) null else o.optString("groupId"),
        )
    }
    Roster(batteries, groups)
}.getOrNull()

/** An optional numeric key as a finite Float, else null (absent, null, non-numeric, NaN/inf). */
private fun JSONObject.optFiniteFloat(key: String): Float? =
    optDouble(key, Double.NaN).toFloat().takeIf { it.isFinite() }

internal fun decodeTelemetry(json: String): Map<String, Telemetry> = runCatching {
    val root = JSONObject(json)
    buildMap {
        root.keys().forEach { addr ->
            val o = root.getJSONObject(addr)
            // optDouble defaults to NaN for absent keys — always pass an explicit 0.0 fallback so
            // older blobs (missing newly-added fields) never decode to NaN and crash on re-encode.
            put(addr, Telemetry(
                name = o.optString("name"),
                soc = o.optDouble("soc", 0.0).toFloat(),
                powerW = o.optDouble("powerW", 0.0).toFloat(),
                current = o.optDouble("current", 0.0).toFloat(),
                voltage = o.optDouble("voltage", 0.0).toFloat(),
                capacityAh = o.optDouble("capacityAh", 0.0).toFloat(),
                fullChargeAh = o.optDouble("fullChargeAh", 0.0).toFloat(),
                cellV = o.optDouble("cellV", 0.0).toFloat(),
                temp = o.optDouble("temp", 0.0).toFloat(),
                soh = o.optInt("soh", 100),
                cycles = o.optInt("cycles", 0),
                state = runCatching { BatteryState.valueOf(o.optString("state")) }
                    .getOrDefault(BatteryState.Idle),
                // Optional (older seeds have none): absent, non-numeric or non-finite -> null;
                // an unknown source name -> null. Never throws.
                bmsSoc = o.optFiniteFloat("bmsSoc"),
                bmsCapacityAh = o.optFiniteFloat("bmsCapacityAh"),
                estSource = EstSource.values().firstOrNull { it.name == o.optString("estSource") },
            ))
        }
    }
}.getOrDefault(emptyMap())
