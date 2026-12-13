// sdlog.h - records every CAN frame to the SD card, in the background.
//
// Card writes can stall for a long time, so they run in their own task on the
// other core, behind a buffer. A slow or failed card only loses log lines: it
// never holds up CAN reception or the link to the dash.
#pragma once
#include <Arduino.h>
#include <freertos/FreeRTOS.h>
#include <freertos/stream_buffer.h>
#include <freertos/semphr.h>
#include "can_bus.h"

class SdLog {
public:
    enum class State : uint8_t {
        Starting,   // looking for the card
        NoCard,     // no usable card at startup: logging is off
        Logging,
        Failed      // was logging, then a write failed: card full or removed
    };

    void begin();

    // Queues one frame. Never blocks.
    void log(const CanFrame &f, uint32_t nowMs);

    // Queues a text line: "ms,tag,text". Never blocks. Used for GPS sentences.
    void logText(const char *tag, const char *text, uint32_t nowMs);

    State state() const { return state_; }
    const char *stateName() const;
    const char *fileName() const { return fileName_; }
    uint32_t kBytes() const { return bytes_ / 1024; }
    uint32_t dropped() const { return dropped_; }
    // Old logs deleted to make room since power-on (card full, see SD_MIN_FREE_BYTES).
    uint32_t deleted() const { return deleted_; }

    // Held while the card is in use, so the log server (log_server.h) can read
    // files on the card while this keeps writing.
    // Wi-Fi mode (update / log download): stop logging and close the file, so the log server
    // has the card to itself. Logging resumes in a new file when unpaused.
    void setPaused(bool on) { paused_ = on; }
    bool paused() const { return paused_; }

    void lockCard() { if (cardLock_) xSemaphoreTake(cardLock_, portMAX_DELAY); }
    void unlockCard() { if (cardLock_) xSemaphoreGive(cardLock_); }

private:
    // Freed while paused (Wi-Fi mode needs the heap), made again on resume. Only the sdlog task
    // changes it; log() and logText() read it once and skip it when null.
    StreamBufferHandle_t volatile buf_ = nullptr;
    SemaphoreHandle_t cardLock_ = nullptr;
    volatile bool paused_ = false;
    volatile uint32_t deleted_ = 0;
    unsigned currentNum_ = 0;           // number of the file being written
    volatile State state_ = State::Starting;
    volatile uint32_t bytes_ = 0;
    volatile uint32_t dropped_ = 0;
    char fileName_[16] = "-";

    static void taskEntry(void *self);
    void run();
    void makeRoom();
};
