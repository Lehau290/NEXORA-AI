package com.nexora.mipu

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * High-Accuracy Real-Time Location & Local Weather Engine (Realme C53 & Xiaomi Redmi Pad 2 9.7):
 * - Races FUSED_PROVIDER (Android 12+) + GPS_PROVIDER + NETWORK_PROVIDER simultaneously (up to 7.5s)
 *   and selects the freshest, highest-accuracy fix (in meters)!
 * - Keeps a zero-battery PASSIVE_PROVIDER listener active so GPS stays instantly fresh whenever any app uses Maps/Grab/Zalo.
 * - Supports explicit Voice/Manual Location Pinning ("Tôi đang ở ...") AND GPS-off detection so Mipu NEVER reports a wrong ISP gateway city silently!
 * - Street/Ward/District/City Vietnamese reverse geocoding (API 33+ Geocoder + Nominatim zoom=18).
 */
class MipuLocationWeather(private val context: Context) {

    companion object {
        private const val PREF_LOC = "mipu_location_prefs"
        private const val KEY_PIN_LAT = "pin_lat"
        private const val KEY_PIN_LON = "pin_lon"
        private const val KEY_PIN_ADDR = "pin_addr"
        private const val KEY_PIN_CITY = "pin_city"
        private const val KEY_LAST_LAT = "last_lat"
        private const val KEY_LAST_LON = "last_lon"
        private const val KEY_LAST_ADDR = "last_addr"
        private const val KEY_LAST_CITY = "last_city"
        private const val KEY_LAST_ACC = "last_acc"
        private const val KEY_LAST_TIME = "last_time"
    }

    data class LiveLocation(
        val lat: Double,
        val lon: Double,
        val displayAddress: String,
        val shortCity: String,
        val source: String, // "GPS" | "Fused GPS" | "Wi-Fi/Mạng" | "Đã ghim" | "IP"
        val accuracyMeters: Int,
        val updatedAtMs: Long,
        val gpsSwitchOff: Boolean = false
    )

    data class WeatherSnapshot(
        val locationLabel: String,
        val tempC: Int,
        val feelsLikeC: Int,
        val humidity: Int,
        val windKmh: Int,
        val rainChance: Int,
        val tempMinC: Int,
        val tempMaxC: Int,
        val descriptionVi: String,
        val icon: String
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var cachedLocation: LiveLocation? = null
    @Volatile private var cachedWeather: Pair<Long, WeatherSnapshot>? = null
    @Volatile private var passiveListener: LocationListener? = null
    @Volatile private var latestPassiveFix: Location? = null

    private fun prefs() = context.getSharedPreferences(PREF_LOC, Context.MODE_PRIVATE)

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun isDeviceLocationEnabled(): Boolean {
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                lm.isLocationEnabled
            } else {
                lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }
        } catch (_: Exception) { true }
    }

    /** Start a zero-battery passive listener so Mipu immediately gets every GPS fix obtained by the phone! */
    @SuppressLint("MissingPermission")
    fun startPassiveUpdates() {
        if (!hasLocationPermission() || passiveListener != null) return
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                val prev = latestPassiveFix
                if (prev == null || location.time > prev.time || location.accuracy < prev.accuracy) {
                    latestPassiveFix = location
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
        }
        mainHandler.post {
            try {
                if (lm.allProviders.contains(LocationManager.PASSIVE_PROVIDER)) {
                    lm.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 60_000L, 50f, listener, Looper.getMainLooper())
                    passiveListener = listener
                }
            } catch (_: Exception) {}
        }
    }

    fun stopPassiveUpdates() {
        val l = passiveListener ?: return
        passiveListener = null
        mainHandler.post {
            try {
                val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
                lm.removeUpdates(l)
            } catch (_: Exception) {}
        }
    }

    private data class GeoPinResult(
        val lat: Double,
        val lon: Double,
        val displayAddr: String,
        val shortCity: String
    )

    /** Save a user-specified exact place ("Tôi đang ở Quận 7, TP.HCM" / "Tôi ở Biên Hòa, Đồng Nai"). */
    fun pinCustomLocationByName(placeQuery: String): LiveLocation? {
        val q = placeQuery.trim(' ', '.', ',', '!', '?')
        if (q.length < 2) return null
        val geo = forwardGeocodeVietnamese(q) ?: return null
        val (lat, lon, displayAddr, shortCity) = geo
        prefs().edit()
            .putString(KEY_PIN_LAT, lat.toString())
            .putString(KEY_PIN_LON, lon.toString())
            .putString(KEY_PIN_ADDR, displayAddr)
            .putString(KEY_PIN_CITY, shortCity)
            .apply()
        val live = LiveLocation(lat, lon, displayAddr, shortCity, "Đã ghim", 0, System.currentTimeMillis())
        cachedLocation = live
        cachedWeather = null
        MipuStateBus.currentLocationText = "📍 $displayAddr (Đã ghim)"
        MipuStateBus.notifyChanged()
        return live
    }

    fun clearPinnedLocation() {
        prefs().edit()
            .remove(KEY_PIN_LAT).remove(KEY_PIN_LON)
            .remove(KEY_PIN_ADDR).remove(KEY_PIN_CITY)
            .apply()
        cachedLocation = null
        cachedWeather = null
    }

    private fun getPinnedLocation(): LiveLocation? {
        val p = prefs()
        val latS = p.getString(KEY_PIN_LAT, null) ?: return null
        val lonS = p.getString(KEY_PIN_LON, null) ?: return null
        val lat = latS.toDoubleOrNull() ?: return null
        val lon = lonS.toDoubleOrNull() ?: return null
        val addr = p.getString(KEY_PIN_ADDR, "") ?: ""
        val city = p.getString(KEY_PIN_CITY, addr) ?: addr
        return LiveLocation(lat, lon, addr, city, "Đã ghim", 0, System.currentTimeMillis())
    }

    private fun saveLastRealGps(loc: LiveLocation) {
        if (loc.source == "IP") return
        prefs().edit()
            .putString(KEY_LAST_LAT, loc.lat.toString())
            .putString(KEY_LAST_LON, loc.lon.toString())
            .putString(KEY_LAST_ADDR, loc.displayAddress)
            .putString(KEY_LAST_CITY, loc.shortCity)
            .putInt(KEY_LAST_ACC, loc.accuracyMeters)
            .putLong(KEY_LAST_TIME, loc.updatedAtMs)
            .apply()
    }

    private fun loadLastRealGps(): LiveLocation? {
        val p = prefs()
        val lat = p.getString(KEY_LAST_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = p.getString(KEY_LAST_LON, null)?.toDoubleOrNull() ?: return null
        val addr = p.getString(KEY_LAST_ADDR, null) ?: return null
        val city = p.getString(KEY_LAST_CITY, addr) ?: addr
        val acc = p.getInt(KEY_LAST_ACC, 50)
        val ts = p.getLong(KEY_LAST_TIME, 0L)
        return LiveLocation(lat, lon, addr, city, "GPS gần nhất", acc, ts)
    }

    private fun pickBetterFix(a: Location?, b: Location?): Location? {
        if (a == null) return b
        if (b == null) return a
        val timeDelta = b.time - a.time
        if (timeDelta > 120_000L) return b
        if (timeDelta < -120_000L) return a
        return if (b.accuracy <= a.accuracy) b else a
    }

    /** Get the MOST ACCURATE real-time phone location (Multi-Provider Fused/GPS/Network -> Pinned -> Last GPS -> IP). */
    @SuppressLint("MissingPermission")
    fun getCurrentLocation(forceRefresh: Boolean = false, preferGpsOverPin: Boolean = false): LiveLocation? {
        val now = System.currentTimeMillis()
        if (!preferGpsOverPin) {
            val pinned = getPinnedLocation()
            if (pinned != null) {
                cachedLocation = pinned
                MipuStateBus.currentLocationText = "📍 ${pinned.shortCity} (Đã ghim)"
                MipuStateBus.notifyChanged()
                return pinned
            }
        }

        val prev = cachedLocation
        if (!forceRefresh && prev != null && prev.source != "IP" && (now - prev.updatedAtMs) < 5 * 60_000L) {
            return prev
        }

        val gpsEnabled = isDeviceLocationEnabled()
        var bestFix: Location? = latestPassiveFix

        if (hasLocationPermission() && gpsEnabled) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
                add(LocationManager.GPS_PROVIDER)
                add(LocationManager.NETWORK_PROVIDER)
                add(LocationManager.PASSIVE_PROVIDER)
            }
            for (p in providers) {
                try {
                    if (lm.allProviders.contains(p)) {
                        val l = lm.getLastKnownLocation(p)
                        if (l != null) bestFix = pickBetterFix(bestFix, l)
                    }
                } catch (_: Exception) {}
            }

            // Always request a fresh multi-provider fix when forced, stale (> 3 min), or inaccurate (> 120m)!
            val needsFresh = forceRefresh || bestFix == null || (now - bestFix.time) > 3 * 60_000L || bestFix.accuracy > 120f
            if (needsFresh) {
                val fresh = requestMultiProviderFreshFix(lm)
                if (fresh != null) bestFix = pickBetterFix(bestFix, fresh)
            }
        }

        if (bestFix != null) {
            if (preferGpsOverPin) {
                prefs().edit()
                    .remove(KEY_PIN_LAT).remove(KEY_PIN_LON)
                    .remove(KEY_PIN_ADDR).remove(KEY_PIN_CITY)
                    .apply()
            }
            val srcLabel = when (bestFix.provider) {
                LocationManager.GPS_PROVIDER -> "GPS"
                "fused" -> "GPS+Wi-Fi"
                LocationManager.NETWORK_PROVIDER -> "Wi-Fi/Mạng"
                else -> "GPS"
            }
            val (fullAddr, shortCity) = reverseGeocodeVietnamese(bestFix.latitude, bestFix.longitude, null)
            val live = LiveLocation(
                lat = bestFix.latitude,
                lon = bestFix.longitude,
                displayAddress = fullAddr,
                shortCity = shortCity,
                source = srcLabel,
                accuracyMeters = bestFix.accuracy.roundToInt(),
                updatedAtMs = System.currentTimeMillis(),
                gpsSwitchOff = !gpsEnabled
            )
            cachedLocation = live
            saveLastRealGps(live)
            val accSuffix = if (live.accuracyMeters in 1..500) " ±${live.accuracyMeters}m" else ""
            MipuStateBus.currentLocationText = "📍 ${live.displayAddress} ($srcLabel$accSuffix)"
            MipuStateBus.notifyChanged()
            return live
        }

        // If GPS switch is off or indoors with no fix yet, prefer previously confirmed real GPS over wrong ISP IP!
        loadLastRealGps()?.let { lastGps ->
            val updated = lastGps.copy(gpsSwitchOff = !gpsEnabled)
            cachedLocation = updated
            MipuStateBus.currentLocationText = "📍 ${updated.displayAddress} (${if (!gpsEnabled) "Hãy bật GPS" else "GPS gần nhất"})"
            MipuStateBus.notifyChanged()
            return updated
        }

        // Last resort: IP geolocation (clearly labeled as approximate IP!)
        val ipGeo = fetchIpGeolocation()
        if (ipGeo != null) {
            val live = LiveLocation(
                lat = ipGeo.first,
                lon = ipGeo.second,
                displayAddress = ipGeo.third,
                shortCity = ipGeo.third,
                source = "IP",
                accuracyMeters = 50000,
                updatedAtMs = System.currentTimeMillis(),
                gpsSwitchOff = !gpsEnabled
            )
            cachedLocation = live
            MipuStateBus.currentLocationText = "📍 ${live.shortCity} (IP ước tính — bật GPS để chuẩn từng đường)"
            MipuStateBus.notifyChanged()
            return live
        }
        return prev
    }

    /** Race FUSED_PROVIDER + GPS_PROVIDER + NETWORK_PROVIDER simultaneously and pick the sharpest fix! */
    @SuppressLint("MissingPermission")
    private fun requestMultiProviderFreshFix(lm: LocationManager): Location? {
        val candidates = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && lm.allProviders.contains(LocationManager.FUSED_PROVIDER)) {
            candidates.add(LocationManager.FUSED_PROVIDER)
        }
        if (try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false }) {
            candidates.add(LocationManager.GPS_PROVIDER)
        }
        if (try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false }) {
            candidates.add(LocationManager.NETWORK_PROVIDER)
        }
        if (candidates.isEmpty()) return null

        val lock = Any()
        var best: Location? = null
        val latch = CountDownLatch(1)
        val activeListeners = ArrayList<LocationListener>()

        fun accept(loc: Location) {
            synchronized(lock) {
                if (best == null || loc.accuracy < best!!.accuracy) {
                    best = loc
                }
                // Stop waiting immediately once we have a crisp <= 45m fix!
                if (loc.accuracy <= 45f) {
                    latch.countDown()
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                for (prov in candidates) {
                    try {
                        lm.getCurrentLocation(prov, null, context.mainExecutor) { loc ->
                            if (loc != null) accept(loc)
                        }
                    } catch (_: Exception) {}
                }
                latch.await(6500, TimeUnit.MILLISECONDS)
            } else {
                mainHandler.post {
                    for (prov in candidates) {
                        try {
                            val l = object : LocationListener {
                                override fun onLocationChanged(location: Location) { accept(location) }
                                @Deprecated("Deprecated in Java")
                                override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                            }
                            activeListeners.add(l)
                            lm.requestLocationUpdates(prov, 500L, 0f, l, Looper.getMainLooper())
                        } catch (_: Exception) {}
                    }
                }
                latch.await(6500, TimeUnit.MILLISECONDS)
                mainHandler.post {
                    for (l in activeListeners) {
                        try { lm.removeUpdates(l) } catch (_: Exception) {}
                    }
                }
            }
        } catch (_: Exception) {}
        return best
    }

    private fun forwardGeocodeVietnamese(place: String): GeoPinResult? {
        // Tier 1: Photon OSM (works cleanly on Vietnamese ISPs + full ward/district/province queries)
        run {
            var conn1: HttpURLConnection? = null
            try {
                val url = URL("https://photon.komoot.io/api/?q=${URLEncoder.encode("$place, Vietnam", "UTF-8")}&limit=3")
                val c = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500; readTimeout = 5000
                    setRequestProperty("User-Agent", "NEXORA-MipuAI/1.8")
                }
                conn1 = c
                if (c.responseCode == 200) {
                    val body = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val feats = JSONObject(body).optJSONArray("features")
                    if (feats != null && feats.length() > 0) {
                        var chosen = feats.getJSONObject(0)
                        for (i in 0 until feats.length()) {
                            val f = feats.getJSONObject(i)
                            if (f.optJSONObject("properties")?.optString("countrycode", "").equals("VN", true)) {
                                chosen = f
                                break
                            }
                        }
                        val coords = chosen.optJSONObject("geometry")?.optJSONArray("coordinates")
                        val props = chosen.optJSONObject("properties")
                        if (coords != null && coords.length() >= 2) {
                            val lon = coords.getDouble(0)
                            val lat = coords.getDouble(1)
                            val rawParts = listOf(
                                props?.optString("name", "") ?: "",
                                props?.optString("district", "") ?: "",
                                props?.optString("locality", "") ?: "",
                                props?.optString("city", "") ?: "",
                                props?.optString("county", "") ?: "",
                                props?.optString("state", "") ?: ""
                            )
                            val parts = ArrayList<String>()
                            for (p in rawParts) {
                                val s = p.trim()
                                if (s.isEmpty()) continue
                                val sl = s.lowercase()
                                if (parts.any { ex -> val el = ex.lowercase(); sl == el || sl.contains(el) || el.contains(sl) }) continue
                                parts.add(s)
                            }
                            val full = parts.take(3).joinToString(", ").ifEmpty { place }
                            val shortCity = parts.takeLast(2).joinToString(", ").ifEmpty { full }
                            return GeoPinResult(lat, lon, full, shortCity)
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn1?.disconnect() } catch (_: Exception) {}
            }
        }

        // Tier 2: Open-Meteo Geocoding (ultra-reliable across all Vietnamese ISPs)
        val omQueries = buildList {
            add(place)
            if (place.contains(",")) add(place.substringBefore(",").trim())
        }
        for (cand in omQueries) {
            if (cand.length < 2) continue
            var conn2: HttpURLConnection? = null
            try {
                val url = URL("https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(cand, "UTF-8")}&count=5&language=vi&format=json")
                val c = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500; readTimeout = 5000
                    setRequestProperty("User-Agent", "NEXORA-MipuAI/1.8")
                }
                conn2 = c
                if (c.responseCode == 200) {
                    val res = JSONObject(BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() }).optJSONArray("results")
                    if (res != null && res.length() > 0) {
                        var chosen = res.getJSONObject(0)
                        for (i in 0 until res.length()) {
                            val item = res.getJSONObject(i)
                            if (item.optString("country_code", "").equals("VN", true)) {
                                chosen = item
                                break
                            }
                        }
                        val lat = chosen.getDouble("latitude")
                        val lon = chosen.getDouble("longitude")
                        val parts = listOf(
                            chosen.optString("name", ""),
                            chosen.optString("admin2", ""),
                            chosen.optString("admin1", "")
                        ).filter { it.isNotBlank() }.distinct()
                        val full = parts.joinToString(", ").ifEmpty { place }
                        val shortCity = parts.takeLast(2).joinToString(", ").ifEmpty { full }
                        return GeoPinResult(lat, lon, full, shortCity)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn2?.disconnect() } catch (_: Exception) {}
            }
        }

        // Tier 3: Nominatim OSM fallback
        var conn3: HttpURLConnection? = null
        try {
            val url = URL("https://nominatim.openstreetmap.org/search?format=jsonv2&q=${URLEncoder.encode("$place, Vietnam", "UTF-8")}&limit=1&addressdetails=1&accept-language=vi")
            val c = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500; readTimeout = 5000
                setRequestProperty("User-Agent", "NEXORA-MipuAI/1.8")
            }
            conn3 = c
            if (c.responseCode == 200) {
                val arr = org.json.JSONArray(BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() })
                if (arr.length() > 0) {
                    val top = arr.getJSONObject(0)
                    val lat = top.getDouble("lat")
                    val lon = top.getDouble("lon")
                    val (fullAddr, shortCity) = formatNominatimAddress(top.optJSONObject("address"), place)
                    return GeoPinResult(lat, lon, fullAddr, shortCity)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { conn3?.disconnect() } catch (_: Exception) {}
        }
        return null
    }

    private fun formatNominatimAddress(addr: JSONObject?, fallback: String): Pair<String, String> {
        if (addr == null) return Pair(fallback, fallback)
        val road = addr.optString("road", "")
        val ward = addr.optString("suburb", addr.optString("quarter", addr.optString("village", addr.optString("neighbourhood", ""))))
        val dist = addr.optString("city_district", addr.optString("county", addr.optString("town", addr.optString("district", ""))))
        val city = addr.optString("city", addr.optString("state", addr.optString("province", "")))
        val full = listOf(road, ward, dist, city).filter { it.isNotBlank() }.distinct().joinToString(", ")
        val shortCity = listOf(ward, dist, city).filter { it.isNotBlank() }.distinct().takeLast(2).joinToString(", ")
        return Pair(full.ifEmpty { fallback }, shortCity.ifEmpty { full.ifEmpty { fallback } })
    }

    private fun fetchIpGeolocation(): Triple<Double, Double, String>? {
        val endpoints = listOf("https://ipwho.is/", "https://ipapi.co/json/")
        for (u in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500; readTimeout = 5000
                    setRequestProperty("User-Agent", "MipuAI/1.8")
                }
                if (conn.responseCode == 200) {
                    val j = JSONObject(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() })
                    val lat = j.optDouble("latitude", Double.NaN)
                    val lon = j.optDouble("longitude", Double.NaN)
                    val city = j.optString("city", "").trim()
                    val region = j.optString("region", "").trim()
                    val label = listOf(city, region).filter { it.isNotEmpty() }.distinct().joinToString(", ")
                    if (!lat.isNaN() && !lon.isNaN()) {
                        return Triple(lat, lon, label.ifEmpty { "Việt Nam" })
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
        return null
    }

    private fun reverseGeocodeVietnamese(lat: Double, lon: Double, fallbackCity: String?): Pair<String, String> {
        // 1. Native Android Geocoder (modern API 33+ listener + legacy fallback)
        try {
            if (Geocoder.isPresent()) {
                val geo = Geocoder(context, Locale("vi", "VN"))
                var firstAddr: Address? = null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val latch = CountDownLatch(1)
                    geo.getFromLocation(lat, lon, 1, object : Geocoder.GeocodeListener {
                        override fun onGeocode(addresses: MutableList<Address>) {
                            firstAddr = addresses.firstOrNull()
                            latch.countDown()
                        }
                        override fun onError(errorMessage: String?) { latch.countDown() }
                    })
                    latch.await(3500, TimeUnit.MILLISECONDS)
                } else {
                    @Suppress("DEPRECATION")
                    firstAddr = geo.getFromLocation(lat, lon, 1)?.firstOrNull()
                }
                if (firstAddr != null) {
                    val a = firstAddr!!
                    val parts = listOfNotNull(
                        a.thoroughfare?.takeIf { it.isNotBlank() },
                        a.subLocality?.takeIf { it.isNotBlank() },
                        a.subAdminArea?.takeIf { it.isNotBlank() },
                        a.adminArea?.takeIf { it.isNotBlank() }
                    ).distinct()
                    val full = parts.joinToString(", ")
                    val shortCity = listOfNotNull(
                        a.subAdminArea?.takeIf { it.isNotBlank() },
                        a.adminArea?.takeIf { it.isNotBlank() }
                    ).distinct().joinToString(", ").ifEmpty { a.locality ?: fallbackCity ?: "Việt Nam" }
                    if (full.isNotEmpty()) return Pair(full, shortCity)
                }
            }
        } catch (_: Exception) {}

        // 2. Fast & ISP-friendly BigDataCloud Reverse Geocode (works on every VN Wi-Fi/4G, up-to-date VN wards/provinces!)
        run {
            var bConn: HttpURLConnection? = null
            try {
                val url = URL("https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=$lat&longitude=$lon&localityLanguage=vi")
                val c = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4000; readTimeout = 4500
                    setRequestProperty("User-Agent", "NEXORA-MipuAI/1.8")
                }
                bConn = c
                if (c.responseCode == 200) {
                    val j = JSONObject(BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { it.readText() })
                    val parts = listOf(
                        j.optString("locality", "").trim(),
                        j.optString("city", "").trim(),
                        j.optString("principalSubdivision", "").trim()
                    ).filter { it.isNotEmpty() }.distinct()
                    if (parts.isNotEmpty()) {
                        val full = parts.joinToString(", ")
                        val shortCity = parts.takeLast(2).joinToString(", ")
                        return Pair(full, shortCity)
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { bConn?.disconnect() } catch (_: Exception) {}
            }
        }

        // 3. High-detail Nominatim OpenStreetMap reverse geocode (zoom=18 street/ward precision fallback)
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://nominatim.openstreetmap.org/reverse?format=jsonv2&zoom=18&lat=$lat&lon=$lon&accept-language=vi")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500; readTimeout = 5000
                setRequestProperty("User-Agent", "NEXORA-MipuAI/1.8")
            }
            if (conn.responseCode == 200) {
                val j = JSONObject(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() })
                val pair = formatNominatimAddress(j.optJSONObject("address"), fallbackCity ?: "Việt Nam")
                if (pair.first.isNotEmpty()) return pair
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }

        val fb = fallbackCity ?: "vị trí hiện tại (${"%.4f".format(lat)}, ${"%.4f".format(lon)})"
        return Pair(fb, fb)
    }

    fun fetchWeatherAt(lat: Double, lon: Double, locationLabel: String): WeatherSnapshot? {
        var conn: HttpURLConnection? = null
        try {
            val url = URL(
                "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                    "&current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m" +
                    "&daily=temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
                    "&timezone=auto&forecast_days=1"
            )
            conn = (url.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 6000 }
            if (conn.responseCode != 200) return null
            val j = JSONObject(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() })
            val cur = j.getJSONObject("current")
            val daily = j.optJSONObject("daily")
            val code = cur.optInt("weather_code", 0)
            val (desc, icon) = wmoVi(code)
            return WeatherSnapshot(
                locationLabel = locationLabel,
                tempC = cur.optDouble("temperature_2m", 0.0).roundToInt(),
                feelsLikeC = cur.optDouble("apparent_temperature", cur.optDouble("temperature_2m", 0.0)).roundToInt(),
                humidity = cur.optInt("relative_humidity_2m", 0),
                windKmh = cur.optDouble("wind_speed_10m", 0.0).roundToInt(),
                rainChance = daily?.optJSONArray("precipitation_probability_max")?.optInt(0, 0) ?: 0,
                tempMinC = daily?.optJSONArray("temperature_2m_min")?.optDouble(0, 0.0)?.roundToInt() ?: 0,
                tempMaxC = daily?.optJSONArray("temperature_2m_max")?.optDouble(0, 0.0)?.roundToInt() ?: 0,
                descriptionVi = desc,
                icon = icon
            )
        } catch (_: Exception) {
            return null
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }

    fun refreshLocationAndWeather(forceLocation: Boolean = false, preferGpsOverPin: Boolean = false): Pair<LiveLocation?, WeatherSnapshot?> {
        val loc = getCurrentLocation(forceRefresh = forceLocation, preferGpsOverPin = preferGpsOverPin) ?: return Pair(null, null)
        val now = System.currentTimeMillis()
        val prevWx = cachedWeather
        val wx = if (!forceLocation && prevWx != null && (now - prevWx.first) < 8 * 60_000L && prevWx.second.locationLabel == loc.shortCity) {
            prevWx.second
        } else {
            fetchWeatherAt(loc.lat, loc.lon, loc.shortCity)?.also {
                cachedWeather = Pair(now, it)
            }
        }
        if (wx != null) {
            MipuStateBus.currentWeatherText = "${wx.icon} ${wx.tempC}°C • ${wx.descriptionVi} (Mưa ${wx.rainChance}%)"
            MipuStateBus.notifyChanged()
        }
        return Pair(loc, wx)
    }

    fun fetchWeatherForCity(cityRaw: String): WeatherSnapshot? {
        val aliases = mapOf(
            "hcm" to "Ho Chi Minh City", "tphcm" to "Ho Chi Minh City", "tp.hcm" to "Ho Chi Minh City",
            "sài gòn" to "Ho Chi Minh City", "hồ chí minh" to "Ho Chi Minh City",
            "hà nội" to "Hanoi", "đà nẵng" to "Da Nang", "cần thơ" to "Can Tho",
            "hải phòng" to "Hai Phong", "nha trang" to "Nha Trang", "đà lạt" to "Da Lat",
            "huế" to "Hue", "vũng tàu" to "Vung Tau", "phú quốc" to "Phu Quoc",
            "bình dương" to "Thu Dau Mot", "đồng nai" to "Bien Hoa"
        )
        val searchCity = aliases[cityRaw.lowercase().trim(' ', '.', ',', '?')] ?: cityRaw
        var conn: HttpURLConnection? = null
        try {
            val geoUrl = URL("https://geocoding-api.open-meteo.com/v1/search?name=${URLEncoder.encode(searchCity, "UTF-8")}&count=1&language=vi&format=json")
            conn = (geoUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 6000 }
            if (conn.responseCode == 200) {
                val res = JSONObject(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }).optJSONArray("results")
                if (res != null && res.length() > 0) {
                    val top = res.getJSONObject(0)
                    val lat = top.getDouble("latitude")
                    val lon = top.getDouble("longitude")
                    val name = top.optString("name", cityRaw)
                    conn.disconnect()
                    return fetchWeatherAt(lat, lon, name)
                }
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }
        return null
    }

    fun getLocationContextSummary(): String {
        val loc = cachedLocation ?: return ""
        val wx = cachedWeather?.second
        return if (wx != null) {
            "Vị trí hiện tại của chủ nhân: ${loc.displayAddress}. Thời tiết tại đây: ${wx.tempC} độ, ${wx.descriptionVi}, khả năng mưa ${wx.rainChance} phần trăm."
        } else {
            "Vị trí hiện tại của chủ nhân: ${loc.displayAddress}."
        }
    }

    private fun wmoVi(code: Int): Pair<String, String> = when (code) {
        0 -> Pair("nắng đẹp, trời quang", "☀️")
        1 -> Pair("ít mây, nắng nhẹ", "🌤️")
        2 -> Pair("có mây rải rác", "⛅")
        3 -> Pair("nhiều mây, hơi âm u", "☁️")
        45, 48 -> Pair("có sương mù nhẹ", "🌫️")
        51, 53, 55 -> Pair("mưa phùn nhẹ", "🌦️")
        61 -> Pair("mưa nhỏ", "🌦️")
        63 -> Pair("mưa vừa", "🌧️")
        65 -> Pair("mưa khá to", "🌧️")
        80, 81 -> Pair("có mưa rào", "🌦️")
        82 -> Pair("mưa rào rất to", "⛈️")
        95, 96, 99 -> Pair("có mưa dông và sấm sét", "⛈️")
        else -> Pair("thời tiết khá ổn định", "🌤️")
    }
}
