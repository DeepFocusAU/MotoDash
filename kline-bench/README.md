# K-Line bench programs

For the breadboard builds: a LOLIN D32 Pro logger and a Feather that plays the Honda ECU.

| Build | Board | What it does |
|---|---|---|
| `simulator` | Adafruit HUZZAH32 Feather (not V2) | Pretends to be the ECU: needs the real wake-up, then answers tables 0x00, 0x11 and 0xD1 |
| `logger` | D32 Pro | Test program: wiring check, then 100 good exchanges in a row |
| `datalog` | D32 Pro | First data from the bike, no laptop: one scan of all 256 tables, then live data to SD |

The finished sender for the MotoDash phone app is `../kline-node` (`env:d32pro`).

**Status:** all programs pass the PC tests in `test/` (`./test/run.sh`, needs g++). Not yet compiled for the ESP32 or run on hardware.

## Upload (PlatformIO, from this folder)
    pio run -e simulator -t upload --upload-port COMx
    pio run -e logger    -t upload --upload-port COMy
    pio device monitor -p COMy

## Logger keys (serial monitor, 115200)
| Key | Does | SD file |
|---|---|---|
| w | Checks this board's own K-Line wiring and names what to look at. Also runs at power-up | |
| b | Bench test: passes after 100 good exchanges in a row | BENCH000.CSV |
| s | Asks for all 256 tables and logs every reply | SCAN000.CSV |
| l | Live data | LIVE000.CSV |
| a | Scan, then live data (what `datalog` does at power-up) | both |
| x | Stop and close the file (before removing the card) | |

Against the simulator a scan finds exactly 3 tables.

LED: short flash every 2 s = running. On = good replies. Three flashes = a failed exchange. Rapid blinking = no SD card.

None of these programs has a command that writes to the ECU: they send only wake-up, init and table-read messages.
