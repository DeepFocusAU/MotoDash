// sim_ecu.h - what the simulated ECU answers. No Arduino calls, so it can be tested on a PC.
// Made-up values in the layout other Hondas use: a test aid, not a copy of Honda's ECU.
#pragma once
#include "honda_frame.h"

struct SimEcu {
    enum State { ASLEEP, PULSED, WOKEN, AWAKE } state = ASLEEP;
    void wakePulse() { state = PULSED; }

    int handle(const honda::Frame &f, uint32_t ms, uint8_t *out) {   // reply length, or 0 for silence
        using namespace honda;
        if (!f.sumOk()) return 0;
        const uint8_t *b = f.b;
        if (b[0] == 0xFE) { if (state == PULSED) state = WOKEN; return 0; }
        if (b[0] != ADDR_ECU || b[1] != 5) return 0;
        if (memcmp(b, INIT, 5) == 0) {
            if (state < WOKEN) return 0;
            state = AWAKE;
            memcpy(out, INIT_OK, 4);
            return 4;
        }
        if (state != AWAKE || b[2] != CMD_READ_TABLE) return 0;
        uint8_t d[20] = {0};
        if (b[3] == 0x00) { const uint8_t id[10] = {1, 1, 0x1A, 1, 2, 0x31}; return tableReply(0x00, id, 10, out); }
        if (b[3] == 0x11) {
            const uint32_t saw = (ms / 10) % 1000, tri = saw < 500 ? saw : 1000 - saw;   // up and down over 10 s
            // 0..100 km/h and back, changing up through a CRF450RL's six gears (rpm per km/h in each)
            static const uint16_t perKmh[6] = {178, 129, 98, 82, 69, 60};
            const uint32_t kmh = tri / 5;
            const int g = kmh < 20 ? 0 : kmh < 35 ? 1 : kmh < 50 ? 2 : kmh < 65 ? 3 : kmh < 80 ? 4 : 5;
            const uint16_t rpm = (uint16_t)(kmh * perKmh[g] < 1500 ? 1500 : kmh * perKmh[g]);
            d[0] = rpm >> 8; d[1] = rpm & 0xFF;
            d[2] = (uint8_t)(27 + tri / 3); d[3] = (uint8_t)(tri * 120 / 500);
            d[4] = 0x40; d[5] = 85 + 40; d[6] = 0x90; d[7] = 25 + 40;
            d[8] = 0x60; d[9] = (uint8_t)(35 + tri / 8); d[10] = d[11] = 0xFF;
            d[12] = 138; d[13] = (uint8_t)kmh; d[14] = 0x01; d[15] = 0x40;
            return tableReply(0x11, d, 20, out);
        }
        if (b[3] == 0xD1) { d[4] = 1; return tableReply(0xD1, d, 6, out); }   // in gear, running
        return 0;                                                             // other tables: silent
    }
};
