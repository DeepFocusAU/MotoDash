// honda_frame.h - Honda K-Line message rules. No Arduino calls, so it can be tested on a PC.
// Message: [address][total length][command][data...][checksum]; all bytes add up to 0 (mod 256).
#pragma once
#include <stdint.h>
#include <string.h>

namespace honda {
constexpr int BAUD = 10400, MAX_FRAME = 64, WAKE_LOW_MS = 70, WAKE_HIGH_MS = 130;
constexpr uint8_t ADDR_ECU = 0x72, ADDR_TOOL = 0x02, CMD_READ_TABLE = 0x71;

// The logger only ever sends these or a table read. Nothing here writes to the ECU.
constexpr uint8_t WAKE_A[4] = {0xFE, 0x04, 0xFF, 0xFF};         // MotoDash kline-node
constexpr uint8_t WAKE_B[4] = {0xFE, 0x04, 0x72, 0x8C};         // other Honda projects
constexpr uint8_t INIT[5] = {0x72, 0x05, 0x00, 0xF0, 0x99};
constexpr uint8_t INIT_OK[4] = {0x02, 0x04, 0x00, 0xFA};

inline uint8_t sum(const uint8_t *b, int n) { uint8_t s = 0; while (n-- > 0) s += *b++; return s; }
inline uint8_t checksum(const uint8_t *b, int n) { return (uint8_t)(0x100 - sum(b, n)); }

inline int readTable(uint8_t table, uint8_t *out) {
    out[0] = ADDR_ECU; out[1] = 5; out[2] = CMD_READ_TABLE; out[3] = table;
    out[4] = checksum(out, 4);
    return 5;
}
inline int tableReply(uint8_t table, const uint8_t *data, int len, uint8_t *out) {
    out[0] = ADDR_TOOL; out[1] = (uint8_t)(len + 5); out[2] = CMD_READ_TABLE; out[3] = table;
    memcpy(out + 4, data, len);
    out[4 + len] = checksum(out, 4 + len);
    return len + 5;
}

struct Frame {                       // collects one message, a byte at a time
    uint8_t b[MAX_FRAME];
    int n = 0;
    void clear() { n = 0; }
    bool badLength() const { return n >= 2 && (b[1] < 4 || b[1] > MAX_FRAME); }
    bool complete() const { return n >= 2 && !badLength() && n >= b[1]; }
    bool sumOk() const { return complete() && sum(b, b[1]) == 0; }
    void add(uint8_t v) { if (n < MAX_FRAME) b[n++] = v; }
};

// Table 0x11 / 0x10. Layout from other Hondas: CONFIRM ON THE CRF450RL.
struct Live { uint16_t rpm, injRaw; uint8_t tpsRaw, mapKpa, kmh; float tpsV, battV; int ectC, iatC; };
inline bool decodeLive(const uint8_t *d, int len, Live &v) {
    if (len < 14) return false;
    v.rpm = (uint16_t)(d[0] << 8 | d[1]);
    v.tpsV = d[2] * 5.0f / 256; v.tpsRaw = d[3];
    v.ectC = d[5] - 40; v.iatC = d[7] - 40; v.mapKpa = d[9];
    v.battV = d[12] / 10.0f; v.kmh = d[13];
    v.injRaw = len >= 16 ? (uint16_t)(d[14] << 8 | d[15]) : 0;   // meaning unconfirmed
    return true;
}
}  // namespace honda
