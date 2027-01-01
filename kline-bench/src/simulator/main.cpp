// ECU simulator - Adafruit HUZZAH32 Feather.  RX GPIO16, TX GPIO17, LED GPIO13.
// Needs the real wake-up first (line low about 70 ms, FE message, init). Then it answers tables 0x00, 0x11 and 0xD1.
#include <Arduino.h>
#include "kline_uart.h"
#include "sim_ecu.h"
using namespace honda;

static const int PIN_RX = 16, PIN_TX = 17, PIN_LED = 13;
static SimEcu ecu;
static Frame f;
static uint32_t lastByte = 0, lastMsg = 0, lowFrom = 0, replies = 0, shown = 0, lastPrint = 0, lastWarn = 0;
static bool low = false, pulse = false;

static void reply(const uint8_t *out, int n) {
    delay(5);                                                  // a real ECU does not answer instantly
    K.write(out, n);
    K.flush();
    const uint32_t t0 = millis();
    for (int got = 0; got < n && millis() - t0 < 20;) if (K.available()) { K.read(); got++; }   // drop our own echo
    replies++;
    digitalWrite(PIN_LED, replies & 1);
    if (n == 4) Serial.println("Init received: ECU awake");
}

void setup() {
    klineBegin(PIN_RX, PIN_TX);
    pinMode(PIN_LED, OUTPUT);
    Serial.begin(115200);
    Serial.println("\nSimulated Honda ECU: asleep, waiting for a wake-up.");
}
void loop() {
    const uint32_t t = millis();
    // A byte holds the line low for under 1 ms, so 40 ms can only be a wake-up pulse.
    if (digitalRead(PIN_RX) == LOW) {
        if (!low) { low = true; lowFrom = t; }
        if (t - lowFrom >= 40) pulse = true;
        if (t - lowFrom > 1000 && t - lastWarn > 2000) { lastWarn = t; Serial.println("K-Line stuck LOW: check supply, pull-up and both TIP120s"); }
    } else {
        low = false;
        if (pulse) { pulse = false; klineFlushRx(); f.clear(); ecu.wakePulse(); lastMsg = t; Serial.println("Wake-up pulse seen"); }
    }
    if (pulse) { klineFlushRx(); return; }

    if (f.n && t - lastByte > 15) f.clear();                   // a gap ends a broken message
    while (K.available()) {
        f.add((uint8_t)K.read());
        lastByte = millis();
        if (f.badLength()) { f.clear(); continue; }
        if (!f.complete()) continue;
        uint8_t out[MAX_FRAME];
        if (!f.sumOk()) Serial.println("Message with a bad checksum");
        const int n = ecu.handle(f, millis(), out);
        f.clear();
        lastMsg = millis();
        if (n) reply(out, n);
    }
    if (ecu.state != SimEcu::ASLEEP && millis() - lastMsg > 5000) { ecu.state = SimEcu::ASLEEP; Serial.println("No requests for 5 s: asleep again"); }
    if (replies != shown && millis() - lastPrint > 2000) { lastPrint = millis(); shown = replies; Serial.printf("Replies sent: %lu\n", (unsigned long)replies); }
}
