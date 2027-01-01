// A pretend ESP32 for PC tests: virtual clock, one K-Line wire with the simulated ECU on it.
#pragma once
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdarg.h>
#include <math.h>
#include <algorithm>
#include <deque>
#include <map>
#include <string>
#include <vector>
using std::max; using std::min;
#define OUTPUT 1
#define INPUT_PULLUP 2
#define LOW 0
#define HIGH 1
#define SERIAL_8N1 1
struct Bus {                                   // the wire, and what the ECU does with it
    std::deque<std::pair<double, uint8_t>> rx; // (time it arrives, byte)
    double lowFrom = -1;
    int dropEvery = 0, corruptEvery = 0, ecuReplies = 0;
    bool ecuPresent = true, lineStuck = false;
    bool noPullUp = false, noDrive = false;    // wiring faults
    double ecuFrom = 0;                        // the ECU is silent before this time
};
extern Bus bus; extern double nowMs; extern std::string console, typed;
void busByte(uint8_t b); void busLow(bool low);
inline uint32_t millis() { return (uint32_t)nowMs; }
inline void delay(uint32_t ms) { nowMs += ms; }
inline void pinMode(int, int) {}
extern int klineTxPin, pins[64];
inline void digitalWrite(int p, int v) { pins[p] = v; if (p == klineTxPin) busLow(v == HIGH); }
extern int klineRxPin;
inline int digitalRead(int p) {                 // RX sees the wire
    if (p == klineRxPin) return bus.noPullUp ? LOW : (bus.lowFrom >= 0 && !bus.noDrive) ? LOW : HIGH;
    return pins[p];
}
struct HardwareSerial {
    bool isBus; explicit HardwareSerial(bool b) : isBus(b) {}
    void begin(unsigned long, uint32_t = 0, int8_t = -1, int8_t = -1, bool = false) { nowMs += 0.1; }
    void end() { bus.rx.clear(); }
    int available() { return isBus ? (!bus.rx.empty() && bus.rx.front().first <= nowMs) : (int)typed.size(); }
    int peek() { return available() ? (isBus ? bus.rx.front().second : typed[0]) : -1; }
    int read() { int v = peek(); if (v >= 0) { if (isBus) bus.rx.pop_front(); else typed.erase(0, 1); } return v; }
    size_t write(const uint8_t *b, size_t n) { for (size_t i = 0; i < n; i++) busByte(b[i]); return n; }
    void flush() {}
    void print(const char *s) { console += s; }
    void println(const char *s = "") { console += s; console += "\n"; }
    int printf(const char *f, ...) __attribute__((format(printf, 2, 3))) { char s[600]; va_list a; va_start(a, f); int n = vsnprintf(s, sizeof s, f, a); va_end(a); console += s; return n; }
};
extern HardwareSerial Serial, Serial1, Serial2;
