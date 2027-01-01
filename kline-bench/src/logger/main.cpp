// K-Line logger - LOLIN D32 Pro.  TX GPIO25, RX GPIO26, LED GPIO5 (on = LOW), microSD CS GPIO4.
// Serial monitor, 115200:  b bench test   s scan every table   l live log   a scan, then live   w wiring check   x stop   ? help
// Only sends wake-up, init and table-read messages. It never writes to the ECU.
#include <Arduino.h>
#include <SPI.h>
#include <SD.h>
#include <stdarg.h>
#include "kline_uart.h"
using namespace honda;

// What runs at power-up (set in platformio.ini): 0 = bench test (env:logger),
// 1 = first-ride data logger: one table scan, then live data until the key goes off (env:datalog).
#ifndef DATALOG
#define DATALOG 0
#endif
static const char AUTOSTART = DATALOG ? 'a' : 'b';
static const int PIN_TX = 25, PIN_RX = 26, PIN_LED = 5;
static const int SD_CS = 4, SD_SCK = 18, SD_MISO = 19, SD_MOSI = 23;
static const uint32_t BENCH_TARGET = 100, REPLY_MS = 150;

// ---------- LED ----------
static bool sdOk = false;
static uint32_t ledOkUntil = 0, ledFailFrom = 0;
static void led(bool on) { digitalWrite(PIN_LED, on ? LOW : HIGH); }
static void ledUpdate() {
    const uint32_t t = millis();
    if (!sdOk) { led((t / 60) & 1); return; }                                  // continuous rapid: SD error
    if (ledFailFrom && t - ledFailFrom < 900) { led(((t - ledFailFrom) / 150) % 2 == 0); return; }   // three flashes
    ledFailFrom = 0;
    if ((int32_t)(ledOkUntil - t) > 0) { led(true); return; }                  // good reply: on for 500 ms
    led(t % 2000 < 100);                                                       // slow heartbeat
}
static void ledOk() { ledOkUntil = millis() + 500; ledFailFrom = 0; }
static void ledFail() { ledOkUntil = millis(); if (!ledFailFrom) ledFailFrom = millis() | 1; }
static void waitMs(uint32_t ms) { const uint32_t t0 = millis(); do { ledUpdate(); delay(1); } while (millis() - t0 < ms); }

// ---------- SD ----------
static File file;
static uint32_t lastFlush = 0;
static void openLog(const char *prefix, const char *header) {
    if (!sdOk) { Serial.println("No SD card: results only go to this screen."); return; }
    char name[24];
    for (int i = 0; i < 1000; i++) {
        snprintf(name, sizeof(name), "/%s%03d.CSV", prefix, i);
        if (!SD.exists(name)) { file = SD.open(name, FILE_WRITE); break; }
    }
    if (!file) { sdOk = false; Serial.println("SD: could not create a file."); return; }
    file.println(header);
    file.flush();
    Serial.printf("Logging to %s\n", name);
}
static void logLine(const char *fmt, ...) {
    char s[320];
    va_list a; va_start(a, fmt); vsnprintf(s, sizeof(s), fmt, a); va_end(a);
    Serial.println(s);
    if (!file) return;
    if (file.println(s) == 0) { sdOk = false; file.close(); Serial.println("SD: write failed."); return; }
    if (millis() - lastFlush > 1000) { file.flush(); lastFlush = millis(); }
}

// ---------- K-Line ----------
enum Result { R_OK_, R_NO_ECHO, R_NO_REPLY, R_SHORT, R_BAD_SUM, R_WRONG };
static const char *const NAMES[] = {"OK", "NO_ECHO", "NO_REPLY", "SHORT_REPLY", "BAD_CHECKSUM", "WRONG_REPLY"};
static Frame rx;
static bool awake = false;
static uint8_t liveTable = 0x11;

static bool readByte(uint8_t &b, uint32_t ms) {
    const uint32_t t0 = millis();
    while (!K.available()) { if (millis() - t0 >= ms) return false; ledUpdate(); delay(1); }
    b = (uint8_t)K.read();
    return true;
}
// One wire: everything we send comes back on RX. Checking it proves TX, TIP120, line and RX.
static bool sendFrame(const uint8_t *m, int n) {
    klineFlushRx();
    K.write(m, n);
    K.flush();
    for (int i = 0; i < n; i++) { uint8_t b; if (!readByte(b, 20) || b != m[i]) return false; }
    return true;
}
static Result receive() {
    rx.clear();
    uint8_t b;
    if (!readByte(b, REPLY_MS)) return R_NO_REPLY;
    rx.add(b);
    while (!rx.complete()) {
        if (rx.badLength() || !readByte(b, 25)) return R_SHORT;
        rx.add(b);
    }
    return rx.sumOk() ? R_OK_ : R_BAD_SUM;
}
static Result readEcuTable(uint8_t t) {
    uint8_t m[5];
    rx.clear();
    if (!sendFrame(m, readTable(t, m))) return R_NO_ECHO;
    const Result r = receive();
    if (r != R_OK_) return r;
    return rx.n >= 5 && rx.b[0] == ADDR_TOOL && rx.b[2] == CMD_READ_TABLE && rx.b[3] == t ? R_OK_ : R_WRONG;
}
static bool wake() {
    static bool useB = false;
    klineLow(true);  waitMs(WAKE_LOW_MS);
    klineLow(false); waitMs(WAKE_HIGH_MS);
    sendFrame(useB ? WAKE_B : WAKE_A, 4);
    waitMs(200);
    const bool echo = sendFrame(INIT, 5);
    const Result r = echo ? receive() : R_NO_ECHO;
    awake = r == R_OK_ && rx.n == 4 && memcmp(rx.b, INIT_OK, 4) == 0;
    Serial.printf("Wake-up %c: %s\n", useB ? 'B' : 'A', awake ? "ECU answered" : NAMES[r == R_OK_ ? R_WRONG : r]);
    if (!echo) Serial.println("  Our own bytes did not come back: check K-Line voltage, TIP120 and the RX divider.");
    if (!awake) { useB = !useB; ledFail(); }
    return awake;
}
static const char *hexOf() {
    static char out[MAX_FRAME * 3 + 1];
    size_t p = 0; out[0] = 0;
    for (int i = 0; i < rx.n; i++) p += snprintf(out + p, sizeof(out) - p, i ? " %02X" : "%02X", rx.b[i]);
    return out;
}

// Checks this board's own half of the circuit: no reply needed from the other ESP32.
// It lets go of the line, pulls it low, lets go again, and reads the level back each time.
static bool wiringCheck() {
    klineLow(false); waitMs(20);
    const bool idleHigh = digitalRead(PIN_RX) == HIGH;
    klineLow(true);  waitMs(5);                     // too short to be taken for a wake-up
    const bool pulledLow = digitalRead(PIN_RX) == LOW;
    klineLow(false); waitMs(5);
    const bool released = digitalRead(PIN_RX) == HIGH;
    klineFlushRx();
    awake = false;
    if (idleHigh && pulledLow && released) { Serial.println("Wiring check: OK (K-Line goes high and low, and RX sees both)"); return true; }
    if (!idleHigh) Serial.println("Wiring check: FAIL. K-Line reads LOW when it should be HIGH.\n"
        "  Is the other board powered (it feeds the pull-up)? Then check the 1k pull-up, the orange K-Line wire,\n"
        "  the ground link, the two RX divider resistors, and that neither TIP120 is in backwards.");
    else if (!pulledLow) Serial.println("Wiring check: FAIL. K-Line stays HIGH when this board pulls it low.\n"
        "  Check GPIO25 to the 1k, the 1k to the TIP120 B leg, the TIP120 C leg to K-Line and its E leg to ground,\n"
        "  and that the GPIO26 wire is on the middle of the divider.");
    else Serial.println("Wiring check: FAIL. K-Line went low but did not come back. Check the 10k from the TIP120 B leg to ground.");
    return false;
}

// ---------- Modes ----------
static char mode = 0;
static uint32_t okCount, failCount, streak, attempts;

static void stopMode() {
    if (!mode) return;
    if (file) { file.close(); Serial.println("File closed."); }
    mode = 0;
    Serial.println("Stopped. Type b, s or l.");
}
static bool stopAsked() { if (Serial.available() && Serial.peek() == 'x') { Serial.read(); return true; } return false; }

static bool findLiveTable() {
    const uint8_t options[] = {0x11, 0x10, 0x17};
    for (uint8_t t : options) {
        if (readEcuTable(t) == R_OK_) { liveTable = t; Serial.printf("Live data is in table 0x%02X\n", t); return true; }
        waitMs(40);
    }
    return false;
}
static void benchStep() {
    if (!awake && !wake()) { failCount++; streak = 0; waitMs(1000); return; }
    const uint32_t t0 = millis();
    const Result r = readEcuTable(0x11);
    attempts++;
    if (r == R_OK_) { okCount++; streak++; ledOk(); }
    else { failCount++; streak = 0; ledFail(); if (r != R_BAD_SUM) awake = false; }
    logLine("%lu,%lu,%s,%lu,%lu,%lu,%s", (unsigned long)millis(), (unsigned long)attempts, NAMES[r],
            (unsigned long)(millis() - t0), (unsigned long)okCount, (unsigned long)failCount, hexOf());
    if (streak >= BENCH_TARGET) {
        Serial.printf("\nPASS: %lu good exchanges in a row (%lu failures before that).\n", (unsigned long)streak, (unsigned long)failCount);
        stopMode();
        return;
    }
    waitMs(r == R_OK_ ? 20 : 500);
}
static void start(char c);
static void scan(bool thenLive) {
    int found = 0;
    // In the datalog build there may be no screen: keep trying until the ECU answers.
    for (int i = 0; !awake && (thenLive || i < 6); i++) { if (stopAsked()) { stopMode(); return; } if (!wake()) waitMs(1000); }
    if (!awake || !findLiveTable()) { Serial.println("Scan stopped: no live table answered."); stopMode(); if (thenLive) start('l'); return; }
    bool asked = false;
    for (int t = 0; t < 256; t++) {
        if (stopAsked()) { asked = true; break; }
        Result r = readEcuTable((uint8_t)t);
        if (r != R_OK_) {                    // silent table, or has the ECU gone to sleep? Ask for one we know.
            Frame keep = rx;
            waitMs(40);
            if (readEcuTable(liveTable) != R_OK_) {
                for (int i = 0; i < 3 && !wake(); i++) waitMs(1000);
                if (!awake) { Serial.println("ECU stopped answering."); break; }
                r = readEcuTable((uint8_t)t);
                keep = rx;
            }
            rx = keep;
        }
        if (r == R_OK_) { found++; ledOk(); }
        logLine("0x%02X,%s,%d,%s", t, NAMES[r], r == R_OK_ ? rx.n - 5 : 0, hexOf());
        waitMs(40);
    }
    Serial.printf("\nScan finished: %d tables answered.\n", found);
    stopMode();
    if (thenLive && !asked) start('l');
}
static void liveStep() {
    static uint8_t misses = 0;
    static int d1State = -1, d1Engine = -1;
    static uint32_t lastD1 = 0;
    if (!awake && (!wake() || !findLiveTable())) { awake = false; waitMs(1000); return; }
    const Result r = readEcuTable(liveTable);
    Live v;
    if (r == R_OK_ && decodeLive(rx.b + 4, rx.n - 5, v)) {
        misses = 0; ledOk();
        logLine("%lu,%u,%u,%.2f,%d,%d,%u,%.1f,%u,%u,%d,%d,%s", (unsigned long)millis(), v.rpm, v.tpsRaw, v.tpsV, v.ectC, v.iatC,
                v.mapKpa, v.battV, v.kmh, v.injRaw, d1State, d1Engine, hexOf());
        if (millis() - lastD1 > 500) {       // neutral/stand and engine status, twice a second
            lastD1 = millis();
            waitMs(20);
            const bool got = readEcuTable(0xD1) == R_OK_ && rx.n >= 10;
            d1State = got ? rx.b[4] : -1; d1Engine = got ? rx.b[8] : -1;
        }
    } else {
        ledFail();
        Serial.printf("Live read failed: %s\n", NAMES[r == R_OK_ ? R_WRONG : r]);
        if (++misses >= 5) { awake = false; misses = 0; }
    }
    waitMs(20);
}
static void start(char c) {
    stopMode();
    okCount = failCount = streak = attempts = 0;
    awake = false;
    mode = c;
    if (c == 'b') openLog("BENCH", "ms,attempt,result,took_ms,ok_total,fail_total,raw");
    if (c == 's' || c == 'a') openLog("SCAN", "table,result,data_bytes,raw");
    if (c == 'l') openLog("LIVE", "ms,rpm,tps_raw,tps_v,coolant_c,intake_c,map_kpa,batt_v,speed_kmh,inj_raw,d1_state,d1_engine,raw");
}
static void help() {
    Serial.println("\nK-Line logger\n  b  bench test: 100 good exchanges in a row\n  s  scan all 256 tables to SD\n"
                   "  l  live data to SD\n  a  scan, then live data\n  w  check this board's K-Line wiring\n  x  stop and close the file\n  ?  this help");
}

void setup() {
    klineBegin(PIN_RX, PIN_TX);                   // first, so the TIP120 is held off
    pinMode(PIN_LED, OUTPUT); led(false);
    Serial.begin(115200);
    SPI.begin(SD_SCK, SD_MISO, SD_MOSI, SD_CS);   // explicit CS: the default one is GPIO5, the LED
    sdOk = SD.begin(SD_CS, SPI);
    help();
    Serial.println(sdOk ? "SD card ready." : "SD card missing or unreadable (rapid blinking). Use a FAT32 card.");
    waitMs(2000);                                 // lets the other board start
    wiringCheck();
    if (AUTOSTART) start(AUTOSTART);
}
void loop() {
    ledUpdate();
    if (Serial.available()) {
        const char c = (char)Serial.read();
        if (c == 'b' || c == 's' || c == 'l' || c == 'a') start(c);
        else if (c == 'w') { stopMode(); wiringCheck(); }
        else if (c == 'x') stopMode();
        else if (c == '?') help();
    }
    if (mode == 'b') benchStep();
    else if (mode == 's' || mode == 'a') scan(mode == 'a');
    else if (mode == 'l') liveStep();
    else delay(2);
}
