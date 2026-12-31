package dev.remotegpt.app.ui

import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ServerUsageTest {
    @Test fun resetIsUnixSecondsInTheDeviceTimeZone() {
        val local = localResetTime(1_735_689_600, Locale.UK, ZoneId.of("Asia/Shanghai"))
        assertTrue(local, local.contains("08:00"))
        val utc = localResetTime(1_735_689_600, Locale.UK, ZoneId.of("UTC"))
        assertTrue(utc, utc.contains("00:00"))
        assertNotEquals(local, utc)
    }
}
