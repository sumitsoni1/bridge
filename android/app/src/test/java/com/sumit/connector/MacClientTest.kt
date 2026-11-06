package com.sumit.connector

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Base64
import kotlin.random.Random

/**
 * End-to-end check against a running Mac app on this machine.
 * Run with: CONNECTOR_E2E=1 ./gradlew testDebugUnitTest
 */
class MacClientTest {
    private fun pairing(): Pairing {
        val cfg = JSONObject(File(System.getProperty("user.home"), "Library/Application Support/Connector/config.json").readText())
        return Pairing("", cfg.getString("macId"), "Mac", 53117, listOf("127.0.0.1"), Base64.getDecoder().decode(cfg.getString("key")))
    }

    @Test
    fun pingPairAndSend() {
        assumeTrue(System.getenv("CONNECTOR_E2E") == "1")
        val p = pairing()
        assertTrue(MacClient.ping("127.0.0.1", p).ok)
        assertTrue(MacClient.pair("127.0.0.1", p).ok)

        val data = Random.nextBytes(1_300_000)  // spans several 256 KiB frames
        var last = 0L
        val r = MacClient.send("127.0.0.1", p, "file", "e2e-test.bin", data.size.toLong(), ByteArrayInputStream(data)) { last = it }
        assertTrue(r.error, r.ok)
        assertEquals(data.size.toLong(), last)
        val saved = File(System.getProperty("user.home"), "Desktop/Bridge/Files/${r.saved}")
        assertTrue(saved.readBytes().contentEquals(data))
        saved.delete()

        val shot = MacClient.send("127.0.0.1", p, "screenshot", "Screenshot_e2e.png", 5, ByteArrayInputStream(byteArrayOf(1, 2, 3, 4, 5)))
        assertTrue(shot.ok)
        File(System.getProperty("user.home"), "Desktop/Bridge/Screenshots/${shot.saved}").delete()
    }

    @Test
    fun wrongKeyIsRejected() {
        assumeTrue(System.getenv("CONNECTOR_E2E") == "1")
        val p = pairing()
        val bad = Pairing("", p.macId, "Mac", 53117, p.hosts, Random.nextBytes(32))
        val failed = try { MacClient.ping("127.0.0.1", bad); false } catch (e: Exception) { true }
        assertTrue(failed)
    }
}
