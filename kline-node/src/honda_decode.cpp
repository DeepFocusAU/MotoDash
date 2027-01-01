// honda_decode.cpp - Honda PGM-FI table 0x11 (0x10 on some ECUs), CRF450RL/L.
//
// Byte layout as used by community Honda K-Line tools; CONFIRM ON THE BIKE with the raw
// dump (serial command 'd'): blip the throttle, watch the temps climb, ride to see speed.
//   [0..1] rpm (big-endian)     [2] TPS volts   [3] TPS % x 1.6
//   [4] ECT volts  [5] ECT degC + 40            [6] IAT volts  [7] IAT degC + 40
//   [8] MAP volts  [9] MAP kPa                  [12] battery V x 10   [13] speed km/h
//   [14..15] injector pulse width? (not confirmed: logged raw only)
// Table 0xD1: [0] 0 = in gear, 1 = neutral or clutch in, 3 = side stand down. [4] engine running.
#include "config.h"
#if BIKE_PROFILE == BIKE_HONDA_CRF450RL_KLINE
#include <Arduino.h>
#include "decoder.h"

void KLineDecoder::feed(uint8_t table, const uint8_t *d, int len, uint32_t now) {
    if (table == KLINE_TABLE_STATUS) {
        if (len < 5) return;
        state_ = d[0] & 0x7F;              // bit 7 is set with the engine off on some Hondas
        engine_ = d[4];
        statusMs_ = now;
        anyStatus_ = true;
        return;
    }
    if (len < 14) return;
    rpm_    = (uint16_t)(d[0] << 8 | d[1]);
    tpsPct_ = (uint8_t)min(100, (int)lroundf(d[3] * 100.0f / KLINE_TPS_RAW_MAX));
    ectC_   = (int16_t)d[5] - 40;
    iatC_   = (int16_t)d[7] - 40;
    mapKpa_ = d[9];
    vbat_mV_ = (uint16_t)d[12] * 100;
    kmh_    = d[13];
    tpsRaw_ = d[3];
    injRaw_ = len >= 16 ? (uint16_t)(d[14] << 8 | d[15]) : 0;
    lastMs_ = now;
    any_ = true;
    gearCalc_.feed(rpm_, kmh_, statusFresh(now) && state_ == 1);
}

bool KLineDecoder::fresh(uint32_t now) const { return any_ && now - lastMs_ < KLINE_FRESH_MS; }

// The ECU's live table has no gear, so it's worked out (gear_calc.h). Neutral comes from the status
// table: 1 can also mean clutch in, so it only counts as neutral when the bike isn't moving.
uint8_t KLineDecoder::gear(uint32_t now) const {
    if (!fresh(now)) return TELEM_GEAR_UNKNOWN;
    if (statusFresh(now) && state_ == 1 && kmh_ == 0) return 0;
    return gearCalc_.gear();
}

void KLineDecoder::fill(TelemetryPayload &p, uint32_t now) const {
    memset(&p, 0, sizeof(p));
    p.version    = TELEM_VERSION;
    p.gear       = TELEM_GEAR_UNKNOWN;
    p.coolant_dC = TELEM_COOLANT_UNKNOWN;
    p.clock_hour = TELEM_CLOCK_UNKNOWN;
    p.clock_min  = TELEM_CLOCK_UNKNOWN;
    if (!fresh(now)) return;               // never show old values
    p.rpm        = rpm_;
    p.throttle   = (uint8_t)lroundf(tpsPct_ * 2.55f);
    p.coolant_dC = (int16_t)(ectC_ * 10);
    // ECU road speed as km/h x 100 in both wheel fields (MotoDash Honda profile: 0.01 per count).
    p.wheel_front = p.wheel_rear = (uint16_t)kmh_ * 100;
    p.flags = TELEM_FLAG_CAN_OK | TELEM_FLAG_KILL_RUN | (tpsPct_ > 2 ? TELEM_FLAG_THROTTLE_OPEN : 0);
    if (statusFresh(now) && state_ != 3) p.flags |= TELEM_FLAG_STAND_UP;
    p.gear = gear(now);
}

const char *const KLineDecoder::CSV_COLUMNS =
    "rpm,tps_pct,tps_raw,coolant_c,intake_c,map_kpa,batt_v,speed_kmh,inj_raw,state,engine,gear";

int KLineDecoder::csv(char *out, size_t size, uint32_t now) const {
    const bool s = statusFresh(now);
    const uint8_t g = gear(now);
    return snprintf(out, size, "%u,%u,%u,%d,%d,%u,%.1f,%u,%u,%d,%d,%d", rpm_, tpsPct_, tpsRaw_, ectC_, iatC_, mapKpa_,
                    vbat_mV_ / 1000.0f, kmh_, injRaw_, s ? state_ : -1, s ? engine_ : -1, g == TELEM_GEAR_UNKNOWN ? -1 : g);
}

void KLineDecoder::print() const {
    Serial.printf("rpm=%u tps=%u%% tps_raw=%u ect=%dC iat=%dC map=%ukPa ecuV=%.1f speed=%ukm/h gear=%c",
                  rpm_, tpsPct_, tpsRaw_, ectC_, iatC_, mapKpa_, vbat_mV_ / 1000.0f, kmh_,
                  gear(millis()) == TELEM_GEAR_UNKNOWN ? '-' : gear(millis()) == 0 ? 'N' : (char)('0' + gear(millis())));
}
#endif
