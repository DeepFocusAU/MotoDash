// Bench test: just the "find my bike" beacon, on a HUZZAH32 Feather.
//
// It beacons all the time (there's no bike here), switching between the Apple and Google
// beacons if both keys are set. The Feather's red LED on GPIO13 blinks once per beacon switch.
//
// How to confirm it's working:
//   - Serial (115200) prints which beacon is live and the random address in use.
//   - A BLE scanner app (nRF Connect, LightBlue) near the Feather shows an advertiser whose
//     data starts 4C 00 12 19 (Apple) or service 0xFEAA frame 0x41 (Google), address changing
//     when it switches.
//   - Apple location: register FINDMY_KEY with macless-haystack / OpenHaystack and wait for a
//     nearby iPhone to report it (minutes outdoors).
//   - Google location: register FMDN_EID with GoogleFindMyTools and locate from its tool.
// This is an open tag: a nearby phone may flag it as an "unknown tracker". That's expected.
#include <Arduino.h>
#include <NimBLEDevice.h>
#include "../../can-node/src/tracker.h"

#define LED_PIN 13

static Tracker tracker;

void setup() {
    Serial.begin(115200);
    delay(300);
    Serial.println("\nHUZZAH32 find-my-bike beacon test");
    pinMode(LED_PIN, OUTPUT);
    NimBLEDevice::init("moto-tracker-test");
    NimBLEDevice::setPower(ESP_PWR_LVL_P9);
    tracker.begin(/*standalone=*/true);
    if (!tracker.enabled())
        Serial.println("# no keys set. Put FINDMY_KEY and/or FMDN_EID in secrets.ini and re-upload.");
}

void loop() {
    const uint32_t now = millis();
    tracker.update(/*beaconWhen=*/true, now);   // on the bench, always beacon
    static uint32_t lastPrint = 0;
    static bool led = false;
    if (now - lastPrint >= 2000) {
        lastPrint = now;
        led = !led; digitalWrite(LED_PIN, led);
        Serial.printf("# %s\n", tracker.status());
    }
}
