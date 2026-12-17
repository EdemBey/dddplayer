package top.rootu.dddplayer.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.security.MessageDigest

class LegacyTlsTest {
    @Test
    fun embeddedRootIsIsrgRootX1() {
        val cert = LegacyTls.isrgRootX1()
        val sha = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
            .joinToString("") { "%02X".format(it) }
        assertEquals(LegacyTls.ISRG_ROOT_X1_SHA256, sha)
    }
}
