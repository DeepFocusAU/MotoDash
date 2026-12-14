// decoder.h - turns one bike's K-Line table into the shared telemetry payload.
// One decoder per bike profile (honda_decode.cpp so far), picked by BIKE_PROFILE.
#pragma once
#include <stdint.h>
#include "telemetry_packet.h"

class KLineDecoder {
public:
    // A table read from the ECU: 'table' id and its data bytes.
    void feed(uint8_t table, const uint8_t *d, int len, uint32_t nowMs);
    // Fills every bike field of p (seq, reserved, vbat and GPS are the caller's).
    void fill(TelemetryPayload &p, uint32_t nowMs) const;
    bool fresh(uint32_t nowMs) const;
    uint16_t ecuVbatMv() const { return vbat_mV_; }
    void print() const;   // decoded values, for the status line

private:
    uint32_t lastMs_ = 0;
    bool     any_ = false;
    uint16_t rpm_ = 0;
    uint8_t  tpsPct_ = 0;      // 0..100
    int16_t  ectC_ = 0, iatC_ = 0;
    uint8_t  mapKpa_ = 0;
    uint16_t vbat_mV_ = 0;
    uint8_t  kmh_ = 0;
};
