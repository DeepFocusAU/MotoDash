// kline.h - Honda-style K-Line link to the ECU (single wire, 10400 baud, half duplex).
//
// Wake-up: line low KLINE_WAKE_LOW_MS, high KLINE_WAKE_HIGH_MS, then
//   FE 04 FF FF          (wake, no reply), or FE 04 72 8C on the next try: Honda projects use both
//   72 05 00 F0 99       (init, ECU answers 02 04 00 FA)
// Poll:  72 05 71 TT CS  (read table TT) -> 02 LEN 71 TT data... CS
// Checksum: all bytes of a message add up to 0 (mod 256).
// Every byte sent comes back on RX (one wire), so replies are found by their 0x02 header.
#pragma once
#include <Arduino.h>

struct KLineStats {
    uint32_t inits = 0, replies = 0, timeouts = 0, badSum = 0;
    bool     awake = false;
    uint8_t  table = 0;      // the table that answers (0 = none yet)
};

class KLine {
public:
    void begin();
    // Wakes the ECU if needed and reads one table. Returns the data length (bytes after
    // 02 LEN 71 TT, without the checksum) into 'data', or -1 if nothing came back.
    int  readTable(uint8_t *data, int max);
    // Reads one other table once (no fallback, no wake-up). Only while awake. Returns like readTable().
    int  readOnce(uint8_t table, uint8_t *data, int max);
    const KLineStats &stats() const { return st_; }
    void setDump(bool on) { dump_ = on; }

private:
    bool wake();
    bool send(const uint8_t *msg, int len);
    int  reply(uint8_t *buf, int max);   // whole reply incl. header and checksum, or -1
    KLineStats st_;
    int  request(uint8_t table, uint8_t *data, int max);
    bool dump_ = false;
    bool altWake_ = false;   // which wake-up message to try next
    uint8_t fails_ = 0;
};
