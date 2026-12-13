#include "sdlog.h"
#include "config.h"
#include <SD.h>
#include <SPI.h>

// Longest line: "4294967295,7FF,8,1122334455667788\n"
static constexpr int LOG_LINE_LEN = 40;

const char *SdLog::stateName() const {
    switch (state_) {
    case State::Starting: return "starting";
    case State::NoCard:   return "no card";
    case State::Logging:  return "logging";
    default:              return "FAILED";
    }
}

void SdLog::begin() {
    cardLock_ = xSemaphoreCreateMutex();
    buf_ = xStreamBufferCreate(SD_BUFFER_BYTES, 1);
    if (!buf_) {
        state_ = State::NoCard;
        return;
    }
    // Core 0: the Arduino loop, which handles CAN and the dash link, runs on core 1.
    xTaskCreatePinnedToCore(taskEntry, "sdlog", 8192, this, 1, nullptr, 0);
}

void SdLog::log(const CanFrame &f, uint32_t now) {
    if (state_ != State::Logging || paused_) return;

    char line[LOG_LINE_LEN];
    int n = snprintf(line, sizeof(line), "%lu,%03lX,%u,", (unsigned long)now,
                     (unsigned long)f.id, f.dlc);
    for (uint8_t i = 0; i < f.dlc; i++) n += snprintf(line + n, sizeof(line) - n, "%02X", f.data[i]);
    line[n++] = '\n';

    StreamBufferHandle_t b = buf_;                  // null while it's freed for Wi-Fi mode
    if (!b) return;
    if (xStreamBufferSpacesAvailable(b) < (size_t)n) {
        dropped_ = dropped_ + 1;
        return;
    }
    xStreamBufferSend(b, line, n, 0);
}

void SdLog::logText(const char *tag, const char *text, uint32_t now) {
    if (state_ != State::Logging || paused_) return;

    char line[128];
    const int n = snprintf(line, sizeof(line), "%lu,%s,%s\n", (unsigned long)now, tag, text);
    if (n <= 0 || n >= (int)sizeof(line)) return;

    StreamBufferHandle_t b = buf_;                  // null while it's freed for Wi-Fi mode
    if (!b) return;
    if (xStreamBufferSpacesAvailable(b) < (size_t)n) {
        dropped_ = dropped_ + 1;
        return;
    }
    xStreamBufferSend(b, line, n, 0);
}

void SdLog::taskEntry(void *self) {
    static_cast<SdLog *>(self)->run();
    vTaskDelete(nullptr);
}

// The lowest-numbered LOGnnnnn.CSV on the card other than 'keep', or 0 if there is none.
static unsigned oldestFileNumber(unsigned keep) {
    unsigned lowest = 0;
    File root = SD.open("/");
    if (!root) return 0;
    for (File f = root.openNextFile(); f; f = root.openNextFile()) {
        unsigned num;
        if (!f.isDirectory() && sscanf(f.name(), "LOG%u.CSV", &num) == 1 && num != keep &&
            (lowest == 0 || num < lowest))
            lowest = num;
        f.close();
    }
    root.close();
    return lowest;
}

// Card full: deletes the oldest logs until there's room again. Holds the card lock.
void SdLog::makeRoom() {
    lockCard();
    const uint64_t total = SD.totalBytes();
    if (total > 0) {
        const uint64_t want = max((uint64_t)SD_MIN_FREE_BYTES, total / 20);
        for (int i = 0; i < 50; i++) {                     // a bounded amount of work per check
            const uint64_t used = SD.usedBytes();
            if (used + want <= total) break;
            const unsigned n = oldestFileNumber(currentNum_);
            if (n == 0) break;
            char path[20];
            snprintf(path, sizeof(path), "/LOG%05u.CSV", n);
            SD.remove(path);
            deleted_ = deleted_ + 1;
        }
    }
    unlockCard();
}

// Returns the number after the highest LOGnnnnn.CSV on the card.
static unsigned nextFileNumber() {
    unsigned highest = 0;
    File root = SD.open("/");
    if (!root) return 1;
    for (File f = root.openNextFile(); f; f = root.openNextFile()) {
        unsigned num;
        if (sscanf(f.name(), "LOG%u.CSV", &num) == 1 && num > highest) highest = num;
        f.close();
    }
    root.close();
    return highest + 1;
}

void SdLog::run() {
    static SPIClass spi(HSPI);      // static: the SD library keeps a pointer to it
    spi.begin(PIN_SD_SCLK, PIN_SD_MISO, PIN_SD_MOSI, PIN_SD_CS);

    // A reset during a write can leave the card busy for a while, so try a few times.
    bool mounted = false;
    for (int attempt = 0; attempt < SD_MOUNT_TRIES && !mounted; attempt++) {
        if (attempt > 0) {
            SD.end();
            vTaskDelay(pdMS_TO_TICKS(SD_MOUNT_RETRY_MS));
        }
        mounted = SD.begin(PIN_SD_CS, spi, SD_SPI_HZ);
    }
    if (!mounted) {
        state_ = State::NoCard;
        return;
    }

    // One file per power-on, and a new one after each pause (Wi-Fi mode, see setPaused()).
    File file;
    // The first file opens straight away: checking free space can take a few seconds on a big
    // card, and the start of a key-on is worth logging. A full card is caught when a write fails.
    auto openNext = [&]() -> bool {
        if (currentNum_ != 0) makeRoom();
        char path[20];
        lockCard();
        currentNum_ = nextFileNumber();
        snprintf(fileName_, sizeof(fileName_), "LOG%05u.CSV", currentNum_);
        snprintf(path, sizeof(path), "/%s", fileName_);
        file = SD.open(path, FILE_WRITE);
        if (file) {
            file.println("ms,id,len,data");
            file.flush();
        }
        unlockCard();
        return (bool)file;
    };
    if (!openNext()) {
        makeRoom();                                 // full card: free some space and try once more
        if (!openNext()) {
            state_ = State::Failed;
            return;
        }
    }
    state_ = State::Logging;

    static uint8_t chunk[4096];
    uint32_t lastFlush = millis();
    uint32_t lastRoomCheck = millis();
    int writeFailures = 0;                          // in a row: a card that can't be written at all
    for (;;) {
        if (paused_) {
            // Wi-Fi mode: close the file so the log server has the card to itself
            if (file) {
                lockCard();
                file.close();
                unlockCard();
                file = File();
                snprintf(fileName_, sizeof(fileName_), "-");
            }
            // ...and give its 32 kB buffer back: Wi-Fi, the log server and OTA need the heap.
            // Safe: log() and logText() run in the loop task, which set paused_ before this,
            // and they skip a missing buffer.
            if (buf_) {
                StreamBufferHandle_t b = buf_;
                buf_ = nullptr;
                vStreamBufferDelete(b);
            }
            vTaskDelay(pdMS_TO_TICKS(200));
            continue;
        }
        if (!buf_) {
            // back from Wi-Fi mode: the buffer again (the heap may need a moment after Wi-Fi off)
            StreamBufferHandle_t b = xStreamBufferCreate(SD_BUFFER_BYTES, 1);
            if (!b) {
                vTaskDelay(pdMS_TO_TICKS(500));
                continue;
            }
            buf_ = b;
        }
        if (!file && !openNext()) {
            state_ = State::Failed;
            return;
        }
        const size_t got = xStreamBufferReceive(buf_, chunk, sizeof(chunk), pdMS_TO_TICKS(200));
        if (got > 0) {
            lockCard();
            const bool ok = file.write(chunk, got) == got;
            unlockCard();
            if (!ok) {
                // most likely the card is full: free the oldest logs and carry on in a new file
                // (this chunk is lost). Only a card that still can't be written counts as failed.
                lockCard();
                file.close();
                unlockCard();
                file = File();
                if (++writeFailures >= 3 || !openNext()) {
                    state_ = State::Failed;
                    return;
                }
                continue;
            }
            writeFailures = 0;
            bytes_ = bytes_ + got;
        }
        if (millis() - lastRoomCheck >= SD_ROOM_CHECK_MS) {
            lastRoomCheck = millis();
            makeRoom();
        }
        // Key-off cuts power with no warning, so this is the most that can be lost.
        if (millis() - lastFlush >= SD_FLUSH_MS) {
            lastFlush = millis();
            lockCard();
            file.flush();
            unlockCard();
        }
    }
}
