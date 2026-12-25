package top.aaa000111.maid.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/** 仅在组装对话上下文时读取一次，不注册持续定位或后台定位。 */
object LocationContext {
    private const val MAX_CACHE_AGE_MS = 10 * 60_000L
    private const val FIX_TIMEOUT_MS = 2_000L
    private const val GEOCODE_TIMEOUT_MS = 1_000L
    private val legacyGeocoderExecutor by lazy {
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "maid-location-geocoder").apply { isDaemon = true }
        }
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** 返回坐标、地区、精度、采样时间以及设备时区；无法定位时明确返回原因。 */
    @SuppressLint("MissingPermission")
    suspend fun getCurrentLocationInfo(context: Context): String = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        if (!hasPermission(ctx)) return@withContext formatLocationInfo(status = "未授权定位，实际位置未知")
        try {
            val manager = ctx.getSystemService(LocationManager::class.java)
                ?: return@withContext formatLocationInfo(status = "设备不提供定位服务")
            if (!manager.isLocationEnabled) return@withContext formatLocationInfo(status = "系统定位已关闭")
            val providers = manager.getProviders(true).filter { it != LocationManager.PASSIVE_PROVIDER }
            val cached = providers.mapNotNull { manager.getLastKnownLocation(it) }
                .filter { isRecent(it) }
                .maxByOrNull { it.elapsedRealtimeNanos }
            val location = cached ?: withTimeoutOrNull(FIX_TIMEOUT_MS) {
                val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                    .firstOrNull { it in providers } ?: providers.firstOrNull()
                if (provider == null) null else suspendCancellableCoroutine { continuation ->
                    val cancellation = CancellationSignal()
                    continuation.invokeOnCancellation { cancellation.cancel() }
                    manager.getCurrentLocation(provider, cancellation, ctx.mainExecutor) { fix ->
                        if (continuation.isActive) continuation.resume(fix)
                    }
                }
            }
            if (location == null || !isRecent(location)) {
                return@withContext formatLocationInfo(status = "未取得近期定位（无可用结果或等待超时）")
            }
            val address = reverseGeocode(ctx, location)
            // 在返回前再次检查，权限撤销后不继续提供位置。
            if (!hasPermission(ctx)) return@withContext formatLocationInfo(status = "定位权限已撤销")
            formatLocationInfo(
                status = if (cached != null) "系统最近定位（非实时追踪）" else "系统单次定位",
                snapshot = LocationSnapshot(
                    latitude = location.latitude,
                    longitude = location.longitude,
                    accuracyMeters = location.accuracy.takeIf { location.hasAccuracy() },
                    capturedAtMillis = location.time,
                    region = address?.let {
                        listOf(it.countryName, it.adminArea, it.subAdminArea, it.locality, it.subLocality)
                            .filterNotNull().filter(String::isNotBlank).distinct().joinToString(" / ")
                    }.orEmpty(),
                    approximate = ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED,
                ),
            )
        } catch (_: SecurityException) {
            formatLocationInfo(status = "定位权限不足或已撤销")
        } catch (_: IllegalArgumentException) {
            formatLocationInfo(status = "定位提供器不可用")
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            formatLocationInfo(status = "定位服务暂不可用")
        }
    }

    private fun isRecent(location: Location): Boolean {
        val age = (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000L
        return age in 0..MAX_CACHE_AGE_MS
    }

    @Suppress("DEPRECATION")
    private suspend fun reverseGeocode(context: Context, location: Location): Address? {
        if (!Geocoder.isPresent()) return null
        return withTimeoutOrNull(GEOCODE_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val geocoder = Geocoder(context, Locale.getDefault())
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    try {
                        geocoder.getFromLocation(location.latitude, location.longitude, 1, object : Geocoder.GeocodeListener {
                            override fun onGeocode(addresses: MutableList<Address>) {
                                if (continuation.isActive) continuation.resume(addresses.firstOrNull())
                            }
                            override fun onError(errorMessage: String?) {
                                if (continuation.isActive) continuation.resume(null)
                            }
                        })
                    } catch (_: Exception) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                } else {
                    val future = legacyGeocoderExecutor.submit {
                        val address = runCatching {
                            geocoder.getFromLocation(location.latitude, location.longitude, 1)?.firstOrNull()
                        }.getOrNull()
                        if (continuation.isActive) continuation.resume(address)
                    }
                    continuation.invokeOnCancellation { future.cancel(true) }
                }
            }
        }
    }

    internal data class LocationSnapshot(
        val latitude: Double,
        val longitude: Double,
        val accuracyMeters: Float?,
        val capturedAtMillis: Long,
        val region: String = "",
        val approximate: Boolean = false,
    )

    internal fun formatLocationInfo(
        status: String,
        snapshot: LocationSnapshot? = null,
        now: Instant = Instant.now(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): String = buildString {
        appendLine("设备时间：${ZonedDateTime.ofInstant(now, zone)}")
        appendLine("设备时区：${zone.id}")
        appendLine("定位状态：$status")
        if (snapshot != null) {
            appendLine("纬度：${snapshot.latitude}；经度：${snapshot.longitude}")
            appendLine("授权精度：${if (snapshot.approximate) "大致位置" else "精确位置"}")
            snapshot.accuracyMeters?.let { appendLine("估计误差半径：${it} 米") }
            appendLine("位置采样时间：${Instant.ofEpochMilli(snapshot.capturedAtMillis).atZone(zone)}")
            if (snapshot.region.isNotBlank()) appendLine("地区：${snapshot.region.replace('\n', ' ').replace('\r', ' ')}")
        }
    }.trimEnd()
}
