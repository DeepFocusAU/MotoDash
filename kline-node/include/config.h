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

// ---------------- Board ----------------------------------------
// Rev B PCB (ESP32-S3) by default. -DBOARD_D32PRO=1 (env:d32pro) = LOLIN D32 Pro with a TIP120
// K-Line interface: adds SD log, Wi-Fi updates and log download, status LED and piezo switch,
// with the same code as the 701 CAN node (../can-node).
#ifdef BOARD_D32PRO
#define BOARD_NAME         "LOLIN D32 Pro"
#define PIN_KLINE_TX       25
#define PIN_KLINE_RX       26
#define PIN_STATUS_LED     5        // on-board LED, on = LOW
#define NODE_HAS_SD        1
#define NODE_HAS_WIFI      1
#define NODE_HAS_TAPS      1
#ifndef NODE_HAS_GPS
#define NODE_HAS_GPS       0        // 1 = NEO-6M fitted: module TX -> GPIO35. The phone has its own GPS
#endif
#else
#define BOARD_NAME         "MotoDash K-Line PCB rev B"
#define PIN_KLINE_TX       17
#define PIN_KLINE_RX       16
#define NODE_HAS_SD        0
#define NODE_HAS_WIFI      0
#define NODE_HAS_TAPS      0
#define NODE_HAS_GPS       0
#endif
#if NODE_HAS_WIFI && !NODE_HAS_SD
#error "NODE_HAS_WIFI needs NODE_HAS_SD: the log server reads the SD log"
#endif

// ---------------- K-Line (transistor interface, DISCRETE_KLINE) -----
#define KLINE_BAUD         10400
// Both boards: TX drives an NPN base (rev B: Q1 MMBT3904. D32 Pro: TIP120), whose collector pulls the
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
#define KLINE_TABLE_STATUS 0xD1     // neutral / stand / engine running, on other Hondas
#define KLINE_STATUS_MS    500      // how often it's read. Dropped until the next wake-up if it never answers
// Raw throttle value at full throttle. 160 = the 1.6 per % used so far; another Honda project gives
// 0-121. Check: key on, engine off, full throttle, and read tps_raw in the status line.
#define KLINE_TPS_RAW_MAX  160

// ---------------- Gear, worked out from rpm and speed (gear_calc.h) ----
// Ratios from Honda's 2021 CRF450RL owner's manual. CHANGE GEAR_FINAL if the sprockets aren't 13/51.
#define GEAR_PRIMARY       2.357f
#define GEAR_RATIOS        {2.357f, 1.705f, 1.300f, 1.090f, 0.916f, 0.793f}
#define GEAR_FINAL         3.923f
// Rolling circumference of the rear tyre in metres: estimated for the 120/80-18. This also soaks up
// any error in the ECU's speed. To set it, hold a steady speed in a known gear and read the log:
//   GEAR_WHEEL_M = 2.357 x gear ratio x 3.923 x 16.667 x km/h / rpm
#define GEAR_WHEEL_M       2.04f
#define GEAR_TOLERANCE     0.07f    // 5th and 6th are 15 % apart, so this can't match two
#define GEAR_MIN_KMH       8        // below this, whole km/h steps are too coarse
#define GEAR_MIN_RPM       1200
#define GEAR_FIND_READS    3        // at about 20 reads/s
#define GEAR_LOSE_READS    8

// ---------------- Battery sense ------------------------------
// Bike 12 V -> VBAT_R_TOP -> GPIO1 -> VBAT_R_BOTTOM -> GND. Set the resistors to the board's
// BOM and compare with a multimeter (VBAT_CAL). The ECU's own battery reading is used instead
// whenever K-Line data is fresh.
#ifdef BOARD_D32PRO
#define PIN_VBAT           -1       // no divider fitted: battery voltage comes from the ECU only
#else
#define PIN_VBAT           1
#endif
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

// ---------------- SD card log (../can-node/src/sdlog.h) -------------
#ifdef BOARD_D32PRO
#define PIN_SD_MISO        19
#define PIN_SD_MOSI        23
#define PIN_SD_SCLK        18
#define PIN_SD_CS          4
#endif
#define SD_SPI_HZ          20000000
#define SD_BUFFER_BYTES    16384    // about 10 s of K-Line traffic
#define SD_FLUSH_MS        2000     // at most this much log is lost when the key goes off
#define SD_MOUNT_TRIES     6
#define SD_MOUNT_RETRY_MS  500
#define SD_MIN_FREE_BYTES  (128ULL * 1024 * 1024)
#define SD_ROOM_CHECK_MS   30000
#define LOG_DECODED_MS     200      // one readable line of decoded values this often

// ---------------- Piezo switch (../can-node/src/taps.h) -------------
#define PIN_TAP_SWITCH     32       // pulses to GND. 3.3 V max
#define TAP_QUIET_MS       40
#define TAP_GAP_MS         450
#define TAP_MAX            4

// ---------------- GPS, optional (../can-node/src/gps.h) -------------
#define PIN_GPS_RX         35
#define GPS_BAUD           9600
#define GPS_FRESH_MS       5000
#define GPS_TIME_ZONE      "AEST-10AEDT,M10.1.0,M4.1.0/3"

// ---------------- Wi-Fi updates (../can-node/src/wifi_ota.h) --------
// D32 Pro only. The rev B PCB uploads over USB-C, and NODE UPDATE on the phone says so.
#define OTA_HOSTNAME       "kline-node"     // reached as kline-node.local
#define OTA_CONNECT_MS     30000
#define OTA_IDLE_MS        600000
#ifndef OTA_PASSWORD
#define OTA_PASSWORD       ""
#endif
#define FW_VERSION         "K1.1"   // K1.1: gear worked out from rpm and speed. K1.0: D32 Pro board, SD log, Wi-Fi updates, LED, status table, K-Line in its own task
