#include "isotp.h"
#include "config.h"

namespace IsoTp {

static void sendFlowControl(CanBus &can, uint32_t id) {
    // clear to send, block size 0 (everything), STmin 0
    const uint8_t d[8] = {0x30, 0x00, 0x00, DIAG_PAD, DIAG_PAD, DIAG_PAD, DIAG_PAD, DIAG_PAD};
    can.send(id, d, 8);
}

int send(CanBus &can, uint32_t txId, const uint8_t *data, size_t len) {
    if (len == 0 || len > 7) return ERR_TOO_LONG;
    uint8_t f[8];
    memset(f, DIAG_PAD, sizeof(f));
    f[0] = (uint8_t)len;                // single frame
    memcpy(f + 1, data, len);
    return can.send(txId, f, 8) ? (int)len : ERR_SEND;
}

int receive(CanBus &can, FrameHook hook, uint32_t rxId, uint32_t fcId, uint8_t *buf, size_t max,
            uint32_t timeoutMs) {
    uint32_t start = millis();
    size_t total = 0, got = 0;
    uint8_t seq = 1;
    bool multi = false;

    while (true) {
        const uint32_t el = millis() - start;
        if (el >= timeoutMs) return ERR_TIMEOUT;

        CanFrame f;
        if (!can.readWait(f, timeoutMs - el)) continue;
        if (hook && !hook(f)) return ERR_ABORT;
        if (f.id != rxId || f.dlc < 1) continue;

        const uint8_t pci = f.data[0] >> 4;
        if (!multi) {
            if (pci == 0x0) {           // single frame
                const size_t len = f.data[0] & 0x0F;
                if (len == 0 || len > 7 || len > (size_t)(f.dlc - 1)) continue;
                if (len > max) return ERR_OVERFLOW;
                memcpy(buf, f.data + 1, len);
                return (int)len;
            }
            if (pci == 0x1 && f.dlc == 8) {   // first frame
                total = ((size_t)(f.data[0] & 0x0F) << 8) | f.data[1];
                if (total > max) return ERR_OVERFLOW;
                got = min((size_t)6, total);
                memcpy(buf, f.data + 2, got);
                seq = 1;
                multi = true;
                sendFlowControl(can, fcId);
                start = millis();
            }
            continue;
        }

        if (pci != 0x2) continue;       // consecutive frames only
        if ((f.data[0] & 0x0F) != (seq & 0x0F)) return ERR_SEQ;
        const size_t n = min((size_t)7, total - got);
        memcpy(buf + got, f.data + 1, n);
        got += n;
        seq++;
        if (got >= total) return (int)total;
        start = millis();
    }
}

const char *errName(int err) {
    switch (err) {
    case ERR_TIMEOUT:  return "timeout";
    case ERR_SEND:     return "send_failed";
    case ERR_OVERFLOW: return "overflow";
    case ERR_SEQ:      return "sequence_error";
    case ERR_TOO_LONG: return "request_too_long";
    case ERR_ABORT:    return "engine_started";
    default:           return "unknown";
    }
}

}  // namespace IsoTp
