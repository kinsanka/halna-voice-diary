package com.halna.voicediary.recording

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.coroutines.resume

data class LocalLocationPing(
    val lat: Double,
    val lon: Double,
    val accuracyM: Float?,
    val recordedAt: String,
    val address: String = "",
    val city: String = "",
    val district: String = "",
    val poi: String = "",
    val provider: String = ""
)

/**
 * Zero-GMS Android LocationManager + Geocoder collector.
 * Works reliably on all Chinese Android ROMs (ColorOS/HyperOS/OriginOS) and Pixel without Google Play Services.
 */
object LocationCollector {

    private val SHANGHAI: ZoneId = ZoneId.of("Asia/Shanghai")
    private val ISO_FMT: DateTimeFormatter = DateTimeFormatter.ISO_OFFSET_DATE_TIME.withZone(SHANGHAI)

    fun hasLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    fun hasBackgroundLocationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return hasLocationPermission(context)
        return hasLocationPermission(context) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
    }

    private const val PASSIVE_CACHE_MAX_AGE_MS = 3 * 60 * 1000L // reuse fresh OS cached fix (0 mAh!)
    private const val ACTIVE_FIX_COOLDOWN_MS = 3 * 60 * 1000L   // avoid firing GPS/network radio repeatedly
    private const val GEOCODE_REUSE_METERS = 80f                // skip Geocoder network call if moved < 80m

    @Volatile
    private var lastPing: LocalLocationPing? = null

    @Volatile
    private var lastFixAtMs: Long = 0L

    @Volatile
    private var lastGeoLat: Double = Double.NaN

    @Volatile
    private var lastGeoLon: Double = Double.NaN

    @Volatile
    private var lastGeoInfo: GeoInfo = GeoInfo()

    /**
     * Power-smart location collector:
     * 1) Unless [forceFresh] is true, reuses our recent fix within 3 min OR a fresh OS cached fix
     *    (0 mAh GPS wakeup!) when accuracy <= 150m.
     * 2) Prefers low-power FUSED/NETWORK providers before falling back to GPS.
     * 3) Caches reverse-geocode result when movement < 80m (0 extra Geocoder network calls).
     */
    @SuppressLint("MissingPermission")
    suspend fun collectCurrentLocation(
        context: Context,
        forceFresh: Boolean = false,
        requireRecentFix: Boolean = false
    ): LocalLocationPing? = withContext(Dispatchers.IO) {
        if (!hasLocationPermission(context)) return@withContext null
        val nowMs = System.currentTimeMillis()

        // 0) Fast zero-power cooldown return when we just fetched a fix < 3 min ago
        if (!forceFresh && !requireRecentFix) {
            val cached = lastPing
            if (cached != null && nowMs - lastFixAtMs < ACTIVE_FIX_COOLDOWN_MS) {
                return@withContext cached
            }
        }

        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@withContext null

        // 1) Check OS passive/lastKnownLocation FIRST (0 radio wakeup!)
        var best: Location? = null
        val allProviders = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
        for (p in allProviders) {
            val cand = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            if (nowMs - cand.time > 30 * 60 * 1000L) continue
            if (best == null || cand.time > best.time) {
                best = cand
            }
        }

        val passiveIsFreshEnough = !forceFresh &&
            best != null &&
            (nowMs - best.time) <= PASSIVE_CACHE_MAX_AGE_MS &&
            (!best.hasAccuracy() || best.accuracy <= 150f)

        // 2) Only wake active location provider when forced or OS cache is stale/missing
        if (!passiveIsFreshEnough && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val providers = buildList {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    add(LocationManager.FUSED_PROVIDER)
                }
                add(LocationManager.NETWORK_PROVIDER)
                if (forceFresh) {
                    add(LocationManager.GPS_PROVIDER)
                }
            }.filter { p -> runCatching { lm.isProviderEnabled(p) }.getOrDefault(false) }

            for (provider in providers) {
                val loc = withTimeoutOrNull(4500L) {
                    suspendCancellableCoroutine<Location?> { cont ->
                        val signal = CancellationSignal()
                        cont.invokeOnCancellation { signal.cancel() }
                        try {
                            lm.getCurrentLocation(provider, signal, context.mainExecutor) { result ->
                                if (cont.isActive) cont.resume(result)
                            }
                        } catch (_: Exception) {
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                }
                if (loc != null && (!requireRecentFix || recentFix(loc.time, System.currentTimeMillis()))) {
                    best = loc
                    break
                }
            }
        }

        val loc = best ?: return@withContext null
        if (requireRecentFix && !recentFix(loc.time, System.currentTimeMillis())) return@withContext null
        describe(context, loc)
    }

    internal fun describe(context: Context, loc: Location): LocalLocationPing {
        val geo = resolveCachedGeocode(context, loc.latitude, loc.longitude)
        val ping = LocalLocationPing(
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
            recordedAt = ISO_FMT.format(Instant.ofEpochMilli(loc.time)),
            address = geo.address,
            city = geo.city,
            district = geo.district,
            poi = geo.poi,
            provider = loc.provider.orEmpty()
        )
        lastPing = ping
        lastFixAtMs = loc.time
        return ping
    }

    internal fun recentFix(fixMs: Long, nowMs: Long) = nowMs - fixMs in 0L..60_000L

    private fun resolveCachedGeocode(context: Context, lat: Double, lon: Double): GeoInfo {
        if (!lastGeoLat.isNaN() && !lastGeoLon.isNaN() && lastGeoInfo.address.isNotBlank()) {
            val res = FloatArray(1)
            Location.distanceBetween(lastGeoLat, lastGeoLon, lat, lon, res)
            if (res[0] < GEOCODE_REUSE_METERS) {
                return lastGeoInfo
            }
        }
        val fresh = reverseGeocode(context, lat, lon)
        if (fresh.address.isNotBlank() || fresh.city.isNotBlank()) {
            lastGeoLat = lat
            lastGeoLon = lon
            lastGeoInfo = fresh
        }
        return fresh
    }

    private data class GeoInfo(
        val city: String = "",
        val district: String = "",
        val address: String = "",
        val poi: String = ""
    )

    @Suppress("DEPRECATION")
    private fun reverseGeocode(context: Context, lat: Double, lon: Double): GeoInfo {
        if (!Geocoder.isPresent()) return GeoInfo()
        return runCatching {
            val geocoder = Geocoder(context, Locale.CHINA)
            val list = geocoder.getFromLocation(lat, lon, 1)
            val a = list?.firstOrNull() ?: return GeoInfo()
            val city = (a.locality ?: a.adminArea ?: "").trim()
            val district = (a.subLocality ?: a.subAdminArea ?: "").trim()
            val thoroughfare = (a.thoroughfare ?: "").trim()
            val subThoroughfare = (a.subThoroughfare ?: "").trim()
            val feature = (a.featureName ?: "").trim()
            val fullLine = (a.getAddressLine(0) ?: "").trim()

            val street = buildString {
                if (district.isNotBlank()) append(district)
                if (thoroughfare.isNotBlank() && !district.contains(thoroughfare)) append(thoroughfare)
                if (subThoroughfare.isNotBlank() && !thoroughfare.contains(subThoroughfare)) append(subThoroughfare)
            }.ifBlank { fullLine }

            val meaningfulPoi = if (feature.isNotBlank() && feature.length >= 2 && !feature.all { it.isDigit() || it == '号' }) {
                feature
            } else {
                ""
            }
            GeoInfo(
                city = city.take(40),
                district = district.take(40),
                address = street.take(120),
                poi = meaningfulPoi.take(56)
            )
        }.getOrDefault(GeoInfo())
    }
}
