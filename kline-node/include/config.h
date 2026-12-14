// config.h - K-Line node settings. One node type for every K-Line bike; the bike profile
// picks the protocol details and decoder. First bike: Honda CRF450RL/L on Damien's ESP32-S3 board.
#pragma once

// ---------------- Bike -----------------------------------------
// Must match the bike picked in MotoDash (Diagnostics > BIKE, Bike.nodeProfile).
#define BIKE_HONDA_CRF450RL_KLINE 2
#ifndef BIKE_PROFILE
#define BIKE_PROFILE       BIKE_HONDA_CRF450RL_KLINE
#endif
#if BIKE_PROFILE == BIKE_HONDA_CRF450RL_KLINE
#define BIKE_NAME          "Honda CRF450RL"
#else
#error "Unknown BIKE_PROFILE for the K-Line node"
#endif

// ---------------- K-Line (transistor interface, DISCRETE_KLINE) -----
#define PIN_KLINE_TX       17
#define PIN_KLINE_RX       16
#define KLINE_BAUD         10400
// Rev B board (hardware/revB): TX drives the base of Q1 (MMBT3904 NPN), whose collector pulls the
// K-Line low, so a HIGH on TX = line LOW: inverted. RX comes from the K-Line through a resistor
// divider with BAT54S clamps: same polarity, not inverted.
#define KLINE_TX_INVERT    1
#define KLINE_RX_INVERT    0
#define KLINE_WAKE_LOW_MS  70       // Honda wake-up: line low ...
#define KLINE_WAKE_HIGH_MS 130      // ... then high before the first byte
#define KLINE_REPLY_MS     120      // give up on a reply after this
#define KLINE_POLL_MS      40       // one table request per this (about 20 a second at most)
#define KLINE_FRESH_MS     1000     // no good reply this long: data shown as unknown, then re-init
#define KLINE_TABLE        0x11     // main data table; falls back to KLINE_TABLE_ALT
#define KLINE_TABLE_ALT    0x10

// ---------------- Battery sense ------------------------------
// Bike 12 V -> VBAT_R_TOP -> GPIO1 -> VBAT_R_BOTTOM -> GND. Set the resistors to the board's
// BOM and compare with a multimeter (VBAT_CAL). The ECU's own battery reading is used instead
// whenever K-Line data is fresh.
#define PIN_VBAT           1
#define VBAT_R_TOP         100.0f   // kOhm, R20 (100k 1%) on rev B
#define VBAT_R_BOTTOM      15.0f    // kOhm, R21 (15k 1%) on rev B: 16 V reads 2.09 V at the pin
#define VBAT_CAL           1.000f
#define VBAT_MIN_VALID_MV  3000
#define VBAT_SAMPLES       8

// ---------------- Bluetooth LE link (shared ble_link.cpp) -----------
// Same service and UUIDs as the 701 CAN node: the phone scans by service UUID, so it finds
// either node. Only one bike's node is powered at a time.
#define BLE_ENABLE         1
#define BLE_DEVICE_NAME    "MotoDash KLine"
#define BLE_SERVICE_UUID   "7a1e0001-4b8f-4c1e-9a70-701d45a00001"
#define BLE_FRAME_UUID     "7a1e0002-4b8f-4c1e-9a70-701d45a00001"
#define BLE_TAPS_UUID      "7a1e0003-4b8f-4c1e-9a70-701d45a00001"
#define BLE_MODE_UUID      "7a1e0004-4b8f-4c1e-9a70-701d45a00001"
#define BLE_OTA_UUID       "7a1e0005-4b8f-4c1e-9a70-701d45a00001"
#define FRAME_MS           40       // 25 frames/s to the phone, like the CAN node

// No Wi-Fi updates on this node yet: upload over USB-C. NODE UPDATE on the phone says so.
#ifndef OTA_PASSWORD
#define OTA_PASSWORD       ""
#endif
#define FW_VERSION         "K0.1"
