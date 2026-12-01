// log_server.h - lets the phone (or a browser on the same Wi-Fi) copy the SD card's CAN logs.
//
// Runs only while update mode has joined Wi-Fi (wifi_ota.h), so only with the engine off.
//   GET /logs?k=KEY               one line per log: "LOG00023.CSV,1234567"
//   GET /log?k=KEY&f=LOG00023.CSV  the file itself
//   GET /log?k=KEY&f=...&z=1       the same, packed to about 40 % (see log_server.cpp)
// KEY is a random code made each time update mode joins Wi-Fi. The node sends it to the
// phone over Bluetooth in the status ("ready 192.168.43.57 key 1a2b3c4d"), so nobody else
// on the same Wi-Fi can read the logs. The file being written right now isn't listed.
//
// While a file is being sent the main loop waits (like an OTA upload does), so CAN frames
// and the dash link pause. The engine is off, so nothing is lost but bench data.
#pragma once
#include <Arduino.h>

class SdLog;

class LogServer {
public:
    void attach(SdLog *log) { log_ = log; }
    void begin(const String &key);
    void stop();
    void handle();
    // Bumped on every request, so update mode can stay on while the phone is downloading.
    uint32_t requests() const { return requests_; }

    // used by the request handlers
    SdLog *log_ = nullptr;
    String key_;
    uint32_t requests_ = 0;

private:
    bool running_ = false;
};

extern LogServer logServer;
