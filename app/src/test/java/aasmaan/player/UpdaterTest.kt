package aasmaan.player

import aasmaan.player.update.Updater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdaterTest {
    @Test fun versionsCompareByNumber() {
        assertTrue(Updater.isNewer("0.10.0", "0.9.1"))
        assertTrue(Updater.isNewer("1.0", "0.99.9"))
        assertFalse(Updater.isNewer("0.14.0", "0.14.0"))
        assertFalse(Updater.isNewer("0.13.0", "0.14.0"))
    }

    @Test fun picksTheSignedApk() {
        val r = Updater.parse(
            """{"tag_name":"v1.2.3","draft":false,"assets":[
            {"name":"a-throwaway-key.apk","browser_download_url":"https://example.invalid/t"},
            {"name":"a-1.2.3.apk","browser_download_url":"https://example.invalid/a","size":5}]}""",
        )
        assertEquals("1.2.3", r.version)
        assertEquals("a-1.2.3.apk", r.apk?.name)
    }
}
