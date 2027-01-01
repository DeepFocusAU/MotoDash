// MotoDash K-Line node. ECU over K-Line -> decode -> the shared 42-byte telemetry frame over
// Bluetooth LE (the same link and frame as the 701 CAN node, ../can-node).
//
// The K-Line runs in its own task, because a wake-up or a silent ECU holds it up for half a second.
// Frames to the phone, the SD log and Wi-Fi updates stay on time whatever the ECU does.
//
// USB serial commands (115200): s = status, d = raw K-Line dump on/off, w = Wi-Fi networks in range.
#include <Arduino.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include "config.h"
#include "telemetry_packet.h"
#include "kline.h"
#include "decoder.h"
#include "status_led.h"
#include "../../can-node/src/ble_link.h"
#include "../../can-node/src/tracker.h"
#if NODE_HAS_SD
#include "../../can-node/src/sdlog.h"
#endif
#if NODE_HAS_WIFI
#include "../../can-node/src/wifi_ota.h"
#include "../../can-node/src/log_server.h"
#endif
#if NODE_HAS_TAPS
#include "../../can-node/src/taps.h"
#endif
#if NODE_HAS_GPS
#include "../../can-node/src/gps.h"
#endif

static KLine        kline;
static KLineDecoder decoder;
static BleLink      ble;
static Tracker      tracker;   // open find-my-bike beacon while parked with no phone connected
#if NODE_HAS_SD
static SdLog        sdLog;
#endif
#if NODE_HAS_GPS
static Gps          gps;
#endif
static uint8_t      seq = 0;
static uint16_t     lastVbat = TELEM_VBAT_UNKNOWN;
static bool         sim = false;
static bool         dump = false;
static volatile bool klineHold = false;     // SIM, or an upload under way: leave the bike's line alone

// One table as it came from the ECU, from the K-Line task to loop().
struct EcuTable {
    uint32_t ms;
    uint8_t  table;
    uint8_t  len;
    uint8_t  data[48];
};
static QueueHandle_t ecuQueue = nullptr;

static bool wifiActive() {
#if NODE_HAS_WIFI
    return wifiOta.active();
#else
    return false;
#endif
}

// SIM: made-up ECU tables instead of the bike's. Always in the selftest build; in the real build
// only while the phone asks for it, so the node powers up LIVE.
static bool simMode() {
#ifdef SELFTEST
    return true;
#else
    return ble.simRequested();
#endif
}

// ---------------- K-Line task ----------------
static void queueTable(uint8_t table, const uint8_t *d, int n) {
    EcuTable m;
    m.ms = millis();
    m.table = table;
    m.len = (uint8_t)min(n, (int)sizeof(m.data));
    memcpy(m.data, d, m.len);
    xQueueSend(ecuQueue, &m, 0);            // full only if loop() is stuck in an upload: drop it
}

static void klineTask(void *) {
    uint32_t lastStatus = 0, wakes = 0;
    int statusMisses = 0;
    for (;;) {
        if (klineHold) { vTaskDelay(pdMS_TO_TICKS(50)); continue; }
        const uint32_t t0 = millis();
        uint8_t d[64];
        int n = kline.readTable(d, sizeof(d));      // also wakes the ECU when needed
        if (n > 0) queueTable(kline.stats().table, d, n);

        if (kline.stats().inits != wakes) { wakes = kline.stats().inits; statusMisses = 0; }
        if (n > 0 && statusMisses < 3 && millis() - lastStatus >= KLINE_STATUS_MS) {
            lastStatus = millis();
            vTaskDelay(pdMS_TO_TICKS(10));
            n = kline.readOnce(KLINE_TABLE_STATUS, d, sizeof(d));
            if (n > 0) { statusMisses = 0; queueTable(KLINE_TABLE_STATUS, d, n); }
            else statusMisses++;                    // this ECU may not have it: stop asking
        }
        const uint32_t used = millis() - t0;
        vTaskDelay(pdMS_TO_TICKS(used < KLINE_POLL_MS ? KLINE_POLL_MS - used : 5));
    }
}

// ---------------- SD log ----------------
// In the 701 log's file format (ms,id,...), so the phone's CAN LOGS copies these too:
//   1234,K11,0BB8...        raw data bytes of table 0x11, as the ECU sent them
//   1234,DEC,3000,45,...    the decoded values (KLineDecoder::CSV_COLUMNS), every LOG_DECODED_MS
#if NODE_HAS_SD
static void logRaw(const EcuTable &m) {
    char tag[4], hex[2 * sizeof(m.data) + 1];
    snprintf(tag, sizeof(tag), "%c%02X", sim ? 'S' : 'K', m.table);
    for (uint8_t i = 0; i < m.len; i++) snprintf(hex + 2 * i, 3, "%02X", m.data[i]);
    hex[2 * m.len] = 0;
    sdLog.logText(tag, hex, m.ms);
}
static void logDecoded(uint32_t now) {
    static uint32_t last = 0;
    static char lastFile[16] = "";
    if (sdLog.state() == SdLog::State::Logging && strcmp(lastFile, sdLog.fileName()) != 0 &&
        sdLog.fileName()[0] == 'L') {               // a new file: say what made it
        strlcpy(lastFile, sdLog.fileName(), sizeof(lastFile));
        sdLog.logText("INF", "fw " FW_VERSION ", " BIKE_NAME ", " BOARD_NAME, now);
        sdLog.logText("COL", KLineDecoder::CSV_COLUMNS, now);
    }
    if (now - last < LOG_DECODED_MS || !decoder.fresh(now)) return;
    last = now;
    char s[96];
    decoder.csv(s, sizeof(s), now);
    sdLog.logText(sim ? "SIM" : "DEC", s, now);
}
#endif

static void takeTable(const EcuTable &m) {
    decoder.feed(m.table, m.data, m.len, m.ms);
#if NODE_HAS_SD
    logRaw(m);
#endif
}

// Tables 0x11 and 0xD1 as the ECU would send them, for a bike revving and riding along.
static void simTables(uint32_t now) {
    static uint32_t last = 0, lastStatus = 0;
    if (now - last < KLINE_POLL_MS) return;
    last = now;
    const float rev = 0.5f + 0.5f * sinf(now / 1000.0f * 0.6f);
    const float kmh = rev * 90;
    const int g = kmh < 20 ? 1 : kmh < 35 ? 2 : kmh < 50 ? 3 : kmh < 65 ? 4 : kmh < 80 ? 5 : 6;
    const uint16_t rpm = (uint16_t)max(1500.0f, floorf(kmh) * GearCalc::rpmPerKmh(g));
    EcuTable m = {now, KLINE_TABLE, 20, {0}};
    uint8_t *d = m.data;
    d[0] = rpm >> 8; d[1] = rpm & 0xFF;
    d[2] = (uint8_t)(27 + rev * 200);
    d[3] = (uint8_t)(rev * KLINE_TPS_RAW_MAX);
    d[5] = 40 + 85;                       // 85 degC
    d[7] = 40 + 30;                       // 30 degC
    d[9] = (uint8_t)(35 + rev * 60);      // kPa
    d[12] = 138;                          // 13.8 V
    d[13] = (uint8_t)kmh;          // km/h
    takeTable(m);
    if (now - lastStatus >= KLINE_STATUS_MS) {
        lastStatus = now;
        EcuTable s = {now, KLINE_TABLE_STATUS, 6, {0, 0, 0, 0, 1, 0}};
        takeTable(s);
    }
}

// ---------------- Telemetry ----------------
static uint16_t readVbatMv(uint32_t now) {
    if (decoder.fresh(now) && decoder.ecuVbatMv() > 0) return decoder.ecuVbatMv();
#if PIN_VBAT >= 0
    uint32_t sum = 0;
    for (int i = 0; i < VBAT_SAMPLES; i++) sum += analogReadMilliVolts(PIN_VBAT);
    const float mv = (float)sum / VBAT_SAMPLES * (VBAT_R_TOP + VBAT_R_BOTTOM) / VBAT_R_BOTTOM * VBAT_CAL;
    if (mv >= VBAT_MIN_VALID_MV) return (uint16_t)min(mv, 65000.0f);
#endif
    return TELEM_VBAT_UNKNOWN;
}

static void sendTelemetry(uint32_t now) {
    TelemetryPayload p;
    decoder.fill(p, now);
    p.seq = seq++;
    p.reserved = sim ? TELEM_RES_NODE_SIM : 0;
    p.vbat_mV = lastVbat = readVbatMv(now);
#if NODE_HAS_GPS
    p.gps_sats = gps.satellites();
    if (gps.hasTime()) {
        p.clock_hour     = gps.localHour();
        p.clock_min      = gps.localMinute();
        p.gps_lat_e7     = gps.latE7();
        p.gps_lon_e7     = gps.lonE7();
        p.gps_speed_dkmh = (uint16_t)lroundf(gps.kmh() * 10.0f);
        p.gps_course_dd  = (uint16_t)lroundf(gps.courseDeg() * 10.0f);
        p.gps_fix        = 1;
        p.gps_day        = gps.localDay();
        p.gps_alt_m      = gps.altitudeM();
        p.gps_hdop_dx10  = gps.hdopX10();
    }
#endif
    const uint16_t crc = telem_crc16((const uint8_t *)&p, TELEM_PAYLOAD_LEN);
    uint8_t frame[TELEM_FRAME_LEN];
    frame[0] = TELEM_SYNC0;
    frame[1] = TELEM_SYNC1;
    memcpy(&frame[2], &p, TELEM_PAYLOAD_LEN);
    frame[2 + TELEM_PAYLOAD_LEN] = (uint8_t)(crc & 0xFF);
    frame[3 + TELEM_PAYLOAD_LEN] = (uint8_t)(crc >> 8);
    ble.sendFrame(frame, sizeof(frame));
}

// ---------------- Status LED (D32 Pro) ----------------
static volatile LedMode ledMode = LedMode::NoEcu;
#ifdef PIN_STATUS_LED
// Its own task, so the pattern keeps going while loop() is busy with an upload or a log copy.
static void ledTask(void *) {
    pinMode(PIN_STATUS_LED, OUTPUT);
    for (;;) {
        digitalWrite(PIN_STATUS_LED, ledPattern(ledMode, millis()) ? LOW : HIGH);   // on = LOW
        vTaskDelay(pdMS_TO_TICKS(20));
    }
}
#endif
static const char *ledName(LedMode m) {
    static const char *const names[] = {"good", "good, no phone", "NO ECU", "SD FAULT", "sim", "wifi", "updating"};
    return names[(int)m];
}
static LedMode workOutLed(uint32_t now) {
#if NODE_HAS_WIFI
    if (wifiOta.state() == WifiOta::State::Updating) return LedMode::Updating;
#endif
    if (wifiActive()) return LedMode::Wifi;
    if (sim) return LedMode::Sim;
    if (!decoder.fresh(now)) return LedMode::NoEcu;
#if NODE_HAS_SD
    if (sdLog.state() == SdLog::State::Failed || sdLog.state() == SdLog::State::NoCard) return LedMode::SdFault;
#endif
    return ble.connected() ? LedMode::Good : LedMode::NoPhone;
}

// ---------------- Wi-Fi updates and log download ----------------
static void serviceUpdates(uint32_t now) {
    uint8_t cmd;
    String ssid, pass;
    const bool got = ble.takeOtaCommand(cmd, ssid, pass);
#if NODE_HAS_WIFI
    // Made-up rpm doesn't count as a running engine.
    const bool running = !sim && decoder.fresh(now) && decoder.rpm() > 0;
    if (got) {
        if (cmd == 0) wifiOta.stop("off");
        else if (running) wifiOta.stop("refused: engine running");
        else {
            ble.setQuiet(true);             // radio to Wi-Fi first, or Wi-Fi start-up crawls
            delay(500);
            wifiOta.start(ssid.c_str(), pass.c_str());
        }
    }
    if (wifiOta.active() && wifiOta.state() != WifiOta::State::Updating && running)
        wifiOta.stop("off: engine started");
    sdLog.setPaused(wifiOta.active());      // the card is the log server's while Wi-Fi is on
    wifiOta.poll(now);                      // blocks during an upload
    ble.setQuiet(wifiOta.active());

    static uint32_t sentSeq = 0;
    if (wifiOta.statusSeq() != sentSeq) {
        sentSeq = wifiOta.statusSeq();
        ble.setOtaStatus(wifiOta.status());
    }
#else
    (void)now;
    if (got) ble.setOtaStatus("no Wi-Fi update on this board: upload over USB-C");
#endif
}

static void printStatus(uint32_t now) {
    const KLineStats &k = kline.stats();
    Serial.printf("# %s %s fw %s | K-Line %s table=0x%02X inits=%lu replies=%lu timeouts=%lu badsum=%lu | ",
                  BIKE_NAME, sim ? "SIM" : "LIVE", FW_VERSION, decoder.fresh(now) ? "OK" : "NO DATA", k.table,
                  (unsigned long)k.inits, (unsigned long)k.replies, (unsigned long)k.timeouts,
                  (unsigned long)k.badSum);
    decoder.print();
    Serial.printf(" | vbat=%umV ble=%s sent=%lu led=%s\n", lastVbat, ble.connected() ? "on" : "off",
                  (unsigned long)ble.framesSent(), ledName(ledMode));
#if NODE_HAS_SD
    Serial.printf("# SD %s file=%s size=%lukB dropped=%lu old-deleted=%lu\n", sdLog.stateName(), sdLog.fileName(),
                  (unsigned long)sdLog.kBytes(), (unsigned long)sdLog.dropped(), (unsigned long)sdLog.deleted());
#endif
#if NODE_HAS_GPS
    Serial.printf("# GPS %s sats=%u\n", gps.statusName(), gps.satellites());
#endif
#if NODE_HAS_WIFI
    if (wifiOta.state() != WifiOta::State::Off) Serial.printf("# UPDATE %s\n", wifiOta.status().c_str());
#endif
}

void setup() {
    kline.begin();                          // first: lets go of the K-Line
    Serial.begin(115200);
    delay(300);
    Serial.printf("\nMotoDash K-Line node fw %s, bike %s, board %s\n", FW_VERSION, BIKE_NAME, BOARD_NAME);
    analogReadResolution(12);
#ifdef PIN_STATUS_LED
    xTaskCreatePinnedToCore(ledTask, "led", 2048, nullptr, 1, nullptr, 0);
#endif
#if NODE_HAS_SD
    sdLog.begin();
#endif
#if NODE_HAS_GPS
    gps.begin();
#endif
#if NODE_HAS_TAPS
    tapsBegin();
#endif
    ble.begin();
    tracker.begin();
#if NODE_HAS_WIFI
    logServer.attach(&sdLog);
    wifiOta.noteRestart();
#else
    ble.setOtaStatus("no Wi-Fi update on this board: upload over USB-C");
#endif
    ecuQueue = xQueueCreate(16, sizeof(EcuTable));
    klineHold = simMode();
    xTaskCreatePinnedToCore(klineTask, "kline", 4096, nullptr, 2, nullptr, 1);
}

void loop() {
    const uint32_t now = millis();

    const bool wantSim = simMode();
    if (wantSim != sim) {                   // start clean, so nothing from the other source looks fresh
        sim = wantSim;
        decoder = KLineDecoder();
        Serial.println(sim ? "# mode: SIM (made-up data)" : "# mode: LIVE");
    }
    klineHold = sim;

    EcuTable m;
    while (xQueueReceive(ecuQueue, &m, 0) == pdTRUE) if (!sim) takeTable(m);
    if (sim) simTables(now);
#if NODE_HAS_GPS
    gps.poll(sdLog);
#endif
#if NODE_HAS_SD
    logDecoded(millis());
#endif

    static uint32_t nextFrame = 0;
    if ((int32_t)(now - nextFrame) >= 0) {
        sendTelemetry(millis());
        nextFrame += FRAME_MS;
        if ((int32_t)(now - nextFrame) >= 0) nextFrame = now + FRAME_MS;
    }

#if NODE_HAS_TAPS
    const int taps = tapsPoll();
    if (taps) ble.sendTaps((uint8_t)taps);
#endif
    serviceUpdates(millis());
    ledMode = workOutLed(millis());

    // Find-my-bike beacon while no phone is connected (node runs on switched power).
    tracker.update(!ble.connected() && !wifiActive(), now);

    while (Serial.available()) {
        const char c = Serial.read();
        if (c == 's') printStatus(millis());
        if (c == 'd') { dump = !dump; kline.setDump(dump); Serial.printf("# raw dump %s\n", dump ? "on" : "off"); }
#if NODE_HAS_WIFI
        if (c == 'w') wifiOta.scan();
#endif
    }
    static uint32_t lastStatus = 0;
    if (millis() - lastStatus >= 5000) { lastStatus = millis(); printStatus(lastStatus); }
    delay(1);                               // lets the K-Line task's lower-priority neighbours run
}
