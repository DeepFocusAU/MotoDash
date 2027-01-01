# MotoDash K-Line node

One of MotoDash's two node types: **can-node** (bikes with a CAN bus, e.g. Husqvarna 701) and
**kline-node** (bikes read through a K-Line diagnostic port). Each supports several bikes
through a bike profile (`BIKE_PROFILE` in `include/config.h`, matching the bike picked in
MotoDash). First K-Line bike: **Honda CRF450RL/L** (2025, AU), through the 4-pin diagnostic
connector.

Both nodes send the same 42-byte telemetry frame over the same Bluetooth LE service, so the
phone app treats them alike. Shared code is compiled straight from `../can-node`:
`telemetry_packet.h` (the frame) and `ble_link.cpp` (the Bluetooth link).

## Boards
| Build | Board |
|---|---|
| `node` | Damien's PCB (rev B): ESP32-S3-WROOM-1-N16R8, USB-C, transistor K-Line (TX GPIO17, RX GPIO16), battery sense on GPIO1 |
| `d32pro` | LOLIN D32 Pro with a TIP120 K-Line interface: TX GPIO25, RX GPIO26 |

The D32 Pro build adds what the 701 CAN node has, using the same code: SD log, Wi-Fi firmware updates,
log download to the phone (CAN LOGS), piezo switch, crash reports on the phone, find-my-bike beacon, and an
optional GPS (`-DNODE_HAS_GPS=1`, module TX to GPIO35).

**Status of `d32pro`:** the K-Line driver, decoder and LED pass the PC tests in `../kline-bench/test`.
Not yet compiled for the ESP32 or run on hardware.

## Build and upload
    pio run -e node -t upload               # rev B PCB, over USB-C
    pio run -e d32pro -t upload             # D32 Pro, over USB (the first time)
    pio run -e d32pro_ota -t upload         # D32 Pro, over Wi-Fi: tap NODE UPDATE on the phone first
    pio run -e d32pro_selftest -t upload    # no bike: made-up ECU data over Bluetooth and to SD

For Wi-Fi updates, copy `secrets.example.ini` to `secrets.ini` and set `ota_password` before the first USB
upload. The rest is as for the 701: see "Over-the-air updates" in `../can-node/README.md`, with
`kline-node.local` as the name.

Serial monitor at 115200: `s` = status, `d` = raw K-Line dump on/off, `w` = Wi-Fi networks in range (D32 Pro).

## LED (D32 Pro)
| LED | Meaning | 701 node |
|---|---|---|
| Steady on | ECU data good, phone connected | Green |
| One short flash every 2 s | ECU data good, no phone yet | Green |
| Three flashes, pause | No answer from the ECU | Red |
| Rapid blinking | No SD card, or it can't be written | Amber |
| Slow even blink | Made-up data (SIM) | Flashing |
| Two flashes, pause | Wi-Fi update mode | |
| On, with a short gap every second | Firmware upload under way | |

## Expected data
From other Hondas' tables. **Confirm on the CRF450RL.**

| Value | Table, byte | Conversion | Phone | SD log |
|---|---|---|---|---|
| RPM | 0x11, 0-1 | high byte first | yes | yes |
| Throttle | 0x11, 3 | raw / `KLINE_TPS_RAW_MAX` | yes | yes, and raw |
| Coolant | 0x11, 5 | - 40 degC | yes | yes |
| Intake air | 0x11, 7 | - 40 degC | no field | yes |
| Manifold pressure | 0x11, 9 | kPa | no field | yes |
| Battery | 0x11, 12 | / 10 V | yes | yes |
| Speed | 0x11, 13 | km/h | yes | yes |
| Injector time? | 0x11, 14-15 | unknown | no | raw |
| Neutral / stand | 0xD1, 0 | 0 in gear, 1 neutral or clutch in, 3 stand down | sent, not shown yet | yes |
| Gear 1-6 | worked out | rpm / speed against Honda's ratios (`GEAR_*` in config.h) | yes | yes |
| Engine running | 0xD1, 4 | not 0 | no field | yes |

"Sent, not shown yet": the app's Honda profile (`Bike.kt`) doesn't list STAND.

**Gear** needs about 8 km/h and the clutch out. It shows "-" while coasting, slipping the clutch or between gears, and "N" when stopped in neutral. Other sprockets: change `GEAR_FINAL`. The ECU has a gear position switch input (Honda wiring diagram, pin A-18), so a table scan may turn up the real gear.

## SD log (D32 Pro)
`LOGnnnnn.CSV`, in the 701 log's format: `ms,id,data`.

    1234,K11,0BB8...          raw bytes of table 0x11, every read
    1234,DEC,3000,45,72,...   decoded values, 5 times a second; the COL line at the top names them

## Honda protocol
Wake: line low 70 ms, high 130 ms, then 10400 baud. `FE 04 FF FF` (or `FE 04 72 8C`, tried in turn), then `72 05 00 F0 99`
(ECU answers `02 04 00 FA`). Poll table 0x11 (`72 05 71 11 07`), falling back to 0x10.
The byte layout is in `src/honda_decode.cpp`; confirm it on the bike with the raw dump.

Data: rpm, throttle, coolant and intake air temperature, MAP, battery voltage, road speed.
No gear, clutch, fan, kill switch or side stand. Speed goes out as km/h x 100 in both wheel
fields (MotoDash's Honda profile reads it at 0.01 km/h per count).

## Hardware files
`hardware/revB/`: Gerbers, JLC BOM and CPL, and a layer preview. From the BOM: Q1 (MMBT3904) drives
the K-Line (TX inverted in config.h), R20/R21 (100k/15k 1%) is the battery divider on GPIO1, and
U1 (LMR51430) makes 3.3 V straight from the bike's 12 V. Bench-check the 3.3 V rail before
fitting the board to the bike.
