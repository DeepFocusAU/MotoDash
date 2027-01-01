// Ties the pretend K-Line to the same SimEcu the Feather runs.
#pragma once
#include "Arduino.h"
#include "SD.h"
#include "../../include/sim_ecu.h"
Bus bus; double nowMs = 1; std::string console, typed; int klineTxPin = -1, klineRxPin = -1, pins[64];
HardwareSerial Serial(false), Serial1(true), Serial2(true);
std::map<std::string, std::string> card; bool cardIn = true; long cardRoom = 1L << 40; SPIClass SPI; SDFS SD;
static SimEcu ecu; static honda::Frame toEcu; static double wire = 0, lastActivity = 0;
static const double BYTE_MS = 10 * 1000.0 / honda::BAUD;
void busLow(bool low) {
    if (low && bus.lowFrom < 0) bus.lowFrom = nowMs;
    if (!low && bus.lowFrom >= 0) { if (nowMs - bus.lowFrom >= 40) { ecu.wakePulse(); toEcu.clear(); lastActivity = nowMs; } bus.lowFrom = -1; }
}
void busByte(uint8_t b) {
    wire = max(wire, nowMs) + BYTE_MS;
    if (bus.lineStuck) return;                                  // no echo either
    bus.rx.push_back({wire, b});                                // our own echo
    if (!bus.ecuPresent || nowMs < bus.ecuFrom) return;
    if (wire - lastActivity > 5000) ecu.state = SimEcu::ASLEEP; // as in the Feather program
    lastActivity = wire;
    toEcu.add(b);
    if (toEcu.badLength()) { toEcu.clear(); return; }
    if (!toEcu.complete()) return;
    uint8_t out[honda::MAX_FRAME]; const int n = ecu.handle(toEcu, (uint32_t)wire, out); toEcu.clear();
    if (!n) return;
    bus.ecuReplies++;
    if (bus.dropEvery && bus.ecuReplies % bus.dropEvery == 0) return;
    if (bus.corruptEvery && bus.ecuReplies % bus.corruptEvery == 0) out[n / 2] ^= 0x10;
    wire += 5;
    for (int i = 0; i < n; i++) { wire += BYTE_MS; bus.rx.push_back({wire, out[i]}); }
}
static int failures = 0;
#define EXPECT(x, name) do { const bool ok_ = (x); printf("%s  %s\n", ok_ ? "pass" : "FAIL", name); if (!ok_) failures++; } while (0)
static int count(const std::string &s, const std::string &w) { int n = 0; for (size_t p = 0; (p = s.find(w, p)) != std::string::npos; p += w.size()) n++; return n; }
