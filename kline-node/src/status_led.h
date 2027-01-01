// status_led.h - what the D32 Pro's single LED shows. No Arduino calls, so it can be tested on a PC.
// The 701 node uses colours (red, amber, green); this board has one LED, so it uses patterns.
#pragma once
#include <stdint.h>

enum class LedMode : uint8_t {
    Good,       // ECU data good, phone connected: steady on
    NoPhone,    // ECU data good, no phone yet: one short flash every 2 s
    NoEcu,      // no answer from the ECU: three flashes, pause
    SdFault,    // ECU good, but no SD card or it can't be written: continuous rapid blinking
    Sim,        // made-up data: slow even blink
    Wifi,       // Wi-Fi update mode, joining or waiting: two flashes, pause
    Updating    // upload or log copy under way: on, with a short gap every second
};

static inline bool ledPattern(LedMode m, uint32_t ms) {
    const uint32_t t = ms % 2000;
    switch (m) {
    case LedMode::Good:     return true;
    case LedMode::NoPhone:  return t < 100;
    case LedMode::NoEcu:    return t < 900 && (t / 150) % 2 == 0;
    case LedMode::SdFault:  return (ms / 60) % 2 == 0;
    case LedMode::Sim:      return t < 1000;
    case LedMode::Wifi:     return t < 600 && (t / 150) % 2 == 0;
    case LedMode::Updating: return ms % 1000 < 900;
    }
    return false;
}
