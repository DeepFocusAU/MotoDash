// MotoDash K-Line node. ECU over K-Line -> decode -> the shared 42-byte telemetry frame over
// Bluetooth LE (the same link and frame as the 701 CAN node, ../can-node).
//
// USB serial commands (115200): s = status, d = raw K-Line dump on/off.
#include <Arduino.h>
#include "config.h"
#include "telemetry_packet.h"
#include "kline.h"
#include "decoder.h"
#include "../../can-node/src/ble_link.h"
#include "../../can-node/src/tracker.h"

static KLine        kline;
static KLineDecoder decoder;
static BleLink      ble;
static Tracker      tracker;   // open find-my-bike beacon while parked with no phone connected
static uint8_t      seq = 0;
static uint16_t     lastVbat = TELEM_VBAT_UNKNOWN;
static bool         sim = false;
static bool         dump = false;

// SIM: made-up ECU tables instead of the bike's. Always in the selftest build; in the real build
// only while the phone asks for it, so the node powers up LIVE.
static bool simMode() {
#ifdef SELFTEST
    return true;
#else
    return ble.simRequested();
#endif
}

// A table 0x11 as the ECU would send it, for a bike revving and riding along.
static void simTable(uint32_t now) {
    const float t = now / 1000.0f;
    const float rev = 0.5f + 0.5f * sinf(t * 0.6f);
    const uint16_t rpm = 1800 + (uint16_t)(rev * 7000);
    const uint8_t tps = (uint8_t)(rev * 100);
    uint8_t d[20] = {0};
    d[0] = rpm >> 8; d[1] = rpm & 0xFF;
    d[3] = (uint8_t)min(255, (int)(tps * 1.6f));
    d[5] = 40 + 85;                       // 85 degC
    d[7] = 40 + 30;                       // 30 degC
    d[9] = 100 - tps / 2;
    d[12] = 138;                          // 13.8 V
    d[13] = (uint8_t)(rev * 90);          // km/h
    decoder.feed(KLINE_TABLE, d, sizeof(d), now);
}

static uint16_t readVbatMv(uint32_t now) {
    if (decoder.fresh(now) && decoder.ecuVbatMv() > 0) return decoder.ecuVbatMv();
    uint32_t sum = 0;
    for (int i = 0; i < VBAT_SAMPLES; i++) sum += analogReadMilliVolts(PIN_VBAT);
    const float mv = (float)sum / VBAT_SAMPLES * (VBAT_R_TOP + VBAT_R_BOTTOM) / VBAT_R_BOTTOM * VBAT_CAL;
    if (mv < VBAT_MIN_VALID_MV) return TELEM_VBAT_UNKNOWN;
    return (uint16_t)min(mv, 65000.0f);
}

static void sendTelemetry(uint32_t now) {
    TelemetryPayload p;
    decoder.fill(p, now);
    p.seq = seq++;
    p.reserved = sim ? TELEM_RES_NODE_SIM : 0;
    p.vbat_mV = lastVbat = readVbatMv(now);
    // No GPS on this board: the phone uses its own.
    const uint16_t crc = telem_crc16((const uint8_t *)&p, TELEM_PAYLOAD_LEN);
    uint8_t frame[TELEM_FRAME_LEN];
    frame[0] = TELEM_SYNC0;
    frame[1] = TELEM_SYNC1;
    memcpy(&frame[2], &p, TELEM_PAYLOAD_LEN);
    frame[2 + TELEM_PAYLOAD_LEN] = (uint8_t)(crc & 0xFF);
    frame[3 + TELEM_PAYLOAD_LEN] = (uint8_t)(crc >> 8);
    ble.sendFrame(frame, sizeof(frame));
}

static void printStatus(uint32_t now) {
    const KLineStats &k = kline.stats();
    Serial.printf("# %s %s | K-Line %s table=0x%02X inits=%lu replies=%lu timeouts=%lu badsum=%lu | ",
                  BIKE_NAME, sim ? "SIM" : "LIVE", decoder.fresh(now) ? "OK" : "NO DATA", k.table,
                  (unsigned long)k.inits, (unsigned long)k.replies, (unsigned long)k.timeouts,
                  (unsigned long)k.badSum);
    decoder.print();
    Serial.printf(" | vbat=%umV ble=%s sent=%lu\n", lastVbat, ble.connected() ? "on" : "off",
                  (unsigned long)ble.framesSent());
}

void setup() {
    Serial.begin(115200);
    delay(300);
    Serial.printf("\nMotoDash K-Line node fw %s, bike %s\n", FW_VERSION, BIKE_NAME);
    analogReadResolution(12);
    kline.begin();
    ble.begin();
    tracker.begin();
    ble.setOtaStatus("no Wi-Fi update on the K-Line node yet: upload over USB-C");
}

void loop() {
    const uint32_t now = millis();
    sim = simMode();

    static uint32_t lastPoll = 0;
    if (now - lastPoll >= (sim ? 20u : (uint32_t)KLINE_POLL_MS)) {
        lastPoll = now;
        if (sim) simTable(now);
        else {
            uint8_t d[64];
            const int n = kline.readTable(d, sizeof(d));   // blocks for up to ~KLINE_REPLY_MS
            if (n > 0) decoder.feed(kline.stats().table, d, n, millis());
        }
    }

    static uint32_t lastFrame = 0;
    if (millis() - lastFrame >= FRAME_MS) { lastFrame = millis(); sendTelemetry(lastFrame); }

    uint8_t cmd; String ssid, pass;
    if (ble.takeOtaCommand(cmd, ssid, pass)) ble.setOtaStatus("no Wi-Fi update on the K-Line node yet: upload over USB-C");

    // Find-my-bike beacon while no phone is connected (node runs on switched power).
    tracker.update(!ble.connected(), now);

    while (Serial.available()) {
        const char c = Serial.read();
        if (c == 's') printStatus(millis());
        if (c == 'd') { dump = !dump; kline.setDump(dump); Serial.printf("# raw dump %s\n", dump ? "on" : "off"); }
    }
    static uint32_t lastStatus = 0;
    if (millis() - lastStatus >= 2000) { lastStatus = millis(); printStatus(lastStatus); }
}
