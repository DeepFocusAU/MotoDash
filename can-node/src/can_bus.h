// can_bus.h - access to the bike's CAN bus (ESP32 TWAI controller).
//
// Normal operation is receive-only (listen-only, TX parked on IO25, transceiver D held recessive).
// MotoScan diagnostic mode (motoscan.h) is the only exception: engine off, started from the phone,
// the controller is reinstalled in normal mode with TX on the transceiver so it can send
// diagnostic requests. Leaving diagnostic mode restores both read-only layers.
#pragma once
#include <Arduino.h>

struct CanFrame {
    uint32_t id;
    uint8_t  dlc;
    uint8_t  data[8];
};

struct CanStats {
    uint32_t frames   = 0;
    uint32_t missed   = 0;    // frames lost because the receive queue was full
    uint32_t overruns = 0;    // frames lost in the controller's hardware FIFO
    uint32_t rxErrors = 0;    // bus errors: a wrong bit rate or bad wiring shows here
    bool     running  = false;
};

class CanBus {
public:
    // Puts the transceiver in a safe state. Call first thing in setup(), in every build.
    static void holdTransceiverSilent();

    // Listen-only, TX parked. The normal state.
    bool begin();

    // Returns true and fills 'out' if a frame is waiting. Never blocks.
    bool read(CanFrame &out);

    // Waits up to timeoutMs for a frame. Used by the diagnostic transport.
    bool readWait(CanFrame &out, uint32_t timeoutMs);

    // Call about once a second: restarts the controller if needed, updates stats.
    void service();

    // ---- MotoScan diagnostic mode ----
    // Reinstalls the controller in normal mode with TX on the transceiver. Engine off only:
    // the caller (MotoScan) checks that. Returns false (and stays read-only) on failure.
    bool enterDiag();
    // Back to listen-only with TX parked and the transceiver held recessive.
    void exitDiag();
    bool diagActive() const { return diag_; }
    // Sends one standard 11-bit frame. Refused unless diagnostic mode is active.
    bool send(uint32_t id, const uint8_t *data, uint8_t len);
    // Drops anything waiting in the receive queue.
    void flush();

    const CanStats &stats() const { return stats_; }

private:
    bool install(bool transmit);
    void uninstall();

    bool installed_ = false;
    bool diag_ = false;
    CanStats stats_;
};
