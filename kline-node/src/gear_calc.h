// gear_calc.h - works the gear out from rpm and road speed. No Arduino calls, so it can be tested on a PC.
// Used until a table with the real gear is found: Honda's wiring diagram shows a gear position switch
// into the ECU (pin A-18), so a full table scan, ridden or on a stand, may turn one up.
#pragma once
#include <stdint.h>
#include "config.h"

class GearCalc {
public:
    static constexpr uint8_t UNKNOWN = 0xFF;

    // Call with every live table. clutchOrNeutral: the status table says one of those.
    void feed(uint16_t rpm, uint8_t kmh, bool clutchOrNeutral) {
        const uint8_t g = clutchOrNeutral ? UNKNOWN : match(rpm, kmh);
        if (g != candidate_) { candidate_ = g; seen_ = 0; }
        if (seen_ < 255) seen_++;
        // A new gear needs a few readings in a row, so a shift never flashes a wrong number.
        // An unknown is shown a little later still, so a brief clutch dip doesn't blank the dash.
        if (seen_ >= (g == UNKNOWN ? GEAR_LOSE_READS : GEAR_FIND_READS)) gear_ = g;
    }
    uint8_t gear() const { return gear_; }      // 1..6 or UNKNOWN

    // Engine rpm per km/h in gear 1..6.
    static float rpmPerKmh(int gear) {
        static const float ratio[6] = GEAR_RATIOS;
        return GEAR_PRIMARY * ratio[gear - 1] * GEAR_FINAL * 1000.0f / 60.0f / GEAR_WHEEL_M;
    }

private:
    uint8_t gear_ = UNKNOWN, candidate_ = UNKNOWN, seen_ = 0;

    static uint8_t match(uint16_t rpm, uint8_t kmh) {
        if (kmh < GEAR_MIN_KMH || rpm < GEAR_MIN_RPM) return UNKNOWN;
        const float now = (float)rpm / kmh;
        uint8_t best = UNKNOWN;
        float bestErr = GEAR_TOLERANCE;
        for (int g = 1; g <= 6; g++) {
            const float e = now / rpmPerKmh(g) - 1.0f, err = e < 0 ? -e : e;
            if (err < bestErr) { bestErr = err; best = (uint8_t)g; }
        }
        return best;                            // clutch slipping or coasting: no gear fits
    }
};
