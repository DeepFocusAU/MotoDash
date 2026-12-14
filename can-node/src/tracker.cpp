#include "tracker.h"
#include <NimBLEDevice.h>

#ifndef FINDMY_KEY
#define FINDMY_KEY ""
#endif
#ifndef FMDN_EID
#define FMDN_EID ""
#endif
#ifndef TRACKER_SWITCH_MS
#define TRACKER_SWITCH_MS 10000   // Apple and Google beacons take turns this long each
#endif
#ifndef TRACKER_INTERVAL_MS
#define TRACKER_INTERVAL_MS 2000  // a beacon every 2 s, like an AirTag away from its owner
#endif

static int b64val(char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+' || c == '-') return 62;
    if (c == '/' || c == '_') return 63;
    return -1;
}
static int b64decode(const char *s, uint8_t *out, int max) {
    int n = 0, bits = 0; uint32_t acc = 0;
    for (; *s; s++) {
        const int v = b64val(*s);
        if (v < 0) continue;
        acc = (acc << 6) | v; bits += 6;
        if (bits >= 8) { bits -= 8; if (n < max) out[n] = (uint8_t)(acc >> bits); n++; }
    }
    return n;
}
static int hexdecode(const char *s, uint8_t *out, int max) {
    int n = 0, hi = -1;
    for (; *s; s++) {
        int v = (*s >= '0' && *s <= '9') ? *s - '0' : (*s >= 'a' && *s <= 'f') ? *s - 'a' + 10
              : (*s >= 'A' && *s <= 'F') ? *s - 'A' + 10 : -1;
        if (v < 0) continue;
        if (hi < 0) hi = v; else { if (n < max) out[n] = (uint8_t)(hi << 4 | v); n++; hi = -1; }
    }
    return n;
}

void Tracker::begin(bool standalone) {
    standalone_ = standalone;
    haveApple_  = b64decode(FINDMY_KEY, appleKey_, sizeof(appleKey_)) == 28;
    haveGoogle_ = hexdecode(FMDN_EID, eid_, sizeof(eid_)) == 20;
    Serial.printf("# tracker: Apple %s, Google %s\n", haveApple_ ? "on" : "off (no FINDMY_KEY)",
                  haveGoogle_ ? "on" : "off (no FMDN_EID)");
}

const char *Tracker::status() const {
    if (!enabled()) return "tracker off (no keys)";
    if (!active_)   return "tracker idle";
    return apple_ ? "tracker: Apple beacon" : "tracker: Google beacon";
}

void Tracker::startBeacon(bool apple) {
    ble_gap_adv_stop();
    uint8_t addr[6];           // NimBLE wants the address least-significant byte first
    uint8_t data[31];
    int len = 0;
    if (apple) {
        // OpenHaystack: first 6 key bytes are the BLE random static address (top two bits set),
        // the remaining key bytes go in Apple's offline-finding manufacturer data (type 0x12).
        for (int i = 0; i < 6; i++) addr[5 - i] = appleKey_[i];
        addr[5] |= 0xC0;
        const uint8_t head[] = {0x1E, 0xFF, 0x4C, 0x00, 0x12, 0x19, 0x00};
        memcpy(data, head, sizeof(head)); len = sizeof(head);
        memcpy(&data[len], &appleKey_[6], 22); len += 22;
        data[len++] = appleKey_[0] >> 6;
        data[len++] = 0x00;
    } else {
        // Google FMDN frame (GoogleFindMyTools firmware): flags, service data 0xFEAA, frame
        // type 0x41, the 20-byte EID, hashed-flags 0. Its own random static address.
        for (int i = 0; i < 6; i++) addr[i] = eid_[19 - i];
        addr[5] |= 0xC0;
        const uint8_t head[] = {0x02, 0x01, 0x06, 0x19, 0x16, 0xAA, 0xFE, 0x41};
        memcpy(data, head, sizeof(head)); len = sizeof(head);
        memcpy(&data[len], eid_, 20); len += 20;
        data[len++] = 0x00;
    }
    ble_hs_id_set_rnd(addr);
    ble_gap_adv_set_data(data, len);
    ble_gap_adv_params p = {};
    p.conn_mode = BLE_GAP_CONN_MODE_NON;
    p.disc_mode = BLE_GAP_DISC_MODE_GEN;
    p.itvl_min = p.itvl_max = (uint16_t)(TRACKER_INTERVAL_MS * 1000 / 625);
    const int rc = ble_gap_adv_start(BLE_OWN_ADDR_RANDOM, nullptr, BLE_HS_FOREVER, &p, nullptr, nullptr);
    if (rc != 0) Serial.printf("# tracker: beacon start failed (%d)\n", rc);
    apple_ = apple;
}

void Tracker::stopBeacons() {
    ble_gap_adv_stop();
    active_ = false;
    if (!standalone_) NimBLEDevice::getAdvertising()->start();   // back to MotoDash advertising
    Serial.println("# tracker: beacons off");
}

void Tracker::update(bool beaconWhen, uint32_t now) {
    const bool want = enabled() && beaconWhen;
    if (!want) { if (active_) stopBeacons(); return; }
    if (!active_) {
        if (!standalone_) NimBLEDevice::getAdvertising()->stop();
        active_ = true;
        switchMs_ = now;
        startBeacon(haveApple_);
        Serial.println("# tracker: beacons on");
        return;
    }
    if (haveApple_ && haveGoogle_ && now - switchMs_ >= TRACKER_SWITCH_MS) {
        switchMs_ = now;
        startBeacon(!apple_);
    }
}
