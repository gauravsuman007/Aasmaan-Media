package aasmaan.player

import aasmaan.player.lock.LockRecord
import aasmaan.player.lock.LockRules
import aasmaan.player.lock.RemoteLock
import aasmaan.player.shell.MuxAppList
import aasmaan.player.shell.MuxApps
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LockTest {
    /** Made by Node's scryptSync(pin, salt, 32), as the web app makes it. A made-up code. */
    private val verifier = "00112233445566778899aabbccddeeff:8c3230cd69d5aff30375aba10320f96f930eba068def013e6fb4a0c1c80a1a7d"
    private val record = LockRecord(true, 10, verifier)

    @Test fun codeMatchesTheWebAppsHash() {
        assertTrue(LockRules.matches("4821", verifier))
        assertFalse(LockRules.matches("4822", verifier))
        assertFalse(LockRules.matches("4821", "nonsense"))
    }

    @Test fun locksAfterTheIdleTimeAndUseDoesNotReopenIt() {
        assertTrue(LockRules.isLocked(record, 1_000_000_000))
        val (open, error) = LockRules.attempt(record, "4821", 1_000_000_000)
        assertNull(error)
        assertFalse(LockRules.isLocked(open, 1_000_000_000 + 599_000))
        assertTrue(LockRules.isLocked(open, 1_000_000_000 + 600_000))
        val later = 1_000_000_000L + 700_000
        assertEquals(open, LockRules.touched(open, later))
    }

    @Test fun fiveWrongCodesStartACooldown() {
        var r = record
        repeat(5) { r = LockRules.attempt(r, "0000", 1_000L + it).first }
        val (_, refused) = LockRules.attempt(r, "4821", 2_000)
        assertTrue(refused!!.startsWith("Too many attempts"))
        assertNull(LockRules.attempt(r, "4821", 40_000).second)
    }

    @Test fun serverAnswerKeepsStateUntilTheCodeChanges() {
        val open = record.copy(lastActive = 5)
        assertEquals(5L, LockRules.merged(open, RemoteLock(true, true, 3, verifier))!!.lastActive)
        assertEquals(0L, LockRules.merged(open, RemoteLock(true, true, 3, "aa:bb"))!!.lastActive)
        assertNull(LockRules.merged(open, RemoteLock(true, false, 3, null)))
        assertNotNull(LockRules.merged(null, RemoteLock(true, true, 3, verifier)))
    }

    @Test fun appListAndKeepAliveAddresses() {
        val list = MuxJson.decodeFromString(MuxAppList.serializer(), """{"name":"Hub","apps":[{"slug":"a","name":"A","signedIn":true,"extra":1}]}""")
        assertTrue(list.apps.single().signedIn)
        assertEquals("/app/a/", MuxApps.keepAlivePath("a", null))
        assertEquals("/app/a/s/abc/", MuxApps.keepAlivePath("a", "/app/a/s/abc/"))
        assertEquals("/app/a/s/abc/", MuxApps.keepAlivePath("a", "/s/abc/"))
    }
}
