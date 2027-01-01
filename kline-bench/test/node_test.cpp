// Runs the sender's real K-Line driver, Honda decoder and LED patterns (../kline-node) against the simulated ECU.
#define BOARD_D32PRO 1
#include "fake/world.h"
#include "../../kline-node/src/kline.cpp"
#include "../../kline-node/src/honda_decode.cpp"
#include "../../kline-node/src/status_led.h"
int main() {
    klineTxPin = PIN_KLINE_TX;
    KLine k; KLineDecoder dec; uint8_t d[64]; TelemetryPayload p;
    k.begin(); nowMs += 500;
    dec.fill(p, millis()); EXPECT(p.rpm == 0 && p.coolant_dC == TELEM_COOLANT_UNKNOWN && !(p.flags & TELEM_FLAG_CAN_OK), "before any data: everything unknown");
    int n = k.readTable(d, sizeof d);
    EXPECT(n == 20 && k.stats().table == 0x11 && k.stats().inits == 1, "wakes the ECU first time and finds table 0x11");
    dec.feed(0x11, d, n, millis());
    n = k.readOnce(0xD1, d, sizeof d); EXPECT(n == 6, "status table 0xD1 read"); dec.feed(0xD1, d, n, millis());
    dec.fill(p, millis());
    EXPECT(p.rpm >= 1500 && p.rpm <= 6500, "phone frame: rpm in range");
    EXPECT(p.coolant_dC == 850, "phone frame: coolant 85.0 C"); EXPECT(dec.ecuVbatMv() == 13800, "battery 13.8 V from the ECU");
    EXPECT(p.wheel_front % 100 == 0 && p.wheel_front <= 10000, "phone frame: speed as km/h x 100");
    EXPECT((p.flags & TELEM_FLAG_STAND_UP) && p.gear == TELEM_GEAR_UNKNOWN, "phone frame: stand up, no gear shown from one reading");
    uint8_t s[6] = {3, 0, 0, 0, 1, 0}; dec.feed(0xD1, s, 6, millis()); dec.fill(p, millis()); EXPECT(!(p.flags & TELEM_FLAG_STAND_UP), "stand down shows as down");
    uint8_t t[20] = {0x0B, 0xB8, 0, 160, 0, 130, 0, 60, 0, 80, 0, 0, 142, 0}; s[0] = 1; dec.feed(0x11, t, 20, millis()); dec.feed(0xD1, s, 6, millis()); dec.fill(p, millis());
    EXPECT(p.rpm == 3000 && p.throttle == 255 && p.coolant_dC == 900 && p.gear == 0, "known bytes: 3000 rpm, full throttle, 90 C, neutral when stopped");
    t[13] = 40; dec.feed(0x11, t, 20, millis()); dec.fill(p, millis()); EXPECT(p.gear == TELEM_GEAR_UNKNOWN && p.wheel_front == 4000, "clutch in at 40 km/h is not shown as neutral");
    char c[96]; dec.csv(c, sizeof c, millis()); EXPECT(!strcmp(c, "3000,100,160,90,20,80,14.2,40,0,1,1,-1"), "SD line has every value");
    { // gear: every gear at several speeds, whole km/h, rpm wandering and the speedo up to 4 % out
        int wrong = 0, missed = 0, total = 0;
        for (int g = 1; g <= 6; g++) for (int v = 15; v <= 110; v += 5) for (int e = -4; e <= 4; e += 2) {
            const float r = v * GearCalc::rpmPerKmh(g) * (1 + e / 100.0f); if (r < 1300 || r > 9500) continue;
            GearCalc c; for (int i = 0; i < 5; i++) c.feed((uint16_t)(r * (1 + (i % 2 ? 0.01f : -0.01f))), v, false);
            total++; if (c.gear() == GearCalc::UNKNOWN) missed++; else if (c.gear() != g) wrong++; }
        EXPECT(wrong == 0 && missed == 0, "gear: all six right, with the speed up to 4 % out"); printf("      %d cases\n", total);
        GearCalc c; for (int i = 0; i < 9; i++) c.feed(3000, 40, false); EXPECT(c.gear() == GearCalc::UNKNOWN, "gear: between gears shows none");
        for (int i = 0; i < 9; i++) c.feed(40 * GearCalc::rpmPerKmh(3), 40, false); EXPECT(c.gear() == 3, "gear: 3rd found");
        c.feed(6000, 40, false); c.feed(5600, 40, false); EXPECT(c.gear() == 3, "gear: a short clutch dip doesn't blank it");
        for (int i = 0; i < 9; i++) c.feed(40 * GearCalc::rpmPerKmh(3), 40, true); EXPECT(c.gear() == GearCalc::UNKNOWN, "gear: clutch held in shows none");
        for (int i = 0; i < 9; i++) c.feed(1500, 3, false); EXPECT(c.gear() == GearCalc::UNKNOWN, "gear: crawling shows none");
    }
    { // through the real driver: the simulated ride goes up and down the gears
        bool seen[7] = {false}; int wrongRide = 0; static const int perKmh[7] = {0, 178, 129, 98, 82, 69, 60};
        const double end = nowMs + 12000; KLineDecoder rd; while (nowMs < end) { const double a = nowMs; if (k.readTable(d, sizeof d) > 0) { rd.feed(0x11, d, 20, millis()); const uint8_t g = rd.gear(millis()); if (g <= 6) { seen[g] = true; if (abs((int)(d[0] << 8 | d[1]) - d[13] * perKmh[g]) > 200 * 8 && d[13] > 15) wrongRide++; } } nowMs = max(nowMs, a + KLINE_POLL_MS); }
        EXPECT(seen[1] && seen[2] && seen[3] && seen[4] && seen[5] && seen[6] && !wrongRide, "gear: simulated ride shows 1 to 6");
    }
    nowMs += 1500; dec.fill(p, millis()); EXPECT(p.rpm == 0 && !(p.flags & TELEM_FLAG_CAN_OK), "old data is never shown as live");
    const double t0 = nowMs; int ok = 0; while (nowMs - t0 < 10000) { const double a = nowMs; if (k.readTable(d, sizeof d) > 0) ok++; nowMs = max(nowMs, a + KLINE_POLL_MS); }
    EXPECT(ok > 150 && k.stats().timeouts == 0, "steady polling for 10 s without a miss"); printf("      %.1f reads/s\n", ok / 10.0);
    bus.ecuPresent = false; for (int i = 0; i < 8; i++) k.readTable(d, sizeof d); EXPECT(!k.stats().awake, "ECU gone: noticed");
    bus.ecuPresent = true; ecu = SimEcu(); ok = 0; for (int i = 0; i < 12; i++) ok += k.readTable(d, sizeof d) > 0; EXPECT(ok > 5, "ECU back: reconnects by itself");
    bus.corruptEvery = 5; const uint32_t bad = k.stats().badSum; for (int i = 0; i < 40; i++) if (k.readTable(d, sizeof d) > 0) { dec.feed(0x11, d, 20, millis()); dec.fill(p, millis()); if (p.rpm < 1500 || p.rpm > 6500) failures++; }
    EXPECT(k.stats().badSum > bad && failures == 0, "corrupted replies never reach the dash");
    int on[7] = {0}; for (int m = 0; m < 7; m++) for (int ms = 0; ms < 2000; ms += 20) on[m] += ledPattern((LedMode)m, ms);
    bool distinct = true; for (int a = 0; a < 7; a++) for (int b = a + 1; b < 7; b++) { int diff = 0; for (int ms = 0; ms < 2000; ms += 20) diff += ledPattern((LedMode)a, ms) != ledPattern((LedMode)b, ms); if (diff < 5) distinct = false; }
    EXPECT(on[0] == 100 && distinct, "LED: 7 different patterns, steady when good");
    printf(failures ? "%d FAILED\n" : "all passed\n", failures); return failures != 0;
}
