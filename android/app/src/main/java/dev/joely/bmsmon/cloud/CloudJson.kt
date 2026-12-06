package dev.joely.bmsmon.cloud

import dev.joely.bmsmon.model.PhoneAlertLocal
import dev.joely.bmsmon.model.RangeParams
import dev.joely.bmsmon.model.Roster
import dev.joely.bmsmon.model.SocEstimate
import dev.joely.bmsmon.model.TempEnvelope
import dev.joely.bmsmon.model.TempThresholds
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

@Serializable
data class SampleJson(
    val ts_ms: Long,
    val address: String,
    val advertised_name: String? = null,
    val alias: String? = null,
    val group_id: String? = null,
    val state: String? = null,
    val soc: Float? = null,
    val current_a: Float? = null,
    val power_w: Float? = null,
    val voltage_v: Float? = null,
    val temp_c: Float? = null,
    val mosfet_temp_c: Int? = null,
    val soh: Int? = null,
    val full_charge_ah: Float? = null,
    val remaining_ah: Float? = null,
    val cycles: Int? = null,
    val cell_min_v: Float? = null,
    val cell_max_v: Float? = null,
    val regen: Boolean = false,
    val link_event: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val gps_accuracy_m: Float? = null,
    val eta_full_min: Float? = null,
    val motion_activity: String? = null,
    val motion_confidence: Int? = null,
    val motion_still: Boolean? = null,
    val motion_at_ms: Long? = null,
    // SOC estimate (2026-11-18): our estimate beside the raw soc/remaining_ah above, which stay the
    // BMS's own values. Live batches only, and only when a correction is held (see [estWire]).
    val est_soc: Float? = null,
    val est_remaining_ah: Float? = null,
    /** "counter" | "voltage". */
    val est_source: String? = null,
    val cells: List<Float>? = null,
    /** When a parked pack should be recharged (epoch ms); absent for the daily driver. */
    val recharge_by_ms: Long? = null,
)

/** The three est_* wire values for one sample. */
data class EstWire(val soc: Float, val remainingAh: Float, val source: String)

/**
 * The estimate as it goes on the wire: null (all three fields omitted) unless a correction is held.
 * With no correction ([SocEstimate.source] null) the estimate is the BMS reading itself.
 */
fun estWire(est: SocEstimate?): EstWire? {
    val source = est?.source ?: return null
    return EstWire(est.soc, est.remainingAh, source.name.lowercase())
}

/**
 * The phone's own power snapshot, riding live ingest batches only (never re-sync or import).
 * [at_ms] and [fault_since_ms] are wall-clock epoch ms.
 */
@Serializable
data class PhonePowerJson(
    val level: Int,
    val plugged: Int,
    val charge_mah: Int? = null,
    val fault: Boolean,
    val fault_since_ms: Long? = null,
    val at_ms: Long,
)

object CloudJson {
    val json = Json { encodeDefaults = true; explicitNulls = false }

    // kotlinx JSON forbids NaN/Infinity (throws at encode time), and sampleJson runs synchronously
    // on the poll path — one garbage reading must not kill a pack's poller. Non-finite values are
    // mapped to null, which explicitNulls=false then omits from the payload entirely.
    private fun Float?.finiteOrNull(): Float? = this?.takeIf { it.isFinite() }
    private fun Double?.finiteOrNull(): Double? = this?.takeIf { it.isFinite() }

    /**
     * Upload-path GPS rounding (bandwidth): full-precision doubles serialize to ~17 significant
     * digits; 6 decimal places ≈ 0.11 m, far below the 8–15 m real fix accuracy. Plain decimal
     * rounding, applied ONLY here at the serialization boundary — local Room logging keeps full
     * precision. Internal for unit tests.
     */
    internal fun roundCoord(v: Double): Double = Math.round(v * 1e6) / 1e6
    internal fun roundAccuracy(v: Float): Float = Math.round(v * 10f) / 10f

    @Suppress("LongParameterList")
    fun sampleJson(
        tsMs: Long, address: String, advertisedName: String?, alias: String?, groupId: String?,
        state: String?, soc: Float?, currentA: Float?, powerW: Float?, voltageV: Float?, tempC: Float?,
        mosfetTempC: Int?, soh: Int?, fullChargeAh: Float?, remainingAh: Float?, cycles: Int?,
        cellMinV: Float?, cellMaxV: Float?, regen: Boolean, linkEvent: String?,
        lat: Double? = null, lon: Double? = null, gpsAccuracyM: Float? = null,
        etaFullMin: Float? = null,
        motionActivity: String? = null, motionConfidence: Int? = null, motionStill: Boolean? = null, motionAtMs: Long? = null,
        estSoc: Float? = null, estRemainingAh: Float? = null, estSource: String? = null,
        cells: List<Float>? = null, rechargeByMs: Long? = null,
    ): String = json.encodeToString(
        SampleJson.serializer(),
        SampleJson(tsMs, address, advertisedName, alias, groupId, state,
            soc.finiteOrNull(), currentA.finiteOrNull(), powerW.finiteOrNull(),
            voltageV.finiteOrNull(), tempC.finiteOrNull(), mosfetTempC, soh,
            fullChargeAh.finiteOrNull(), remainingAh.finiteOrNull(), cycles,
            cellMinV.finiteOrNull(), cellMaxV.finiteOrNull(), regen, linkEvent,
            lat.finiteOrNull()?.let { roundCoord(it) }, lon.finiteOrNull()?.let { roundCoord(it) },
            gpsAccuracyM.finiteOrNull()?.let { roundAccuracy(it) },
            etaFullMin.finiteOrNull(),
            motionActivity, motionConfidence, motionStill, motionAtMs,
            estSoc.finiteOrNull(), estRemainingAh.finiteOrNull(), estSource,
            cells?.filter { it.isFinite() }?.takeIf { it.isNotEmpty() },
            recharge_by_ms = rechargeByMs),
    )

    /** Wrap pre-serialized sample JSON object strings into the ingest batch body bytes. */
    fun encodeBatch(seq: Int, rows: List<String>, phone: PhonePowerJson? = null): ByteArray {
        // Live batches only (seq >= 0): re-sync and import batches (seq = -1) never carry it.
        val block = if (phone != null && seq >= 0) {
            ""","phone":""" + json.encodeToString(PhonePowerJson.serializer(), phone)
        } else {
            ""
        }
        return ("""{"batch_seq":$seq,"samples":[""" + rows.joinToString(",") + "]" + block + "}").toByteArray()
    }

    /**
     * One-way temperature-alert config push body (phone → cloud). [unit] is "C"/"F". Includes the
     * profile's fixed envelope (WEB-6c) so the web mirror renders the exact cutoffs / charge-lock
     * points the phone alerts on instead of hardcoding them.
     */
    fun encodeTempConfig(
        profileId: String, t: TempThresholds, env: TempEnvelope, unit: String, updatedAtMs: Long,
        seizeSoc: Int? = null, alertsOn: Boolean? = null,
        ranges: Map<String, RangeParams>? = null,
        phoneAlert: PhoneAlertLocal? = null,
        roster: Roster? = null,
        dailyDriverId: String? = null,
    ): String {
        val cfg =
            TempConfigJson(
                profileId, t.coldCautionC, t.hotCautionC, t.coldCritC, t.hotCritC,
                unit, updatedAtMs,
                cutoff_cold_c = env.coldCutoffC, cutoff_hot_c = env.hotCutoffC,
                charge_lock_cold_c = env.chargeLockColdC, charge_lock_hot_c = env.chargeLockHotC,
                charge_resume_cold_c = env.chargeResumeColdC,
                seize_soc = seizeSoc, alerts_on = alertsOn,
                ranges = ranges?.filterValues { it.isFinite() }?.takeIf { it.isNotEmpty() }?.map { (addr, r) ->
                    RangeConfigJson(
                        addr,
                        r.whPerDay.lo, r.whPerDay.hi,
                        r.activeW.lo, r.activeW.hi,
                        r.whPerMile.lo, r.whPerMile.hi,
                        r.learnedDays, r.updatedMs,
                    )
                },
                roster = roster?.let { r ->
                    RosterJson(
                        r.groups.map { RosterGroupJson(it.id, it.name) }, r.batteries.map { it.address.uppercase() },
                        daily_driver = dailyDriverId,
                    )
                },
            )
        val text = json.encodeToString(TempConfigJson.serializer(), cfg)
        // Only an un-acknowledged local pick rides along. Off is an explicit null (the server reads an
        // absent key as "no change"), which explicitNulls = false would otherwise drop.
        if (phoneAlert == null || !phoneAlert.dirty || !phoneAlert.known) return text
        return JsonObject(
            (json.parseToJsonElement(text) as JsonObject) + mapOf(
                "phone_low_pct" to (phoneAlert.lowPct?.let { JsonPrimitive(it) } ?: JsonNull),
                "phone_low_pct_changed_ms" to JsonPrimitive(phoneAlert.changedMs),
            ),
        ).toString()
    }
}

/** DATA-25: kotlinx JSON throws on NaN/Infinity; a non-finite learned band is left out of the push. */
private fun RangeParams.isFinite(): Boolean =
    listOf(whPerDay.lo, whPerDay.hi, activeW.lo, activeW.hi, whPerMile.lo, whPerMile.hi).all { it.isFinite() }

@Serializable
data class TempConfigJson(
    val profile_id: String,
    val cold_caution_c: Int,
    val hot_caution_c: Int,
    val cold_crit_c: Int,
    val hot_crit_c: Int,
    val unit: String,
    val updated_at_ms: Long,
    // Profile envelope (WEB-6c) — optional server-side; the server mirrors them when present.
    val cutoff_cold_c: Int? = null,
    val cutoff_hot_c: Int? = null,
    val charge_lock_cold_c: Int? = null,
    val charge_lock_hot_c: Int? = null,
    val charge_resume_cold_c: Int? = null,
    // Device-level low-pack seize level (UI-19: its own setting, 10–30) + capacity alerts on/off.
    // Rides the same one-way config push; the server upserts it into device_alert_config and the
    // WebUI mirrors it to drive its own low-pack stage seize. Null on temp-only pushes.
    val seize_soc: Int? = null,
    val alerts_on: Boolean? = null,
    // Learned discharge-range parameter bands, one row per pack (2026-07-11 design). Optional —
    // an older app pushing a temp-only body must keep validating server-side.
    val ranges: List<RangeConfigJson>? = null,
    // The roster: every base (with or without packs) and every pack the phone still has. The
    // server lists the bases and hides a pack that is gone from here and has stopped reporting.
    val roster: RosterJson? = null,
)

@Serializable
data class RosterGroupJson(val id: String, val name: String)

@Serializable
data class RosterJson(
    val groups: List<RosterGroupJson>,
    val batteries: List<String>,
    /** The daily-driver base's id (it follows the chair being driven), so the WebUI follows it too. */
    val daily_driver: String? = null,
)

/** One pack's learned discharge-range bands, riding the one-way config push (latest-wins). */
@Serializable
data class RangeConfigJson(
    val address: String,
    val wh_per_day_lo: Float, val wh_per_day_hi: Float,
    val active_w_lo: Float, val active_w_hi: Float,
    val wh_per_mile_lo: Float, val wh_per_mile_hi: Float,
    val learned_days: Int,
    val updated_at_ms: Long,
)
