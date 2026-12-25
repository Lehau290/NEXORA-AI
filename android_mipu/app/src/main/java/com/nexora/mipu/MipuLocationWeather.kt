package com.nexora.mipu

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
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
 * Real-Time GPS + Network + IP Geolocation + Reverse Geocoding + Live Open-Meteo Weather Engine
 * for Realme C53 & Xiaomi Redmi Pad 2 9.7 (100% 0-Server — works directly on the phone!).
 */
class MipuLocationWeather(private val context: Context) {

    data class LiveLocation(
        val lat: Double,
        val lon: Double,
        val displayAddress: String,
        val shortCity: String,
        val source: String, // "GPS" | "Network" | "IP"
        val updatedAtMs: Long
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

    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /** Get freshest real-time phone coordinates (GPS/Network first -> IP geolocation fallback). */
    @SuppressLint("MissingPermission")
    fun getCurrentLocation(forceRefresh: Boolean = false): LiveLocation? {
        val now = System.currentTimeMillis()
        val prev = cachedLocation
        if (!forceRefresh && prev != null && (now - prev.updatedAtMs) < 10 * 60_000L) {
            return prev
        }

        var lat: Double? = null
        var lon: Double? = null
        var src = "IP"

        if (hasLocationPermission()) {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            )
            var bestLoc: Location? = null
            for (p in providers) {
                try {
                    val l = lm.getLastKnownLocation(p)
                    if (l != null) {
                        val isNewer = bestLoc == null || l.time > bestLoc.time
                        val isFresh = (now - l.time) < 20 * 60_000L
                        if (isNewer && (isFresh || bestLoc == null)) {
                            bestLoc = l
                        }
                    }
                } catch (_: Exception) {}
            }

            // If forced or last-known location is stale/missing, actively request a fresh fix (up to 4s)!
            if (forceRefresh || bestLoc == null || (now - bestLoc.time) > 10 * 60_000L) {
                val fresh = requestFreshSingleFix(lm)
                if (fresh != null) bestLoc = fresh
            }

            if (bestLoc != null) {
                lat = bestLoc.latitude
                lon = bestLoc.longitude
                src = if (bestLoc.provider == LocationManager.GPS_PROVIDER) "GPS" else "Mạng/Wi-Fi"
            }
        }

        // Fallback: HTTPS IP Geolocation if GPS is disabled or permission not granted yet
        var ipCity: String? = null
        if (lat == null || lon == null) {
            val ipGeo = fetchIpGeolocation()
            if (ipGeo != null) {
                lat = ipGeo.first
                lon = ipGeo.second
                ipCity = ipGeo.third
                src = "IP"
            }
        }

        if (lat == null || lon == null) return prev

        val (fullAddr, shortCity) = reverseGeocodeVietnamese(lat, lon, ipCity)
        val live = LiveLocation(
            lat = lat,
            lon = lon,
            displayAddress = fullAddr,
            shortCity = shortCity,
            source = src,
            updatedAtMs = System.currentTimeMillis()
        )
        cachedLocation = live
        MipuStateBus.currentLocationText = "📍 $shortCity ($src)"
        MipuStateBus.notifyChanged()
        return live
    }

    @SuppressLint("MissingPermission")
    private fun requestFreshSingleFix(lm: LocationManager): Location? {
        val provider = when {
            try { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) } catch (_: Exception) { false } -> LocationManager.NETWORK_PROVIDER
            try { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) } catch (_: Exception) { false } -> LocationManager.GPS_PROVIDER
            else -> return null
        }
        val latch = CountDownLatch(1)
        var captured: Location? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                lm.getCurrentLocation(provider, null, context.mainExecutor) { loc ->
                    captured = loc
                    latch.countDown()
                }
                latch.await(4, TimeUnit.SECONDS)
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) {
                        captured = location
                        try { lm.removeUpdates(this) } catch (_: Exception) {}
                        latch.countDown()
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(p: String?, s: Int, e: Bundle?) {}
                }
                mainHandler.post {
                    try {
                        @Suppress("DEPRECATION")
                        lm.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    } catch (_: Exception) {
                        latch.countDown()
                    }
                }
                latch.await(4, TimeUnit.SECONDS)
                mainHandler.post { try { lm.removeUpdates(listener) } catch (_: Exception) {} }
            }
        } catch (_: Exception) {}
        return captured
    }

    private fun fetchIpGeolocation(): Triple<Double, Double, String>? {
        val endpoints = listOf("https://ipwho.is/", "https://ipapi.co/json/")
        for (u in endpoints) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500; readTimeout = 5000
                    setRequestProperty("User-Agent", "MipuAI/1.7")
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
        // 1. Native Android Geocoder (fast, accurate street/ward/district/city!)
        try {
            if (Geocoder.isPresent()) {
                val geo = Geocoder(context, Locale("vi", "VN"))
                @Suppress("DEPRECATION")
                val list = geo.getFromLocation(lat, lon, 1)
                if (!list.isNullOrEmpty()) {
                    val a = list[0]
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

        // 2. Nominatim OpenStreetMap Vietnamese Reverse Geocode fallback
        var conn: HttpURLConnection? = null
        try {
            val url = URL("https://nominatim.openstreetmap.org/reverse?format=jsonv2&lat=$lat&lon=$lon&accept-language=vi")
            conn = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 4500; readTimeout = 5000
                setRequestProperty("User-Agent", "NEXORA-MipuAI/1.7")
            }
            if (conn.responseCode == 200) {
                val j = JSONObject(BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() })
                val addr = j.optJSONObject("address")
                if (addr != null) {
                    val road = addr.optString("road", "")
                    val ward = addr.optString("suburb", addr.optString("quarter", addr.optString("village", "")))
                    val dist = addr.optString("city_district", addr.optString("county", addr.optString("town", "")))
                    val city = addr.optString("city", addr.optString("state", ""))
                    val full = listOf(road, ward, dist, city).filter { it.isNotBlank() }.distinct().joinToString(", ")
                    val shortCity = listOf(dist, city).filter { it.isNotBlank() }.distinct().joinToString(", ")
                    if (full.isNotEmpty()) return Pair(full, shortCity.ifEmpty { full })
                }
            }
        } catch (_: Exception) {
        } finally {
            try { conn?.disconnect() } catch (_: Exception) {}
        }

        val fb = fallbackCity ?: "vị trí hiện tại (${"%.3f".format(lat)}, ${"%.3f".format(lon)})"
        return Pair(fb, fb)
    }

    /** Fetch live Open-Meteo weather at exact coordinates (or named city). */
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

    /** Refresh BOTH live GPS location AND live local weather, updating the UI header banner! */
    fun refreshLocationAndWeather(forceLocation: Boolean = false): Pair<LiveLocation?, WeatherSnapshot?> {
        val loc = getCurrentLocation(forceRefresh = forceLocation) ?: return Pair(null, null)
        val now = System.currentTimeMillis()
        val prevWx = cachedWeather
        val wx = if (!forceLocation && prevWx != null && (now - prevWx.first) < 10 * 60_000L && prevWx.second.locationLabel == loc.shortCity) {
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

    /** Fetch weather for an explicitly requested city name (e.g. "Hà Nội", "Đà Lạt"). */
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
            "Vị trí hiện tại của chủ nhân: ${loc.displayAddress}. Thời tiết tại đây: ${wx.tempC}°C, ${wx.descriptionVi}, khả năng mưa ${wx.rainChance}%."
        } else {
            "Vị trí hiện tại của chủ nhân: ${loc.displayAddress}."
        }
    }

    private fun wmoVi(code: Int): Pair<String, String> = when (code) {
        0 -> Pair("trời quang đãng, nắng đẹp", "☀️")
        1 -> Pair("ít mây, nắng nhẹ", "🌤️")
        2 -> Pair("có mây rải rác", "⛅")
        3 -> Pair("nhiều mây, trời âm u", "☁️")
        45, 48 -> Pair("có sương mù", "🌫️")
        51, 53, 55 -> Pair("mưa phùn nhẹ", "🌦️")
        61 -> Pair("mưa nhỏ", "🌦️")
        63 -> Pair("mưa vừa", "🌧️")
        65 -> Pair("mưa to", "🌧️")
        80, 81 -> Pair("mưa rào", "🌦️")
        82 -> Pair("mưa rào rất to", "⛈️")
        95, 96, 99 -> Pair("có mưa dông và sấm sét", "⛈️")
        else -> Pair("thời tiết ổn định", "🌤️")
    }
}
