// tracker.h - an OPEN "find my bike" beacon, shared by can-node and kline-node.
//
// The node, while powered and with no phone connected, broadcasts a standard tracker beacon so
// nearby phones report its location to Apple's or Google's finding network:
//   Apple Find My  (OpenHaystack format)  -> view with macless-haystack / OpenHaystack
//   Google FMDN    (Find My Device frame) -> view with GoogleFindMyTools
//
// This is a by-the-book tag. It does NOTHING to hide from the "unknown tracker found moving with
// you" safety alerts that iPhones and Android phones raise; a nearby phone may flag it, as any
// open tag can. It also does not appear in Apple's Find My or Google's Find Hub apps, which list
// only certified tags: you view it in the matching tool above.
//
// Keys (secrets.ini, untracked; see the node README "Bike tracker"):
//   FINDMY_KEY = OpenHaystack advertisement key, base64 (28 bytes)
//   FMDN_EID   = GoogleFindMyTools EID, 40 hex chars (20 bytes)
// An empty key turns that beacon off; both empty = no tracker.
#pragma once
#include <Arduino.h>

class Tracker {
public:
    // standalone = no MotoDash service advertising to return to (the HUZZAH32 bench build).
    void begin(bool standalone = false);
    // Call every loop. beaconWhen = true means broadcast now (powered, parked, no phone).
    void update(bool beaconWhen, uint32_t nowMs);
    bool active() const { return active_; }
    bool enabled() const { return haveApple_ || haveGoogle_; }
    const char *status() const;

private:
    void startBeacon(bool apple);
    void stopBeacons();
    bool     standalone_ = false;
    bool     haveApple_ = false, haveGoogle_ = false;
    bool     active_ = false, apple_ = false;
    uint32_t switchMs_ = 0;
    uint8_t  appleKey_[28] = {0};
    uint8_t  eid_[20] = {0};
};
