package com.husky701.dash

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MotoScanTest {
    private var now = 1_000L
    private val sent = mutableListOf<String>()
    private fun scan() = MotoScan(send = { sent += it }, clock = { now })

    @Test fun scanStartsReadOnlySessionThenFindsEcusAndReadsCodes() {
        val m = scan()
        m.scanPress()
        assertEquals("""{"cmd":"diag","on":true,"readOnly":true}""", sent.last())
        assertEquals(MotoScan.Session.STARTING, m.session)

        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        assertEquals(MotoScan.Session.READ_ONLY, m.session)
        assertEquals("""{"cmd":"scan"}""", sent.last())

        m.onLine("""{"evt":"scan","ecus":[{"tx":2016,"rx":2024,"proto":"obd"},{"tx":2017,"rx":2025,"proto":"uds"}],"framesSeen":40}""")
        assertEquals(2, m.ecus.size)
        assertEquals("7E0 OBD", m.ecu?.label)
        assertEquals("""{"cmd":"read","tx":2016,"rx":2024,"proto":"obd"}""", sent.last())

        m.onLine("""{"evt":"dtcs","ecu":2016,"dtcs":[{"code":"P0130","status":"stored","raw":"0130"}]}""")
        assertEquals(1, m.dtcs?.size)
        assertEquals("O2 sensor circuit (B1 S1)", m.dtcs!![0].text)
        assertFalse(m.busy)
    }

    @Test fun readOnlySessionNeverSendsClear() {
        val m = scan()
        m.scanPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        m.onLine("""{"evt":"scan","ecus":[{"tx":2016,"rx":2024,"proto":"obd"}],"framesSeen":40}""")
        m.onLine("""{"evt":"dtcs","ecu":2016,"dtcs":[]}""")
        m.clearPress(); m.clearPress()
        assertTrue(sent.none { it.contains("\"clear\"") })
        // and a clearing session can't be started on top of it
        m.clearSessionPress()
        assertEquals("STOP THE SESSION FIRST", m.status)
    }

    @Test fun clearingSessionClearsOnSecondTapOnly() {
        val m = scan()
        m.clearSessionPress()
        assertEquals("""{"cmd":"diag","on":true,"readOnly":false}""", sent.last())
        m.onLine("""{"evt":"diag","on":true,"readOnly":false}""")
        m.onLine("""{"evt":"scan","ecus":[{"tx":2016,"rx":2024,"proto":"obd"}],"framesSeen":40}""")
        m.onLine("""{"evt":"dtcs","ecu":2016,"dtcs":[{"code":"P0130","status":"stored"}]}""")
        m.clearPress()
        assertTrue(m.clearArmed)
        assertTrue(sent.none { it.contains("\"clear\"") })
        m.clearPress()
        assertEquals("""{"cmd":"clear","tx":2016,"rx":2024,"proto":"obd"}""", sent.last())
        m.onLine("""{"evt":"cleared","ok":true}""")
        assertTrue(sent.last().startsWith("""{"cmd":"read""""))   // reads again to show the result
    }

    @Test fun clearArmExpires() {
        val m = scan()
        m.clearSessionPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":false}""")
        m.onLine("""{"evt":"scan","ecus":[{"tx":2016,"rx":2024,"proto":"obd"}],"framesSeen":40}""")
        m.onLine("""{"evt":"dtcs","ecu":2016,"dtcs":[]}""")
        m.clearPress()
        now += 6000
        m.clearPress()
        assertTrue(sent.none { it.contains("\"clear\"") })
    }

    @Test fun nodeBuiltReadOnlyDowngradesClearingSession() {
        val m = scan()
        m.clearSessionPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        assertEquals(MotoScan.Session.READ_ONLY, m.session)
        assertEquals("NODE ALLOWS READ-ONLY ONLY", m.status)
    }

    @Test fun nodeEndingSessionIsShown() {
        val m = scan()
        m.scanPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        m.onLine("""{"evt":"diag","on":false,"reason":"engine started"}""")
        assertEquals(MotoScan.Session.OFF, m.session)
        assertEquals("SESSION ENDED: ENGINE STARTED", m.status)
        assertFalse(m.busy)
    }

    @Test fun stopSendsOffAndLinkLossResets() {
        val m = scan()
        m.scanPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        m.stop("ENGINE RUNNING - SESSION STOPPED")
        assertEquals("""{"cmd":"diag","on":false}""", sent.last())
        m.tick(linkUp = false)
        assertEquals(MotoScan.Session.OFF, m.session)
        assertEquals("LINK LOST", m.status)
    }

    @Test fun noReplyTimesOut() {
        val m = scan()
        m.scanPress()
        now += MotoScan.REPLY_TIMEOUT_MS + 1
        m.tick(linkUp = true)
        assertEquals(MotoScan.Session.OFF, m.session)
        assertEquals("NO REPLY FROM NODE", m.status)
        assertNull(m.waitingFor)
    }

    @Test fun errorsShowNrcAndNoEcuCase() {
        val m = scan()
        m.scanPress()
        m.onLine("""{"evt":"diag","on":true,"readOnly":true}""")
        m.onLine("""{"evt":"scan","ecus":[],"framesSeen":0}""")
        assertEquals("NO CAN TRAFFIC - IGNITION ON?", m.status)
        m.onLine("""{"evt":"error","cmd":"diag","code":"engine_running","msg":"x"}""")   // not waiting: ignored
        assertEquals("NO CAN TRAFFIC - IGNITION ON?", m.status)
    }

    @Test fun describesUnknownCodesByArea() {
        assertEquals("Engine - KTM specific (service manual)", MotoScan.describe("P1234"))
        assertEquals("Chassis (ABS) - generic code", MotoScan.describe("C0035-1C"))
        assertEquals("Crankshaft position sensor A", MotoScan.describe("P0335-00"))
    }

    @Test fun pingOnConnectAndPongDecidesSupport() {
        val m = scan()
        assertFalse(m.supported)
        m.tick(linkUp = true)
        assertEquals("""{"cmd":"ping"}""", sent.last())
        m.onLine("""{"evt":"pong","proto":1,"scan":true,"bus":"kline","clearAllowed":false}""")
        assertTrue(m.supported)
        assertEquals("kline", m.bus)
        m.clearSessionPress()
        assertEquals("NODE IS BUILT READ-ONLY", m.status)
        assertTrue(sent.none { it.contains("\"readOnly\":false") })
    }

    @Test fun noPongOrWrongProtocolHidesScan() {
        val m = scan()
        repeat(MotoScan.PING_TRIES + 1) { m.tick(linkUp = true); now += MotoScan.PING_TIMEOUT_MS + 1 }
        assertEquals(MotoScan.Support.NO, m.support)
        assertEquals(MotoScan.PING_TRIES, sent.count { it == """{"cmd":"ping"}""" })

        val m2 = scan()
        m2.tick(linkUp = true)
        m2.onLine("""{"evt":"pong","proto":2,"scan":true}""")
        assertFalse(m2.supported)
    }

    @Test fun linkLossForgetsSupportAndAsksAgain() {
        val m = scan()
        m.tick(linkUp = true)
        m.onLine("""{"evt":"pong","proto":1,"scan":true,"bus":"can"}""")
        assertTrue(m.supported)
        m.tick(linkUp = false)
        assertEquals(MotoScan.Support.UNKNOWN, m.support)
        sent.clear()
        m.tick(linkUp = true)
        assertEquals("""{"cmd":"ping"}""", sent.last())
    }
}
