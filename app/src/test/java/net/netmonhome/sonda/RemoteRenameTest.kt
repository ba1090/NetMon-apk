package net.netmonhome.sonda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteRenameTest {
    @Test fun renameFromServer() {
        val cur = ProbeConfig(serverUrl = "https://x.test/api/report", token = "t", probeName = "CasaAndroid",
            devices = linkedMapOf("gw" to "192.168.189.1", "Garage" to "192.168.189.2"), configRev = 4)
        val remote = JSONObject("""{"devices": {"Gateway": "192.168.189.1", "Garage": "192.168.189.2"}, "interval": 60, "ping_count": 2, "ping_timeout": 1, "fail_threshold": 3, "alert_mode": "fisso", "stale_factor": 2.0, "offline_factor": 4.0, "stale_seconds": 120, "offline_seconds": 240, "traffic_interval": 30, "probe_name": "CasaAndroid", "ping_parallel": 2, "net_reboot": null, "net_reboot_max": null, "net_reboot_lan": null, "router_poll": null, "fritz_max": 1, "devices_max": 45}""")
        val m = cur.withRemote(remote, 5)
        assertEquals(setOf("Gateway", "Garage"), m.devices.keys)
        assertEquals(5, m.configRev)
        val back = ProbeConfig.fromJson(m.toJson())
        assertEquals(setOf("Gateway", "Garage"), back.devices.keys)
        assertEquals(5, back.configRev)
    }
}
