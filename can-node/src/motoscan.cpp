#include "motoscan.h"
#include <ArduinoJson.h>
#include "ble_link.h"
#include "config.h"
#include "isotp.h"

MotoScan motoScan;

namespace {

CanBus  *s_can  = nullptr;
BleLink *s_ble  = nullptr;
MotoScan::FrameSink s_sink = nullptr;

bool     s_abort = false;           // rpm seen during diagnostic mode
bool     s_readOnly = true;         // this session: no clear, no raw requests
bool     s_engineRunning = false;   // as passed to poll()
uint32_t s_lastActivity = 0;
uint8_t  s_buf[1024];

struct Ecu {
    uint16_t tx;
    uint16_t rx;
    bool uds;
};

// ---------------- sniff table ----------------
struct SniffEntry {
    uint16_t id;
    uint8_t  dlc;
    uint8_t  d[8];
    bool     dirty;
};
SniffEntry s_tab[DIAG_SNIFF_MAX_IDS];
int     s_tabN = 0;
int     s_tabNext = 0;
bool    s_sniff = false;
int32_t s_sniffFilter = -1;

// ---------------- helpers ----------------
String toHex(const uint8_t *d, size_t n) {
    static const char *H = "0123456789ABCDEF";
    String s;
    s.reserve(n * 2);
    for (size_t i = 0; i < n; i++) {
        s += H[d[i] >> 4];
        s += H[d[i] & 0x0F];
    }
    return s;
}

int fromHex(const char *hex, uint8_t *out, size_t max) {
    size_t n = 0;
    int hi = -1;
    for (const char *p = hex; *p; p++) {
        const char c = *p;
        int v;
        if (c >= '0' && c <= '9') v = c - '0';
        else if (c >= 'a' && c <= 'f') v = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') v = c - 'A' + 10;
        else if (c == ' ' || c == ':' || c == '-') continue;
        else return -1;
        if (hi < 0) hi = v;
        else {
            if (n >= max) return -1;
            out[n++] = (uint8_t)((hi << 4) | v);
            hi = -1;
        }
    }
    return hi < 0 ? (int)n : -1;
}

void send(JsonDocument &doc) {
    String s;
    serializeJson(doc, s);
    s += '\n';
    if (s_ble) s_ble->sendDiag(s);
}

// Every frame read while waiting for a reply goes through the normal frame handler (decoder,
// SD log, sniffer), and is checked for engine rpm.
bool frameHook(const CanFrame &f) {
    if (s_sink) s_sink(f);
    if (f.id == DIAG_RPM_ID && f.dlc >= 2 && ((f.data[0] << 8) | f.data[1]) > 0) {
        s_abort = true;
        return false;
    }
    return true;
}

int request(const Ecu &e, const uint8_t *req, size_t len, uint32_t timeout = DIAG_TIMEOUT_MS) {
    if (s_abort) return IsoTp::ERR_ABORT;
    CanFrame f;
    while (s_can->read(f)) {            // hand over anything already queued, not drop it
        if (!frameHook(f)) return IsoTp::ERR_ABORT;
    }
    const int sent = IsoTp::send(*s_can, e.tx, req, len);
    if (sent < 0) return sent;
    const uint32_t fc = (e.tx == DIAG_OBD_FUNCTIONAL_ID) ? (uint32_t)(e.rx - 8) : e.tx;
    uint32_t to = timeout;
    while (true) {
        const int n = IsoTp::receive(*s_can, frameHook, e.rx, fc, s_buf, sizeof(s_buf), to);
        if (n >= 3 && s_buf[0] == 0x7F && s_buf[1] == req[0] && s_buf[2] == 0x78) {
            to = DIAG_PENDING_MS;       // NRC 0x78: response pending
            continue;
        }
        return n;
    }
}

bool positive(int n, uint8_t sid) { return n > 0 && s_buf[0] == (uint8_t)(sid + 0x40); }

int nrcOf(int n, uint8_t sid) {
    return (n >= 3 && s_buf[0] == 0x7F && s_buf[1] == sid) ? s_buf[2] : -1;
}

const char *nrcName(int nrc) {
    switch (nrc) {
    case 0x10: return "generalReject";
    case 0x11: return "serviceNotSupported";
    case 0x12: return "subFunctionNotSupported";
    case 0x13: return "incorrectMessageLength";
    case 0x21: return "busyRepeatRequest";
    case 0x22: return "conditionsNotCorrect";
    case 0x24: return "requestSequenceError";
    case 0x31: return "requestOutOfRange";
    case 0x33: return "securityAccessDenied";
    case 0x7E: return "subFunctionNotSupportedInActiveSession";
    case 0x7F: return "serviceNotSupportedInActiveSession";
    default:   return "negativeResponse";
    }
}

void setError(JsonDocument &out, const char *cmd, const char *code, const char *msg) {
    out["evt"] = "error";
    out["cmd"] = cmd;
    out["code"] = code;
    out["msg"] = msg;
}

void setRequestError(JsonDocument &out, const char *cmd, int n, uint8_t sid) {
    const int nrc = nrcOf(n, sid);
    if (nrc >= 0) {
        setError(out, cmd, "nrc", nrcName(nrc));
        out["nrc"] = nrc;
    } else if (n == IsoTp::ERR_TIMEOUT) {
        setError(out, cmd, "timeout", "No response from ECU");
    } else if (n < 0) {
        setError(out, cmd, IsoTp::errName(n), IsoTp::errName(n));
    } else {
        setError(out, cmd, "unexpected", "Unexpected response");
        out["data"] = toHex(s_buf, n);
    }
}

String dtcCode(uint8_t a, uint8_t b) {
    static const char L[] = "PCBU";
    char s[6];
    snprintf(s, sizeof(s), "%c%X%X%02X", L[a >> 6], (a >> 4) & 0x03, a & 0x0F, b);
    return String(s);
}

void addObdDtcs(JsonArray arr, int n, const char *status) {
    int start = 1;                      // CAN OBD reply: 0x43/0x47 <count> <hi lo>...
    if (n >= 2 && (n - 2) % 2 == 0 && s_buf[1] * 2 == n - 2) start = 2;
    for (int i = start; i + 1 < n; i += 2) {
        if (s_buf[i] == 0 && s_buf[i + 1] == 0) continue;
        JsonObject o = arr.add<JsonObject>();
        o["code"] = dtcCode(s_buf[i], s_buf[i + 1]);
        o["status"] = status;
        o["raw"] = toHex(s_buf + i, 2);
    }
}

String printable(const uint8_t *d, size_t n) {
    String s;
    for (size_t i = 0; i < n; i++)
        if (d[i] >= 0x20 && d[i] < 0x7F) s += (char)d[i];
    s.trim();
    return s;
}

// ---------------- diagnostic services ----------------
void doScan(JsonDocument &out) {
    out["evt"] = "scan";
    JsonArray arr = out["ecus"].to<JsonArray>();
    bool found[8] = {false};

    // 1) OBD-II broadcast: who answers mode 01?
    CanFrame f;
    while (s_can->read(f)) frameHook(f);
    const uint8_t obdReq[] = {0x01, 0x00};
    IsoTp::send(*s_can, DIAG_OBD_FUNCTIONAL_ID, obdReq, sizeof(obdReq));
    const uint32_t t0 = millis();
    uint32_t framesSeen = 0;
    while (millis() - t0 < 300 && !s_abort) {
        if (!s_can->readWait(f, 50)) continue;
        framesSeen++;
        if (!frameHook(f)) break;
        if (f.id >= 0x7E8 && f.id <= 0x7EF && !found[f.id - 0x7E8]) {
            const int i = f.id - 0x7E8;
            found[i] = true;
            JsonObject o = arr.add<JsonObject>();
            o["tx"] = 0x7E0 + i;
            o["rx"] = f.id;
            o["proto"] = "obd";
        }
    }

    // 2) UDS tester present on each physical address not already found
    for (int i = 0; i < 8 && !s_abort; i++) {
        if (found[i]) continue;
        const Ecu e{(uint16_t)(0x7E0 + i), (uint16_t)(0x7E8 + i), true};
        const uint8_t tp[] = {0x3E, 0x00};
        const int n = request(e, tp, sizeof(tp), 120);
        if (n > 0 && (s_buf[0] == 0x7E || s_buf[0] == 0x7F)) {
            JsonObject o = arr.add<JsonObject>();
            o["tx"] = e.tx;
            o["rx"] = e.rx;
            o["proto"] = "uds";
        }
    }
    out["framesSeen"] = framesSeen;
}

void doRead(const Ecu &e, JsonDocument &out) {
    out["ecu"] = e.tx;
    if (!e.uds) {
        const uint8_t m03[] = {0x03};
        int n = request(e, m03, 1);
        if (!positive(n, 0x03)) return setRequestError(out, "read", n, 0x03);
        out["evt"] = "dtcs";
        JsonArray arr = out["dtcs"].to<JsonArray>();
        addObdDtcs(arr, n, "stored");
        const uint8_t m07[] = {0x07};
        n = request(e, m07, 1);
        if (positive(n, 0x07)) addObdDtcs(arr, n, "pending");
        return;
    }

    uint8_t req[] = {0x19, 0x02, 0xFF};     // reportDTCByStatusMask
    int n = request(e, req, sizeof(req));
    if (nrcOf(n, 0x19) == 0x31) {
        req[2] = 0x0D;                      // mask refused: testFailed | pending | confirmed
        n = request(e, req, sizeof(req));
    }
    if (!positive(n, 0x19)) return setRequestError(out, "read", n, 0x19);

    out["evt"] = "dtcs";
    JsonArray arr = out["dtcs"].to<JsonArray>();
    for (int i = 3; i + 3 < n; i += 4) {
        const uint8_t st = s_buf[i + 3];
        if (st == 0) continue;
        JsonObject o = arr.add<JsonObject>();
        char ft[4];
        snprintf(ft, sizeof(ft), "%02X", s_buf[i + 2]);
        o["code"] = dtcCode(s_buf[i], s_buf[i + 1]) + "-" + ft;
        o["raw"] = toHex(s_buf + i, 3);
        o["statusByte"] = st;
        if (st & 0x08) o["status"] = "confirmed";
        else if (st & 0x04) o["status"] = "pending";
        else if (st & 0x01) o["status"] = "active";
        else o["status"] = "history";
        o["mil"] = (st & 0x80) != 0;
    }
}

void doClear(const Ecu &e, JsonDocument &out) {
    out["ecu"] = e.tx;
    if (s_readOnly) {
        setError(out, "clear", "read_only", "Read-only session - restart diagnostic mode with clearing allowed");
        return;
    }
    // The bike broadcasts rpm on 0x120; the decoder and the frame hook both watch it.
    if (s_engineRunning || s_abort) {
        setError(out, "clear", "engine_running", "Engine is running - switch it off (ignition on) and try again");
        return;
    }
    int n;
    uint8_t sid;
    if (!e.uds) {
        const uint8_t m04[] = {0x04};
        sid = 0x04;
        n = request(e, m04, 1);
    } else {
        const uint8_t ext[] = {0x10, 0x03};     // extended session, ignored if refused
        request(e, ext, sizeof(ext));
        const uint8_t clr[] = {0x14, 0xFF, 0xFF, 0xFF};
        sid = 0x14;
        n = request(e, clr, sizeof(clr), 3000);
    }
    if (!positive(n, sid)) return setRequestError(out, "clear", n, sid);
    out["evt"] = "cleared";
    out["ok"] = true;
}

void doInfo(const Ecu &e, JsonDocument &out) {
    out["evt"] = "info";
    out["ecu"] = e.tx;
    JsonObject info = out["info"].to<JsonObject>();
    if (!e.uds) {
        const uint8_t vin[] = {0x09, 0x02};
        const int n = request(e, vin, sizeof(vin));
        if (positive(n, 0x09) && n > 3) info["VIN"] = printable(s_buf + 3, n - 3);
        return;
    }
    struct Did { uint16_t id; const char *name; };
    static const Did dids[] = {
        {0xF190, "VIN"}, {0xF187, "Part number"}, {0xF189, "Software version"}, {0xF18C, "Serial number"},
    };
    for (const auto &d : dids) {
        const uint8_t req[] = {0x22, (uint8_t)(d.id >> 8), (uint8_t)(d.id & 0xFF)};
        const int n = request(e, req, sizeof(req));
        if (positive(n, 0x22) && n > 3) {
            const String v = printable(s_buf + 3, n - 3);
            info[d.name] = v.length() ? v : toHex(s_buf + 3, n - 3);
        }
    }
}

void doRaw(const Ecu &e, const char *hex, JsonDocument &out) {
    uint8_t req[8];
    out["ecu"] = e.tx;
    if (s_readOnly) return setError(out, "raw", "read_only", "Raw requests need a session with clearing allowed");
    const int len = fromHex(hex ? hex : "", req, sizeof(req));
    if (len <= 0 || len > 7) return setError(out, "raw", "bad_data", "Data must be 1-7 bytes of hex");
    const int n = request(e, req, len);
    if (n < 0) return setRequestError(out, "raw", n, req[0]);
    out["evt"] = "raw";
    out["req"] = toHex(req, len);
    out["data"] = toHex(s_buf, n);
}

// ---------------- mode changes ----------------
void leaveDiag(const char *why) {
    if (!s_can->diagActive()) return;
    s_can->exitDiag();
    s_abort = false;
    Serial.printf("# MotoScan: diagnostic mode off (%s), listen-only again\n", why);
    JsonDocument out;
    out["evt"] = "diag";
    out["on"] = false;
    out["reason"] = why;
    send(out);
}

void enterDiag(bool blocked, bool readOnly, JsonDocument &out) {
    if (s_engineRunning) return setError(out, "diag", "engine_running", "Switch the engine off (ignition on) first");
    if (blocked) return setError(out, "diag", "busy", "Not available in SIM or update mode");
    // Read-only is fixed for the whole session: to allow clearing, stop and start again.
    if (s_can->diagActive() && s_readOnly != readOnly)
        return setError(out, "diag", "session_active", "Stop diagnostic mode before changing read-only");
    if (!s_can->diagActive()) {
        s_abort = false;
        s_readOnly = readOnly;
        if (!s_can->enterDiag()) return setError(out, "diag", "can_failed", "CAN controller would not start");
        Serial.println("# MotoScan: diagnostic mode ON (engine off, node may transmit)");
    }
    out["evt"] = "diag";
    out["on"] = true;
    out["readOnly"] = s_readOnly;
}

void pumpSniff(uint32_t now) {
    static uint32_t last = 0;
    if (now - last < DIAG_SNIFF_MS) return;
    last = now;
    JsonDocument out;
    out["evt"] = "frames";
    JsonArray fa = out["f"].to<JsonArray>();
    int count = 0;
    for (int k = 0; k < s_tabN && count < DIAG_SNIFF_BATCH; k++) {
        SniffEntry &e = s_tab[(s_tabNext + k) % s_tabN];
        if (!e.dirty) continue;
        e.dirty = false;
        JsonArray fr = fa.add<JsonArray>();
        fr.add(e.id);
        fr.add(toHex(e.d, e.dlc));
        count++;
    }
    if (s_tabN) s_tabNext = (s_tabNext + 1) % s_tabN;
    if (count) send(out);
}

void handle(const String &line, uint32_t now, bool blocked) {
    JsonDocument in, out;
    if (deserializeJson(in, line)) {
        setError(out, "", "bad_json", "Bad JSON");
        send(out);
        return;
    }
    s_lastActivity = now;
    const char *cmd = in["cmd"] | "";
    const Ecu e{(uint16_t)(in["tx"] | 0x7E0), (uint16_t)(in["rx"] | 0x7E8),
                strcmp(in["proto"] | "obd", "uds") == 0};

    if (!strcmp(cmd, "ping")) {
        // Capabilities: the app shows its MOTOSCAN page only if "scan" is true (see README).
        out["evt"] = "pong";
        out["proto"] = MOTOSCAN_PROTOCOL;
        out["scan"] = true;
        out["bus"] = MOTOSCAN_BUS;
        out["fw"] = FW_VERSION;
        out["bike"] = BIKE_NAME;
        out["bitrate"] = 500;
        out["diag"] = s_can->diagActive();
        out["readOnly"] = s_readOnly;
        out["clearAllowed"] = (bool)MOTOSCAN_ALLOW_CLEAR;
        out["sniff"] = s_sniff;
    } else if (!strcmp(cmd, "diag")) {
        // Read-only unless the phone asks otherwise, and always read-only if the build says so.
        const bool readOnly = !MOTOSCAN_ALLOW_CLEAR || (in["readOnly"] | true);
        if (in["on"] | false) enterDiag(blocked, readOnly, out);
        else if (s_can->diagActive()) {
            leaveDiag("asked by phone");
            return;                     // leaveDiag sends the reply
        } else {
            out["evt"] = "diag";
            out["on"] = false;
        }
    } else if (!strcmp(cmd, "sniff")) {
        s_sniff = in["on"] | false;
        s_sniffFilter = in["id"] | -1;
        s_tabN = 0;
        s_tabNext = 0;
        out["evt"] = "sniff";
        out["on"] = s_sniff;
    } else if (!s_can->diagActive()) {
        setError(out, cmd, "diag_off", "Start diagnostic mode first");
    } else if (!strcmp(cmd, "scan")) doScan(out);
    else if (!strcmp(cmd, "read")) doRead(e, out);
    else if (!strcmp(cmd, "clear")) doClear(e, out);
    else if (!strcmp(cmd, "info")) doInfo(e, out);
    else if (!strcmp(cmd, "raw")) doRaw(e, in["data"] | "", out);
    else setError(out, cmd, "unknown_cmd", "Unknown command");

    send(out);
    if (s_abort) leaveDiag("engine started");
}

}  // namespace

void MotoScan::begin(CanBus *can, BleLink *ble, FrameSink sink) {
    s_can = can;
    s_ble = ble;
    s_sink = sink;
}

void MotoScan::poll(uint32_t now, bool engineRunning, bool blocked) {
    if (!s_can || !s_ble) return;
    s_engineRunning = engineRunning;

    String line;
    while (s_ble->takeDiagCommand(line)) handle(line, now, blocked);

    const bool listening = s_ble->diagListening();
    if (s_can->diagActive()) {
        const char *why = nullptr;
        if (s_abort || engineRunning) why = "engine started";
        else if (blocked) why = "SIM or update mode";
        else if (!listening) why = "phone gone";
        else if (now - s_lastActivity > DIAG_IDLE_MS) why = "idle timeout";
        if (why) leaveDiag(why);
    }

    if (s_sniff && !listening) s_sniff = false;
    if (s_sniff) pumpSniff(now);
}

void MotoScan::onFrame(const CanFrame &f) {
    if (!s_sniff) return;
    if (s_sniffFilter >= 0 && (int32_t)f.id != s_sniffFilter) return;
    for (int i = 0; i < s_tabN; i++) {
        SniffEntry &e = s_tab[i];
        if (e.id != f.id) continue;
        if (e.dlc != f.dlc || memcmp(e.d, f.data, f.dlc) != 0) {
            e.dlc = f.dlc;
            memcpy(e.d, f.data, f.dlc);
            e.dirty = true;
        }
        return;
    }
    if (s_tabN >= DIAG_SNIFF_MAX_IDS) return;
    SniffEntry &e = s_tab[s_tabN++];
    e.id = (uint16_t)f.id;
    e.dlc = f.dlc;
    memcpy(e.d, f.data, f.dlc);
    e.dirty = true;
}

bool MotoScan::active() const { return s_can && s_can->diagActive(); }
bool MotoScan::sniffing() const { return s_sniff; }

const char *MotoScan::stateName() const {
    if (active()) return s_sniff ? "DIAG+SNIFF" : "DIAG";
    return s_sniff ? "SNIFF" : "off";
}
