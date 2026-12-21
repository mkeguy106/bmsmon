export interface Sample {
  address: string; ts_ms: number; state?: string | null;
  soc?: number | null; current_a?: number | null; power_w?: number | null;
  voltage_v?: number | null; temp_c?: number | null; soh?: number | null;
  cycles?: number | null; regen?: boolean; link_event?: string | null;
  full_charge_ah?: number | null; remaining_ah?: number | null;
  lat?: number | null; lon?: number | null; gps_accuracy_m?: number | null;
  /** Minutes to full; 0 = estimated full, the charger still delivering ("finishing"). */
  eta_full_min?: number | null;
  cell_min_v?: number | null; cell_max_v?: number | null; mosfet_temp_c?: number | null;
  cells?: number[] | null;
  /** Our estimated state of charge, from the server (null/absent: no correction applies). */
  est_soc?: number | null; est_remaining_ah?: number | null;
  est_source?: "counter" | "voltage" | null;
  /** When a parked pack should be recharged (epoch ms), worked out by the phone. Null/absent
   *  for the daily driver's packs and while charging. */
  recharge_by_ms?: number | null;
  /** Decode-internal (applyEstimate), never on the wire: the BMS's own reading, which `soc` /
   *  `remaining_ah` no longer carry once the estimate is swapped in. */
  bms_soc?: number | null; bms_remaining_ah?: number | null;
}
export type FleetItem = Sample & {
  alias?: string | null; group_id?: string | null;
  /** Store-internal (store.ts), never on the wire: the time of the newest BLE link event,
   *  kept only while that event is newer than the newest telemetry (ts_ms). */
  link_ts_ms?: number | null;
};
export interface DeviceRow {
  id: string; install_uuid: string; label?: string | null;
  last_seen_at?: string | null; revoked: boolean;
}
