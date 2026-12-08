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

    @SuppressLint("MissingPermission")
    suspend fun collectCurrentLocation(context: Context): LocalLocationPing? = withContext(Dispatchers.IO) {
        if (!hasLocationPermission(context)) return@withContext null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return@withContext null

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }.filter { p -> runCatching { lm.isProviderEnabled(p) }.getOrDefault(false) }

        var best: Location? = null

        // 1) Try a fast active fix on API 30+ (up to 5.5s)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && providers.isNotEmpty()) {
            for (provider in providers) {
                val loc = withTimeoutOrNull(5500L) {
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
                if (loc != null) {
                    best = loc
                    break
                }
            }
        }

        // 2) Fallback to freshest lastKnownLocation across all providers (up to 30 min old)
        if (best == null) {
            val nowMs = System.currentTimeMillis()
            val allProviders = runCatching { lm.getProviders(true) }.getOrDefault(emptyList())
            for (p in allProviders) {
                val cand = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
                if (nowMs - cand.time > 30 * 60 * 1000L) continue
                if (best == null || cand.time > best.time) {
                    best = cand
                }
            }
        }

        val loc = best ?: return@withContext null
        val (city, district, address, poi) = reverseGeocode(context, loc.latitude, loc.longitude)
        LocalLocationPing(
            lat = loc.latitude,
            lon = loc.longitude,
            accuracyM = if (loc.hasAccuracy()) loc.accuracy else null,
            recordedAt = ISO_FMT.format(Instant.ofEpochMilli(System.currentTimeMillis())),
            address = address,
            city = city,
            district = district,
            poi = poi,
            provider = loc.provider.orEmpty()
        )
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
