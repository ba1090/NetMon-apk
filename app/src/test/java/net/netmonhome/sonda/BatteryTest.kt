package net.netmonhome.sonda

import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryTest {
    private fun d(status: String?, plugged: String?, pct: Int? = 60) = SystemInfo.Battery(pct, status, plugged, 24.8).describe()

    @Test fun unpluggedIsDischargingWhateverTheStatus() {
        assertEquals("Si scarica: scollegato dalla corrente", d("not_charging", null))
        assertEquals("Si scarica: scollegato dalla corrente", d("discharging", null))
        assertEquals("Si scarica: scollegato dalla corrente", d(null, null))
    }

    @Test fun pluggedStates() {
        assertEquals("Alla corrente ma non si carica (USB)", d("not_charging", "usb"))
        assertEquals("Alla corrente ma non si carica (USB)", d("not_charging", "usb", 94))
        assertEquals("Alla corrente ma non si carica (USB)", d("not_charging", "usb", null))
        assertEquals("Carica completa, alla corrente (rete elettrica)", d("not_charging", "ac", 100))
        assertEquals("In carica (rete elettrica)", d("charging", "ac"))
        assertEquals("Carica completa, alla corrente (USB)", d("full", "usb"))
    }
}
