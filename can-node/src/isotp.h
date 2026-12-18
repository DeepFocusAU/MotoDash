// isotp.h - minimal ISO 15765-2 (ISO-TP) transport for MotoScan diagnostic mode.
// Requests are always single frames (<= 7 bytes); responses may be multi-frame.
#pragma once
#include <Arduino.h>
#include "can_bus.h"

namespace IsoTp {
enum : int {
    ERR_TIMEOUT  = -1,
    ERR_SEND     = -2,
    ERR_OVERFLOW = -3,
    ERR_SEQ      = -4,
    ERR_TOO_LONG = -5,
    ERR_ABORT    = -6,   // the frame hook asked to stop (engine started)
};

// Every frame read while waiting is passed here, so decoding and SD logging carry on.
// Return false to abort the wait.
using FrameHook = bool (*)(const CanFrame &f);

int send(CanBus &can, uint32_t txId, const uint8_t *data, size_t len);

// One whole message from rxId. Flow control goes to fcId. Returns length or a negative error.
int receive(CanBus &can, FrameHook hook, uint32_t rxId, uint32_t fcId, uint8_t *buf, size_t max,
            uint32_t timeoutMs);

const char *errName(int err);
}
