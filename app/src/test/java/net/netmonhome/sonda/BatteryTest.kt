package net.netmonhome.sonda

import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryTest {
    private fun d(status: String?, plugged: String?) = SystemInfo.Battery(95, status, plugged, 24.8).describe()

    @Test fun unpluggedIsDischargingWhateverTheStatus() {
        assertEquals("Si scarica: scollegato dalla corrente", d("not_charging", null))
        assertEquals("Si scarica: scollegato dalla corrente", d("discharging", null))
        assertEquals("Si scarica: scollegato dalla corrente", d(null, null))
    }

    @Test fun pluggedStates() {
        assertEquals("Alla corrente ma non si carica (USB)", d("not_charging", "usb"))
        assertEquals("In carica (rete elettrica)", d("charging", "ac"))
        assertEquals("Carica completa, alla corrente (USB)", d("full", "usb"))
    }
}
