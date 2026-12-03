package dev.joely.bmsmon.model

/** One access point from a Wi-Fi scan: its SSID, signal (dBm) and how old the sighting is. */
data class SeenAp(val ssid: String, val rssi: Int, val ageMs: Long)
