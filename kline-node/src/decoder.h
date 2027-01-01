// decoder.h - turns one bike's K-Line table into the shared telemetry payload.
// One decoder per bike profile (honda_decode.cpp so far), picked by BIKE_PROFILE.
#pragma once
#include <stdint.h>
#include "telemetry_packet.h"
#include "gear_calc.h"

class KLineDecoder {
public:
    // A table read from the ECU: 'table' id and its data bytes.
    void feed(uint8_t table, const uint8_t *d, int len, uint32_t nowMs);
    // Fills every bike field of p (seq, reserved, vbat and GPS are the caller's).
    void fill(TelemetryPayload &p, uint32_t nowMs) const;
    bool fresh(uint32_t nowMs) const;
    uint16_t ecuVbatMv() const { return vbat_mV_; }
    void print() const;   // decoded values, for the status line
    // The same values as CSV, for the SD log. Column names: CSV_COLUMNS. Returns the length.
    int  csv(char *out, size_t size, uint32_t nowMs) const;
    static const char *const CSV_COLUMNS;
    uint16_t rpm() const { return rpm_; }
    uint8_t  gear(uint32_t nowMs) const;   // 0 = neutral, 1..6 worked out, TELEM_GEAR_UNKNOWN

private:
    uint32_t lastMs_ = 0;
    bool     any_ = false;
    uint16_t rpm_ = 0;
    uint8_t  tpsPct_ = 0;      // 0..100
    int16_t  ectC_ = 0, iatC_ = 0;
    uint8_t  mapKpa_ = 0;
    uint16_t vbat_mV_ = 0;
    uint8_t  kmh_ = 0;
    uint8_t  tpsRaw_ = 0;
    uint16_t injRaw_ = 0;        // thought to be injector pulse width: not confirmed, logged only
    uint32_t statusMs_ = 0;
    bool     anyStatus_ = false;
    uint8_t  state_ = 0;         // table 0xD1: 0 in gear, 1 neutral (or clutch in), 3 side stand down
    uint8_t  engine_ = 0;
    GearCalc gearCalc_;
    bool     statusFresh(uint32_t nowMs) const { return anyStatus_ && nowMs - statusMs_ < 2000; }
};
