# MotoDash K-Line node

One of MotoDash's two node types: **can-node** (bikes with a CAN bus, e.g. Husqvarna 701) and
**kline-node** (bikes read through a K-Line diagnostic port). Each supports several bikes
through a bike profile (`BIKE_PROFILE` in `include/config.h`, matching the bike picked in
MotoDash). First K-Line bike: **Honda CRF450RL/L** (2025, AU), through the 4-pin diagnostic
connector.

Both nodes send the same 42-byte telemetry frame over the same Bluetooth LE service, so the
phone app treats them alike. Shared code is compiled straight from `../can-node`:
`telemetry_packet.h` (the frame) and `ble_link.cpp` (the Bluetooth link).

## Board
Damien's PCB (rev B): ESP32-S3-WROOM-1-N16R8, USB-C on the S3's own USB (no driver), transistor
K-Line interface (TX GPIO17, RX GPIO16), battery sense on GPIO1.

## Build and upload
    pio run -e node -t upload        # over USB-C
    pio run -e selftest -t upload    # no bike: made-up ECU data over Bluetooth
Serial monitor at 115200: `s` = status, `d` = raw K-Line dump on/off.

## Honda protocol
Wake: line low 70 ms, high 130 ms, then 10400 baud. `FE 04 FF FF`, then `72 05 00 F0 99`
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
