package top.aaa000111.maid.location

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class LocationContextTest {
    @Test
    fun unavailableLocationDoesNotInventCoordinatesOrRegion() {
        val info = LocationContext.formatLocationInfo(
            status = "未授权定位，实际位置未知",
            now = Instant.parse("2026-01-01T00:00:00Z"),
            zone = ZoneId.of("Asia/Shanghai"),
        )
        assertTrue(info.contains("Asia/Shanghai"))
        assertTrue(info.contains("未授权定位"))
        assertFalse(info.contains("纬度"))
        assertFalse(info.contains("地区："))
    }

    @Test
    fun locationIncludesPrecisionAndSampleTimeEvenWithoutGeocoding() {
        val info = LocationContext.formatLocationInfo(
            status = "系统最近定位",
            snapshot = LocationContext.LocationSnapshot(0.0, 0.0, 2000f, 0L, approximate = true),
            now = Instant.parse("2026-01-01T00:00:00Z"),
            zone = ZoneId.of("UTC"),
        )
        assertTrue(info.contains("纬度：0.0；经度：0.0"))
        assertTrue(info.contains("大致位置"))
        assertTrue(info.contains("2000.0 米"))
        assertTrue(info.contains("1970-01-01"))
        assertFalse(info.contains("地区："))
    }
}
