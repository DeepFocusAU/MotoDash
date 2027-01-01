// MotoScan.kt - fault codes from the bike, on the MOTOSCAN page (after DIAGNOSTICS).
//
// Talks to the CAN node's MotoScan mode over the same BLE link as the dash (DiagCmd / DiagEvt,
// newline-delimited JSON; see can-node/src/motoscan.h and the "MotoScan" section of its README).
//
//  - The page only exists if the sender says it supports MotoScan: after every connect the app
//    sends "ping" and needs a "pong" with "scan":true and a known "proto" (the sender contract in
//    can-node/README.md; a K-line sender answers the same way). No answer: page hidden.
//  - The page only exists with the engine off (live data, rpm 0). If the engine starts, the dash
//    leaves the page and stops the session; the node also ends it by itself on any rpm.
//  - SCAN starts a read-only session: find ECUs, read codes, ECU info. The node refuses clear
//    and raw requests for the whole session.
//  - Clearing needs its own session: hold SCAN, then CLEAR twice within 5 s. The node must be built
//    with MOTOSCAN_ALLOW_CLEAR 1.
//  - While a session is on the node may transmit on the bike's bus, and its LED is blue.
//
// Plain Kotlin (MiniJson, no Android classes) so the tests can run it.
package com.husky701.dash

class MotoScan(
    private val send: (String) -> Unit,
    private val clock: () -> Long,
) {
    class Ecu(val tx: Int, val rx: Int, val uds: Boolean) {
        val label get() = "%03X %s".format(tx, if (uds) "UDS" else "OBD")
        fun args() = "\"tx\":$tx,\"rx\":$rx,\"proto\":\"${if (uds) "uds" else "obd"}\""
    }

    class Dtc(val code: String, val status: String, val mil: Boolean) {
        val text get() = describe(code)
    }

    enum class Session { OFF, STARTING, READ_ONLY, CLEAR_ALLOWED, STOPPING }

    /** What the sender said about MotoScan on this connection. */
    enum class Support { UNKNOWN, YES, NO }

    var support = Support.UNKNOWN
        private set
    val supported get() = support == Support.YES
    /** "can" or "kline", from the sender's pong. */
    var bus: String? = null
        private set
    /** The sender's build allows clearing (MOTOSCAN_ALLOW_CLEAR). */
    var nodeClearAllowed = true
        private set
    private var pingTries = 0
    private var pingSentAt = 0L

    var session = Session.OFF
        private set
    /** What the node said when it last ended a session by itself, or the last result. */
    var status = "ENGINE OFF, IGNITION ON. TAP SCAN."
        private set
    var ecus: List<Ecu> = emptyList()
        private set
    var ecuIndex = 0
        private set
    val ecu: Ecu? get() = ecus.getOrNull(ecuIndex)
    var dtcs: List<Dtc>? = null          // null = not read yet
        private set
    var info: Map<String, String> = emptyMap()
        private set
    /** Waiting for a reply to this command, or null. */
    var waitingFor: String? = null
        private set
    val busy get() = waitingFor != null
    val on get() = session == Session.READ_ONLY || session == Session.CLEAR_ALLOWED

    private var sentAt = 0L
    private var clearArmUntil = 0L
    private var wantClearSession = false
    private var afterStart: (() -> Unit)? = null
    val clearArmed get() = clock() < clearArmUntil

    // ------------------------------------------------------------ actions (from the page)

    /** SCAN: start a read-only session if needed, find ECUs, then read codes from the first. */
    fun scanPress() = withSession(readOnly = true) { findEcus() }

    /** Hold SCAN: start a session that allows clearing (the node must be built to allow it). */
    fun clearSessionPress() {
        if (!nodeClearAllowed) { status = "NODE IS BUILT READ-ONLY"; return }
        withSession(readOnly = false) { findEcus() }
    }

    fun readPress() {
        val e = ecu ?: return scanPress()
        if (!on) return withSession(session != Session.CLEAR_ALLOWED) { readPress() }
        command("read", "{\"cmd\":\"read\",${e.args()}}", "READING CODES")
    }

    fun infoPress() {
        val e = ecu ?: return
        if (!on) return
        command("info", "{\"cmd\":\"info\",${e.args()}}", "READING ECU INFO")
    }

    fun nextEcu() {
        if (ecus.size < 2 || busy) return
        ecuIndex = (ecuIndex + 1) % ecus.size
        dtcs = null
        info = emptyMap()
        readPress()
    }

    /** CLEAR: twice within 5 s, in a session that allows clearing. */
    fun clearPress() {
        val e = ecu ?: return
        if (session != Session.CLEAR_ALLOWED) { status = "HOLD SCAN FOR A CLEARING SESSION"; return }
        val now = clock()
        if (now >= clearArmUntil) { clearArmUntil = now + 5000; status = "TAP CLEAR AGAIN TO CLEAR ${e.label}"; return }
        clearArmUntil = 0
        command("clear", "{\"cmd\":\"clear\",${e.args()}}", "CLEARING CODES")
    }

    /** STOP, leaving the page, or the engine starting. */
    fun stop(why: String? = null) {
        if (session == Session.OFF) return
        send("{\"cmd\":\"diag\",\"on\":false}")
        session = Session.STOPPING
        waitingFor = "diag"
        sentAt = clock()
        afterStart = null
        if (why != null) status = why
    }

    // ------------------------------------------------------------ housekeeping

    /** Call every tick. linkUp: BLE connected and the sender has the MotoScan characteristics. */
    fun tick(linkUp: Boolean) {
        if (!linkUp) {
            if (session != Session.OFF || busy) status = "LINK LOST"
            reset()
            support = Support.UNKNOWN      // ask again on the next connect (the firmware may have changed)
            pingTries = 0
            return
        }
        if (support == Support.UNKNOWN && (pingTries == 0 || clock() - pingSentAt > PING_TIMEOUT_MS)) {
            if (pingTries >= PING_TRIES) support = Support.NO
            else {
                pingTries++
                pingSentAt = clock()
                send("{\"cmd\":\"ping\"}")
            }
        }
        if (busy && clock() - sentAt > REPLY_TIMEOUT_MS) {
            status = "NO REPLY FROM NODE"
            if (session == Session.STARTING || session == Session.STOPPING) session = Session.OFF
            waitingFor = null
            afterStart = null
        }
    }

    private fun reset() {
        session = Session.OFF
        waitingFor = null
        afterStart = null
        clearArmUntil = 0
    }

    // ------------------------------------------------------------ node replies

    /** One JSON line from the node (DiagEvt). */
    fun onLine(line: String) {
        @Suppress("UNCHECKED_CAST")
        val m = runCatching { MiniJson.parse(line) as? Map<String, Any?> }.getOrNull() ?: return
        val evt = m["evt"] as? String ?: return
        when (evt) {
            "pong" -> onPong(m)
            "diag" -> onDiag(m)
            "scan" -> if (waitingFor == "scan") onScan(m)
            "dtcs" -> if (waitingFor == "read") onDtcs(m)
            "info" -> if (waitingFor == "info") onInfo(m)
            "cleared" -> if (waitingFor == "clear") {
                waitingFor = null
                status = "CODES CLEARED"
                readPress()
            }
            "error" -> onError(m)
        }
    }

    private fun onPong(m: Map<String, Any?>) {
        val proto = (m["proto"] as? Double)?.toInt()
        support = if (m["scan"] == true && proto == PROTOCOL) Support.YES else Support.NO
        bus = m["bus"] as? String
        nodeClearAllowed = m["clearAllowed"] != false
    }

    private fun onDiag(m: Map<String, Any?>) {
        val on = m["on"] == true
        if (!on) {
            val reason = m["reason"] as? String
            if (session != Session.STOPPING && reason != null) status = "SESSION ENDED: ${reason.uppercase()}"
            else if (session == Session.STOPPING && waitingFor == "diag") status = "SESSION STOPPED"
            reset()
            return
        }
        if (waitingFor == "diag") waitingFor = null
        session = if (m["readOnly"] == false) Session.CLEAR_ALLOWED else Session.READ_ONLY
        if (wantClearSession && session == Session.READ_ONLY) {
            // node built with MOTOSCAN_ALLOW_CLEAR 0: say so, and wait for SCAN rather than carry on
            afterStart = null
            status = "NODE ALLOWS READ-ONLY ONLY"
            return
        }
        status = if (session == Session.CLEAR_ALLOWED) "SESSION ON - CLEARING ALLOWED" else "SESSION ON - READ ONLY"
        afterStart?.let { afterStart = null; it() }
    }

    private fun onScan(m: Map<String, Any?>) {
        waitingFor = null
        ecus = (m["ecus"] as? List<*>).orEmpty().mapNotNull { e ->
            val o = e as? Map<*, *> ?: return@mapNotNull null
            val tx = (o["tx"] as? Double)?.toInt() ?: return@mapNotNull null
            val rx = (o["rx"] as? Double)?.toInt() ?: return@mapNotNull null
            Ecu(tx, rx, o["proto"] == "uds")
        }
        ecuIndex = 0
        dtcs = null
        info = emptyMap()
        val frames = (m["framesSeen"] as? Double)?.toInt() ?: 0
        if (ecus.isEmpty()) {
            status = if (frames == 0) "NO CAN TRAFFIC - IGNITION ON?" else "NO ECU ANSWERED"
            return
        }
        status = "${ecus.size} ECU${if (ecus.size == 1) "" else "S"} FOUND"
        readPress()
    }

    private fun onDtcs(m: Map<String, Any?>) {
        waitingFor = null
        dtcs = (m["dtcs"] as? List<*>).orEmpty().mapNotNull { d ->
            val o = d as? Map<*, *> ?: return@mapNotNull null
            Dtc(o["code"] as? String ?: return@mapNotNull null, o["status"] as? String ?: "", o["mil"] == true)
        }
        status = when (val n = dtcs?.size ?: 0) {
            0 -> "NO FAULT CODES  (${ecu?.label})"
            else -> "$n FAULT CODE${if (n == 1) "" else "S"}  (${ecu?.label})"
        }
    }

    private fun onInfo(m: Map<String, Any?>) {
        waitingFor = null
        info = (m["info"] as? Map<*, *>).orEmpty().entries.associate { (k, v) -> k.toString() to v.toString() }
        status = if (info.isEmpty()) "ECU GAVE NO INFO" else "ECU INFO READ"
    }

    private fun onError(m: Map<String, Any?>) {
        val cmd = m["cmd"] as? String
        if (cmd != null && cmd != waitingFor) return
        val wasStarting = session == Session.STARTING
        waitingFor = null
        afterStart = null
        if (wasStarting) session = Session.OFF
        val msg = (m["msg"] as? String ?: m["code"] as? String ?: "error").uppercase()
        val nrc = (m["nrc"] as? Double)?.toInt()
        status = if (nrc != null) "$msg (NRC %02X)".format(nrc) else msg
    }

    // ------------------------------------------------------------ plumbing

    private fun withSession(readOnly: Boolean, then: () -> Unit) {
        if (busy) return
        val want = if (readOnly) Session.READ_ONLY else Session.CLEAR_ALLOWED
        if (session == want) return then()
        if (on) {
            // read-only can't change mid-session: stop first, then press again
            status = "STOP THE SESSION FIRST"
            return
        }
        wantClearSession = !readOnly
        session = Session.STARTING
        afterStart = then
        ecus = emptyList()
        dtcs = null
        info = emptyMap()
        waitingFor = "diag"
        sentAt = clock()
        status = if (readOnly) "STARTING READ-ONLY SESSION" else "STARTING CLEARING SESSION"
        send("{\"cmd\":\"diag\",\"on\":true,\"readOnly\":$readOnly}")
    }

    private fun findEcus() = command("scan", "{\"cmd\":\"scan\"}", "FINDING ECUS")

    private fun command(name: String, json: String, doing: String) {
        if (busy) return
        waitingFor = name
        sentAt = clock()
        status = doing
        send(json)
    }

    companion object {
        /** Long enough for a UDS session with response-pending replies, or a full scan. */
        const val REPLY_TIMEOUT_MS = 12_000L
        /** The MotoScan JSON protocol this app speaks (MOTOSCAN_PROTOCOL in the sender). */
        const val PROTOCOL = 1
        const val PING_TIMEOUT_MS = 3_000L
        const val PING_TRIES = 3

        /** Generic SAE J2012 meanings. KTM/Husqvarna-specific codes: add from the 690/701 service manual. */
        private val GENERIC = mapOf(
            "P0105" to "MAP sensor circuit",
            "P0110" to "Intake air temp sensor circuit",
            "P0112" to "Intake air temp sensor low",
            "P0113" to "Intake air temp sensor high",
            "P0115" to "Coolant temp sensor circuit",
            "P0117" to "Coolant temp sensor low",
            "P0118" to "Coolant temp sensor high",
            "P0120" to "Throttle position sensor A circuit",
            "P0122" to "Throttle position sensor A low",
            "P0123" to "Throttle position sensor A high",
            "P0130" to "O2 sensor circuit (B1 S1)",
            "P0135" to "O2 sensor heater circuit (B1 S1)",
            "P0201" to "Injector circuit, cylinder 1",
            "P0230" to "Fuel pump primary circuit",
            "P0335" to "Crankshaft position sensor A",
            "P0351" to "Ignition coil A circuit",
            "P0500" to "Vehicle speed sensor",
            "P0507" to "Idle speed higher than expected",
            "P0560" to "System voltage",
            "P0562" to "System voltage low",
            "P0563" to "System voltage high",
            "P0601" to "ECU memory checksum error",
            "P2122" to "Throttle/pedal sensor D low",
            "P2123" to "Throttle/pedal sensor D high",
            "P2135" to "Throttle sensor A/B correlation",
        )

        fun describe(code: String): String {
            val base = code.substringBefore('-').uppercase()
            GENERIC[base]?.let { return it }
            if (base.length != 5) return "Unknown code"
            val area = when (base[0]) {
                'P' -> "Engine"; 'C' -> "Chassis (ABS)"; 'B' -> "Body"; 'U' -> "Network"; else -> "Unknown"
            }
            return if (base[1] == '1' || base[1] == '3') "$area - KTM specific (service manual)" else "$area - generic code"
        }
    }
}
