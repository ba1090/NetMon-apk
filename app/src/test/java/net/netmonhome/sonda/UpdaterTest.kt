package net.netmonhome.sonda

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun newerComparesNumbers() {
        assertTrue(Updater.newer("1.2.20261217.150600", "1.2.20261217.145600"))
        assertTrue(Updater.newer("1.2.20261218.000100", "1.2.20261217.235900"))
        assertTrue(Updater.newer("1.3.20260101.000000", "1.2.20261231.235959"))
        assertFalse(Updater.newer("1.2.20261217.150600", "1.2.20261217.150600"))
        assertFalse(Updater.newer("1.2.20261217.145600", "1.2.20261217.150600"))
        assertFalse(Updater.newer("debug", "1.2.20261217.150600"))
    }

    @Test fun parseReleaseFindsApk() {
        val j = JSONObject("""{"tag_name":"v1.2.20261217.150600","assets":[
            {"name":"altro.zip","browser_download_url":"https://x/altro.zip","size":1},
            {"name":"netmon-sonda.apk","browser_download_url":"https://github.com/a/b.apk","size":9700000,
             "digest":"sha256:ABCDEF"}]}""")
        val r = Updater.parseRelease(j)!!
        assertEquals("1.2.20261217.150600", r.version)
        assertEquals("https://github.com/a/b.apk", r.url)
        assertEquals(9700000L, r.size)
        assertEquals("abcdef", r.sha256)
    }

    @Test fun parseReleaseWithoutApkOrDigest() {
        assertNull(Updater.parseRelease(JSONObject("""{"tag_name":"v1","assets":[]}""")))
        val r = Updater.parseRelease(JSONObject("""{"tag_name":"v1.2.3.4","assets":[{"name":"netmon-sonda.apk",
            "browser_download_url":"https://x","size":5}]}"""))!!
        assertNull(r.sha256)
    }
}
