package dev.joely.bmsmon.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import dev.joely.bmsmon.model.EstSource
import dev.joely.bmsmon.model.SocEstimate

class CloudJsonTest {
    @Test fun config_builds_endpoints_trimming_slash() {
        val c = CloudConfig("https://bmsmon.covert.life/")
        assertEquals("https://bmsmon.covert.life/api/v1/ingest", c.ingestUrl)
        assertEquals("https://bmsmon.covert.life/api/v1/enroll", c.enrollUrl)
    }

    @Test fun sampleJson_emits_server_field_names() {
        val s = CloudJson.sampleJson(
            tsMs = 1719686400000, address = "C8:47:80:15:67:44", advertisedName = "R-12100",
            alias = "2012 · A", groupId = "2012", state = "Discharging", soc = 87f, currentA = -2.5f,
            powerW = 127.5f, voltageV = 51f, tempC = 25f, mosfetTempC = 28, soh = 98,
            fullChargeAh = 100f, remainingAh = 87.5f, cycles = 342, cellMinV = 3.17f, cellMaxV = 3.19f,
            regen = false, linkEvent = null)
        assertTrue(s.contains("\"ts_ms\":1719686400000"))
        assertTrue(s.contains("\"current_a\":-2.5"))
        assertTrue(s.contains("\"group_id\":\"2012\""))
        assertTrue(!s.contains("\"link_event\""))   // explicitNulls=false drops nulls
    }

    @Test fun encodeBatch_wraps_rows() {
        val body = CloudJson.encodeBatch(7, listOf("""{"ts_ms":1,"address":"A"}"""))
        val str = String(body)
        assertEquals("""{"batch_seq":7,"samples":[{"ts_ms":1,"address":"A"}]}""", str)
    }

    private val phone = PhonePowerJson(
        level = 42, plugged = 4, charge_mah = 1234, fault = true, fault_since_ms = 1_700_000_000_000L,
        at_ms = 1_700_000_060_000L,
    )

    @Test fun encodeBatch_carries_the_phone_block_on_live_batches() {
        val str = String(CloudJson.encodeBatch(0, listOf("""{"ts_ms":1,"address":"A"}"""), phone))
        assertEquals(
            """{"batch_seq":0,"samples":[{"ts_ms":1,"address":"A"}],"phone":{"level":42,"plugged":4,""" +
                """"charge_mah":1234,"fault":true,"fault_since_ms":1700000000000,"at_ms":1700000060000}}""",
            str,
        )
    }

    @Test fun encodeBatch_never_carries_the_phone_block_on_resync_or_import_batches() {
        val str = String(CloudJson.encodeBatch(-1, listOf("""{"ts_ms":1,"address":"A"}"""), phone))
        assertEquals("""{"batch_seq":-1,"samples":[{"ts_ms":1,"address":"A"}]}""", str)
    }

    @Test fun encodeBatch_without_a_snapshot_is_unchanged() {
        val str = String(CloudJson.encodeBatch(3, emptyList(), null))
        assertEquals("""{"batch_seq":3,"samples":[]}""", str)
    }

    @Test fun phone_block_omits_null_counter_and_fault_since() {
        val str = String(CloudJson.encodeBatch(1, emptyList(), phone.copy(charge_mah = null, fault = false, fault_since_ms = null)))
        assertTrue(!str.contains("charge_mah") && !str.contains("fault_since_ms"))
        assertTrue(str.contains(""""fault":false"""))
    }

    @Test fun sampleJson_includes_gps_when_present() {
        val s = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = null, soc = null, currentA = null, powerW = null, voltageV = null, tempC = null,
            mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            lat = 41.8781, lon = -87.6298, gpsAccuracyM = 7.5f)
        assertTrue(s.contains("\"lat\":41.8781"))
        assertTrue(s.contains("\"lon\":-87.6298"))
        assertTrue(s.contains("\"gps_accuracy_m\":7.5"))
    }

    @Test fun sampleJsonCarriesEstimate() {
        fun row(estSoc: Float? = null, estAh: Float? = null, estSource: String? = null) = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = "Idle", soc = 99f, currentA = 0f, powerW = 0f, voltageV = 13.3f, tempC = 20f,
            mosfetTempC = null, soh = null, fullChargeAh = 105f, remainingAh = 113.1f, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            estSoc = estSoc, estRemainingAh = estAh, estSource = estSource)
        val s = row(92f, 96.84f, "counter")
        assertTrue(s, s.contains("\"est_soc\":92.0"))
        assertTrue(s, s.contains("\"est_remaining_ah\":96.84"))
        assertTrue(s, s.contains("\"est_source\":\"counter\""))
        // The raw BMS values ride beside it, untouched.
        assertTrue(s, s.contains("\"soc\":99.0"))
        assertTrue(s, s.contains("\"remaining_ah\":113.1"))
        // Not passed: omitted entirely (explicitNulls = false).
        val none = row()
        assertFalse(none, none.contains("est_"))
        // A non-finite estimate is dropped like any other non-finite float, never thrown.
        val nan = row(Float.NaN, Float.POSITIVE_INFINITY, "voltage")
        assertFalse(nan, nan.contains("est_soc") || nan.contains("est_remaining_ah"))
    }

    @Test fun estWireCarriesOnlyARealCorrection() {
        val counter = estWire(SocEstimate(92f, 96.84f, EstSource.COUNTER))
        assertEquals(EstWire(92f, 96.84f, "counter"), counter)
        assertEquals("voltage", estWire(SocEstimate(60f, 63f, EstSource.VOLTAGE))?.source)
        // No correction (source null) means the estimate IS the BMS reading: nothing on the wire.
        assertNull(estWire(SocEstimate(99f, 113.1f, null)))
        assertNull(estWire(null))
    }

    @Test fun sampleJson_sanitizes_non_finite_floats_without_throwing() {
        // kotlinx JSON forbids NaN/Infinity; a garbage reading must not kill the poll path.
        val s = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = "Charging", soc = Float.NaN, currentA = 1.2f,
            powerW = Float.POSITIVE_INFINITY, voltageV = 13.2f, tempC = Float.NEGATIVE_INFINITY,
            mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            lat = Double.NaN, lon = -87.6298, gpsAccuracyM = null, etaFullMin = Float.NaN)
        // Non-finite fields are dropped (mapped to null; explicitNulls=false omits them)…
        assertTrue(!s.contains("\"soc\""))
        assertTrue(!s.contains("\"power_w\""))
        assertTrue(!s.contains("\"temp_c\""))
        assertTrue(!s.contains("\"lat\""))
        assertTrue(!s.contains("\"eta_full_min\""))
        // …while finite fields survive untouched.
        assertTrue(s.contains("\"current_a\":1.2"))
        assertTrue(s.contains("\"voltage_v\":13.2"))
        assertTrue(s.contains("\"lon\":-87.6298"))
    }

    @Test fun tempConfig_includes_profile_envelope_fields() {
        // WEB-6c: the config push carries the profile's fixed envelope so the web mirror renders
        // the exact cutoffs / charge-lock points the phone alerts on (server fields optional).
        val s = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),          // Redodo defaults 5/45/-12/53
            env = dev.joely.bmsmon.model.TempEnvelope(),          // Redodo defaults -20/60/0/5/50
            unit = "F", updatedAtMs = 123L,
        )
        assertTrue(s.contains("\"profile_id\":\"redodo-beken-12v100\""))
        assertTrue(s.contains("\"cold_crit_c\":-12"))
        assertTrue(s.contains("\"cutoff_cold_c\":-20"))
        assertTrue(s.contains("\"cutoff_hot_c\":60"))
        assertTrue(s.contains("\"charge_lock_cold_c\":0"))
        assertTrue(s.contains("\"charge_lock_hot_c\":50"))
        assertTrue(s.contains("\"charge_resume_cold_c\":5"))
        assertTrue(s.contains("\"unit\":\"F\""))
        assertTrue(s.contains("\"updated_at_ms\":123"))
    }

    private fun phoneCfg(pa: dev.joely.bmsmon.model.PhoneAlertLocal?) = CloudJson.encodeTempConfig(
        profileId = "p", t = dev.joely.bmsmon.model.TempThresholds(), env = dev.joely.bmsmon.model.TempEnvelope(),
        unit = "C", updatedAtMs = 1L, phoneAlert = pa,
    )

    @Test fun tempConfig_carries_a_dirty_phone_alert_pick_only() {
        val pa = dev.joely.bmsmon.model.PhoneAlertLocal(40, known = true, changedMs = 777L, dirty = true)
        val s = phoneCfg(pa)
        assertTrue(s.contains("\"phone_low_pct\":40"))
        assertTrue(s.contains("\"phone_low_pct_changed_ms\":777"))
        for (none in listOf(null, pa.copy(dirty = false), pa.copy(known = false))) {
            val t = phoneCfg(none)
            assertFalse(t.contains("phone_low_pct"))
        }
    }

    @Test fun tempConfig_sends_off_as_an_explicit_null() {
        val s = phoneCfg(dev.joely.bmsmon.model.PhoneAlertLocal(null, known = true, changedMs = 5L, dirty = true))
        assertTrue(s.contains("\"phone_low_pct\":null"))
        assertTrue(s.contains("\"phone_low_pct_changed_ms\":5"))
        assertEquals(
            dev.joely.bmsmon.model.PhoneAlertSent(null, 5L),
            dev.joely.bmsmon.model.sentPhoneAlert(s),
        )
    }

    // UI-19: seize_soc now carries the seize's own level instead of the ladder top; the wire shape
    // is unchanged — an int, alongside the alerts_on flag, both present on every capacity push.
    @Test fun tempConfig_carries_seize_level_and_alerts_on() {
        val s = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(),
            unit = "F", updatedAtMs = 123L, seizeSoc = 20, alertsOn = false,
        )
        assertTrue(s.contains("\"seize_soc\":20"))
        assertTrue(s.contains("\"alerts_on\":false"))
    }

    @Test fun tempConfig_includes_ranges_when_present() {
        val s = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(),
            unit = "F", updatedAtMs = 123L,
            ranges = mapOf(
                "C8:47:80:15:25:01" to dev.joely.bmsmon.model.RangeParams(
                    whPerDay = dev.joely.bmsmon.model.Band(78f, 182f),
                    activeW = dev.joely.bmsmon.model.Band(52.5f, 97.5f),
                    whPerMile = dev.joely.bmsmon.model.Band(15f, 25f),
                    learnedDays = 6, updatedMs = 456L,
                ),
            ),
        )
        assertTrue(s.contains("\"address\":\"C8:47:80:15:25:01\""))
        assertTrue(s.contains("\"wh_per_day_lo\":78.0"))
        assertTrue(s.contains("\"wh_per_day_hi\":182.0"))
        assertTrue(s.contains("\"active_w_lo\":52.5"))
        assertTrue(s.contains("\"active_w_hi\":97.5"))
        assertTrue(s.contains("\"wh_per_mile_lo\":15.0"))
        assertTrue(s.contains("\"wh_per_mile_hi\":25.0"))
        assertTrue(s.contains("\"learned_days\":6"))
        assertTrue(s.contains("\"updated_at_ms\":456"))
    }

    @Test fun tempConfig_omits_ranges_when_null_or_empty() {
        val s1 = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(),
            unit = "F", updatedAtMs = 123L,
        )
        assertTrue(!s1.contains("\"ranges\""))
        val s2 = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(),
            unit = "F", updatedAtMs = 123L,
            ranges = emptyMap(),
        )
        assertTrue(!s2.contains("\"ranges\""))
    }

    @Test fun sampleJson_omits_gps_when_null() {
        val s = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = null, soc = null, currentA = null, powerW = null, voltageV = null, tempC = null,
            mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null)
        assertTrue(!s.contains("\"lat\""))
        assertTrue(!s.contains("\"lon\""))
        assertTrue(!s.contains("\"gps_accuracy_m\""))
    }

    @Test fun sampleJson_rounds_gps_for_upload() {
        // Upload-path GPS rounding (bandwidth): 6 dp ≈ 0.11 m (real accuracy is 8–15 m), accuracy
        // to 1 dp. Local Room logging keeps full precision — only the cloud payload is rounded.
        val s = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = null, soc = null, currentA = null, powerW = null, voltageV = null, tempC = null,
            mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            lat = 41.88183209876543, lon = -87.62317701234567, gpsAccuracyM = 12.3456f)
        assertTrue(s.contains("\"lat\":41.881832"))
        assertTrue(!s.contains("41.8818320"))          // full-precision tail must be gone
        assertTrue(s.contains("\"lon\":-87.623177"))
        assertTrue(!s.contains("-87.6231770"))
        assertTrue(s.contains("\"gps_accuracy_m\":12.3"))
        assertTrue(!s.contains("12.3456"))
    }

    @Test fun roundCoord_is_plain_decimal_rounding_to_6_places() {
        assertEquals(41.881832, CloudJson.roundCoord(41.88183209876543), 0.0)
        assertEquals(-87.623177, CloudJson.roundCoord(-87.62317701234567), 0.0)
        assertEquals(41.8781, CloudJson.roundCoord(41.8781), 0.0)   // already short: unchanged
        assertEquals(0.0, CloudJson.roundCoord(0.0), 0.0)
    }

    @Test fun roundAccuracy_is_plain_decimal_rounding_to_1_place() {
        assertEquals(12.3f, CloudJson.roundAccuracy(12.3456f), 0f)
        assertEquals(7.5f, CloudJson.roundAccuracy(7.5f), 0f)
        assertEquals(0.1f, CloudJson.roundAccuracy(0.06f), 0f)
    }

    @Test fun sampleJson_includes_cells_when_present() {
        val js = CloudJson.sampleJson(
            1L, "AA", null, null, null, "Discharging", 88f, -4f, -51f, 13.2f, 24f,
            null, 99, 100f, 88f, 12, 3.31f, 3.34f, false, null,
            cells = listOf(3.32f, 3.31f, 3.34f, 3.33f),
        )
        assertTrue(js.contains("\"cells\":[3.32,3.31,3.34,3.33]"))
    }

    @Test fun sampleJson_omits_cells_when_null() {
        val js = CloudJson.sampleJson(
            1L, "AA", null, null, null, "Idle", 88f, 0f, 0f, 13.2f, 24f,
            null, 99, 100f, 88f, 12, 3.31f, 3.34f, false, null,
        )
        assertTrue(!js.contains("\"cells\""))
    }

    @Test fun motionFieldsAreEncodedWhenPresent() {
        val s = CloudJson.sampleJson(
            tsMs = 1_700_000_000_000L, address = "AA:BB", advertisedName = null, alias = null,
            groupId = null, state = "Idle", soc = 50f, currentA = 0f, powerW = 0f, voltageV = 13.2f,
            tempC = 25f, mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null,
            cycles = null, cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            motionActivity = "IN_VEHICLE", motionConfidence = 90, motionStill = false, motionAtMs = 1_700_000_000_123L,
        )
        assertTrue(s.contains("\"motion_activity\":\"IN_VEHICLE\""))
        assertTrue(s.contains("\"motion_confidence\":90"))
        assertTrue(s.contains("\"motion_still\":false"))
        assertTrue(s.contains("\"motion_at_ms\":1700000000123"))
    }

    // The omission is what makes this free when motion sensing is unavailable — assert it, do not
    // assume it. `explicitNulls = false` should drop the keys entirely rather than emit nulls.
    @Test fun motionFieldsAreOmittedEntirelyWhenAbsent() {
        val s = CloudJson.sampleJson(
            tsMs = 1_700_000_000_000L, address = "AA:BB", advertisedName = null, alias = null,
            groupId = null, state = "Idle", soc = 50f, currentA = 0f, powerW = 0f, voltageV = 13.2f,
            tempC = 25f, mosfetTempC = null, soh = null, fullChargeAh = null, remainingAh = null,
            cycles = null, cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
        )
        assertFalse(s.contains("motion_activity"))
        assertFalse(s.contains("motion_confidence"))
        assertFalse(s.contains("motion_still"))
        assertFalse(s.contains("motion_at_ms"))
    }

    // DATA-25: a pack whose learned band is non-finite is left out of the push; it never throws.
    @Test fun tempConfig_omits_a_pack_with_a_non_finite_band() {
        val good = dev.joely.bmsmon.model.RangeParams(
            whPerDay = dev.joely.bmsmon.model.Band(78f, 182f),
            activeW = dev.joely.bmsmon.model.Band(52.5f, 97.5f),
            whPerMile = dev.joely.bmsmon.model.Band(15f, 25f),
            learnedDays = 6, updatedMs = 456L,
        )
        val s = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(),
            unit = "F", updatedAtMs = 123L,
            ranges = mapOf(
                "C8:47:80:15:25:01" to good,
                "C8:47:80:15:07:DE" to good.copy(whPerMile = dev.joely.bmsmon.model.Band(Float.NaN, 25f)),
                "C8:47:80:15:62:1B" to good.copy(activeW = dev.joely.bmsmon.model.Band(1f, Float.POSITIVE_INFINITY)),
            ),
        )
        assertTrue(s.contains("C8:47:80:15:25:01"))
        assertFalse(s.contains("C8:47:80:15:07:DE"))
        assertFalse(s.contains("C8:47:80:15:62:1B"))
    }

    // The server lists the roster's bases (one with no pack is a base with no batteries) and
    // hides a pack the phone no longer has.
    @Test fun tempConfig_carries_the_roster() {
        val roster = dev.joely.bmsmon.model.Roster(
            groups = listOf(dev.joely.bmsmon.model.Group("2012", "2012"), dev.joely.bmsmon.model.Group("2024", "Spare \"24\"")),
            batteries = listOf(
                dev.joely.bmsmon.model.Battery("c8:47:80:15:67:44", "R-12100", "2012 · A", "2012"),
                dev.joely.bmsmon.model.Battery("C8:47:80:15:62:1B", "R-12100", "2012 · B", "2012"),
            ),
        )
        val s = CloudJson.encodeTempConfig(
            profileId = "p", t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(), unit = "F", updatedAtMs = 123L, roster = roster,
        )
        assertTrue(s, s.contains(
            "\"roster\":{\"groups\":[{\"id\":\"2012\",\"name\":\"2012\"},{\"id\":\"2024\",\"name\":\"Spare \\\"24\\\"\"}]," +
                "\"batteries\":[\"C8:47:80:15:67:44\",\"C8:47:80:15:62:1B\"]}"))
    }

    @Test fun tempConfig_without_a_roster_has_no_roster_key() {
        val s = CloudJson.encodeTempConfig(
            profileId = "p", t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(), unit = "F", updatedAtMs = 123L,
        )
        assertTrue(s, !s.contains("roster"))
    }

    @Test fun sampleJsonCarriesTheRechargeByDate() {
        fun row(by: Long?) = CloudJson.sampleJson(
            tsMs = 1L, address = "A", advertisedName = null, alias = null, groupId = null,
            state = "Idle", soc = 99f, currentA = 0f, powerW = 0f, voltageV = 13.3f, tempC = 20f,
            mosfetTempC = null, soh = null, fullChargeAh = 105f, remainingAh = 104.9f, cycles = null,
            cellMinV = null, cellMaxV = null, regen = false, linkEvent = null,
            rechargeByMs = by)
        val s = row(1_800_000_000_000L)
        assertTrue(s, s.contains("\"recharge_by_ms\":1800000000000"))
        // The daily driver, a charging pack: omitted entirely.
        assertFalse(row(null), row(null).contains("recharge_by"))
    }

    @Test fun theRosterNamesTheDailyDriver() {
        fun cfg(daily: String?) = CloudJson.encodeTempConfig(
            profileId = "redodo-beken-12v100",
            t = dev.joely.bmsmon.model.TempThresholds(),
            env = dev.joely.bmsmon.model.TempEnvelope(), unit = "F", updatedAtMs = 123L,
            roster = dev.joely.bmsmon.model.DEFAULT_ROSTER, dailyDriverId = daily,
        )
        assertTrue(cfg("2016"), cfg("2016").contains("\"daily_driver\":\"2016\""))
        assertFalse(cfg(null), cfg(null).contains("daily_driver"))
    }
}
