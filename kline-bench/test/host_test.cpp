// PC check of the message rules and the simulator:  g++ -std=c++11 -Iinclude test/host_test.cpp -o t && ./t
#include <stdio.h>
#include <stdlib.h>
#include "sim_ecu.h"
using namespace honda;
#define CHECK(x) do { if (!(x)) { printf("FAIL line %d: %s\n", __LINE__, #x); exit(1); } } while (0)
static Frame mk(const uint8_t *b, int n) { Frame f; for (int i = 0; i < n; i++) f.add(b[i]); return f; }
int main() {
    uint8_t m[5], out[MAX_FRAME];
    readTable(0x11, m); CHECK(m[4] == 0x07);           // 72 05 71 11 07, as in MotoDash
    readTable(0xD1, m); CHECK(m[4] == 0x47);           // 72 05 71 D1 47, as published
    CHECK(sum(WAKE_A, 4) == 0 && sum(WAKE_B, 4) == 0 && sum(INIT, 5) == 0 && sum(INIT_OK, 4) == 0);
    SimEcu e; readTable(0x11, m);
    CHECK(e.handle(mk(m, 5), 0, out) == 0);            // asleep: silent
    CHECK(e.handle(mk(INIT, 5), 0, out) == 0);         // init without a wake-up: silent
    e.wakePulse(); CHECK(e.handle(mk(WAKE_A, 4), 0, out) == 0);
    CHECK(e.handle(mk(INIT, 5), 0, out) == 4 && !memcmp(out, INIT_OK, 4));
    int answered = 0;
    for (int t = 0; t < 256; t++) { readTable(t, m); int n = e.handle(mk(m, 5), 0, out); if (n) { answered++; CHECK(mk(out, n).sumOk() && out[3] == t); } }
    CHECK(answered == 3);
    for (uint32_t ms = 0; ms < 20000; ms += 7) {
        readTable(0x11, m); int n = e.handle(mk(m, 5), ms, out); Live v;
        CHECK(n == 0x19 && decodeLive(out + 4, n - 5, v));
        CHECK(v.rpm >= 1500 && v.rpm <= 6500 && v.ectC == 85 && v.iatC == 25 && v.kmh <= 100 && v.tpsRaw <= 120);
    }
    m[4] ^= 1; CHECK(e.handle(mk(m, 5), 0, out) == 0); // bad checksum: silent
    uint8_t bad[2] = {0x02, 0xFF}; CHECK(mk(bad, 2).badLength() && !mk(bad, 2).complete());
    puts("All checks passed");
}
