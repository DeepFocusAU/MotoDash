// Runs the real logger program (src/logger/main.cpp) against the simulated ECU, on a PC.
#include "fake/world.h"
#include "../src/logger/main.cpp"
static void fresh() { bus = Bus(); ecu = SimEcu(); toEcu.clear(); console.clear(); typed.clear(); card.clear(); cardIn = true; cardRoom = 1L << 40; if (file) file.close(); mode = 0; awake = false; sdOk = false; }
static void runUntilIdle(double limitMs) { const double end = nowMs + limitMs; do loop(); while (mode && nowMs < end); }
int main() {
    klineRxPin = PIN_RX;
    fresh(); setup();
#if DATALOG
    for (double end = nowMs + 120000; nowMs < end;) loop();
    EXPECT(count(card["/SCAN000.CSV"], ",OK,") == 3, "datalog: scan finds exactly 3 tables at power-up");
    EXPECT(count(card["/SCAN000.CSV"], "\n") == 257, "datalog: scan logged all 256 tables");
    EXPECT(count(card["/LIVE000.CSV"], "\n") > 500, "datalog: then logs live data by itself");
    EXPECT(card["/LIVE000.CSV"].find(",85,25,") != std::string::npos, "datalog: coolant 85 C and intake 25 C decoded");
    fresh(); bus.ecuFrom = nowMs + 30000; setup();       // bike switched on late
    for (double end = nowMs + 150000; nowMs < end;) loop();
    EXPECT(count(console, "NO_REPLY") > 5, "datalog: no ECU yet: keeps trying");
    EXPECT(mode == 'l' && count(card["/LIVE000.CSV"], "\n") > 100, "datalog: starts by itself once the ECU answers");
#else
    runUntilIdle(60000);
    EXPECT(console.find("Wiring check: OK") != std::string::npos, "wiring check: good board says OK");
    EXPECT(console.find("PASS: 100 good exchanges") != std::string::npos, "bench: 100 exchanges in a row");
    EXPECT(count(card["/BENCH000.CSV"], ",OK,") == 100, "bench: 100 OK lines on the SD card");
    fresh(); bus.dropEvery = 40; setup(); runUntilIdle(30000); typed = "x"; loop();
    EXPECT(console.find("PASS") == std::string::npos && count(console, "NO_REPLY") > 2, "bench: a missed reply every 40 never passes, and is reported");
    fresh(); bus.corruptEvery = 30; setup(); runUntilIdle(30000); typed = "x"; loop();
    EXPECT(console.find("PASS") == std::string::npos && count(console, "BAD_CHECKSUM") > 2, "bench: corrupted replies are caught");
    fresh(); bus.ecuPresent = false; setup(); runUntilIdle(5000); typed = "x"; loop();
    EXPECT(console.find("NO_REPLY") != std::string::npos && console.find("did not come back") == std::string::npos, "fault: ECU missing says NO_REPLY");
    fresh(); bus.noPullUp = true; EXPECT(!wiringCheck() && console.find("reads LOW when it should be HIGH") != std::string::npos, "wiring check: missing pull-up or power named");
    fresh(); bus.noDrive = true; EXPECT(!wiringCheck() && console.find("stays HIGH") != std::string::npos, "wiring check: TIP120 not pulling named");
    fresh(); bus.lineStuck = true; setup(); runUntilIdle(5000); typed = "x"; loop();
    EXPECT(console.find("did not come back") != std::string::npos, "fault: K-Line stuck says check the wiring");
    fresh(); cardIn = false; setup(); runUntilIdle(60000);
    EXPECT(console.find("SD card missing") != std::string::npos && console.find("PASS") != std::string::npos, "fault: no SD card: reported, test still runs");
    fresh(); cardRoom = 800; setup(); runUntilIdle(60000);
    EXPECT(console.find("SD: write failed") != std::string::npos && console.find("PASS") != std::string::npos, "fault: full SD card: reported, test still runs");
    fresh(); sdOk = true; start('s'); runUntilIdle(200000);
    EXPECT(count(card["/SCAN000.CSV"], ",OK,") == 3 && count(card["/SCAN000.CSV"], "\n") == 257, "scan: 256 tables asked, exactly 3 answer");
    fresh(); sdOk = true; start('l'); { const double end = nowMs + 20000; while (nowMs < end) loop(); } typed = "x"; loop();
    const int lines = count(card["/LIVE000.CSV"], "\n") - 1;
    EXPECT(lines > 150, "live: logs steadily"); printf("      live rate %.1f lines/s\n", lines / 20.0);
    EXPECT(card["/LIVE000.CSV"].find(",0,1,02 19 71 11") != std::string::npos, "live: status table read too");
    ecu.state = SimEcu::ASLEEP; fresh(); sdOk = true; start('l'); { const double end = nowMs + 5000; while (nowMs < end) loop(); } ecu.state = SimEcu::ASLEEP;
    { const size_t before = count(card["/LIVE000.CSV"], "\n"); const double end = nowMs + 10000; while (nowMs < end) loop(); EXPECT(count(card["/LIVE000.CSV"], "\n") > (int)before + 50, "live: wakes the ECU again after it sleeps"); }
#endif
    printf(failures ? "%d FAILED\n" : "all passed\n", failures); return failures != 0;
}
