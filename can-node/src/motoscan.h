// motoscan.h - MotoScan: read and clear fault codes from the phone, on the same node and firmware.
//
// Two parts, both driven by the MotoScan app over BLE (newline-delimited JSON on
// BLE_DIAG_CMD_UUID / BLE_DIAG_EVT_UUID, see README "MotoScan"):
//
//  - Sniff: a live table of CAN IDs. Passive: works in normal (listen-only) operation.
//  - Diagnostic mode: OBD-II / UDS requests over ISO-TP (find ECUs, read codes, clear codes,
//    ECU info, raw requests). The only time this node transmits on the bike's bus.
//
// Diagnostic mode safety:
//  - Only entered on request from the phone, with the engine off, not in SIM or Wi-Fi update mode.
//  - Read-only by default: find ECUs, read codes, ECU info. Clearing and raw requests need the
//    phone to start the session with "readOnly":false, and MOTOSCAN_ALLOW_CLEAR 1 in the build.
//  - Left at once if rpm appears on 0x120 (checked on every frame, also mid-request), the phone
//    unsubscribes or disconnects, SIM / update mode starts, or after DIAG_IDLE_MS with no command.
//  - Leaving restores listen-only mode, TX parked, transceiver held recessive.
//  - LED shows blue while diagnostic mode is on.
// Telemetry, decoding and SD logging carry on throughout: every frame read while waiting for a
// reply is passed to the same frame handler as the main loop.
#pragma once
#include <Arduino.h>
#include "can_bus.h"

class BleLink;

class MotoScan {
public:
    using FrameSink = void (*)(const CanFrame &f);

    void begin(CanBus *can, BleLink *ble, FrameSink sink);

    // Call every loop. engineRunning: rpm from the decoder. blocked: SIM or Wi-Fi update active.
    void poll(uint32_t now, bool engineRunning, bool blocked);

    // Every received frame, from the main frame handler. Feeds the sniff table.
    void onFrame(const CanFrame &f);

    bool active() const;          // diagnostic mode on (node may transmit)
    bool sniffing() const;
    const char *stateName() const;
};

extern MotoScan motoScan;
