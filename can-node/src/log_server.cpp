#include "log_server.h"
#include "sdlog.h"
#include <WebServer.h>
#include <SD.h>
#include <errno.h>

LogServer logServer;

static WebServer web(80);
static bool routed = false;

// "LOG00023.CSV": only the node's own log files, never a path.
static bool isLogName(const String &n) {
    return n.length() >= 8 && n.length() <= 16 && n.startsWith("LOG") && n.endsWith(".CSV") &&
           n.indexOf('/') < 0 && n.indexOf('\\') < 0;
}

static bool keyOk() {
    logServer.requests_++;
    if (logServer.key_.length() == 0 || web.arg("k") != logServer.key_) {
        web.send(403, "text/plain", "wrong key\n");
        return false;
    }
    return true;
}

static bool cardOk() {
    SdLog *log = logServer.log_;
    if (!log || (log->state() != SdLog::State::Logging && log->state() != SdLog::State::Failed)) {
        web.send(503, "text/plain", "no SD card\n");
        return false;
    }
    return true;
}

static void handleList() {
    if (!keyOk() || !cardOk()) return;
    SdLog *log = logServer.log_;
    const String current = log->fileName();
    String out;
    log->lockCard();
    File root = SD.open("/");
    if (root) {
        for (File f = root.openNextFile(); f; f = root.openNextFile()) {
            const String n = f.name();
            if (!f.isDirectory() && isLogName(n) && n != current)
                out += n + "," + String((unsigned long)f.size()) + "\n";
            f.close();
        }
        root.close();
    }
    log->unlockCard();
    // memory check: Wi-Fi, BLE and the card all need heap while logs are copied
    web.sendHeader("X-Heap", String("free ") + ESP.getFreeHeap() + " min " + ESP.getMinFreeHeap() + " largest " +
                   ESP.getMaxAllocHeap());
    web.send(200, "text/plain", out);
}

// Sends all of it. The Wi-Fi stack can take only part of a block when the shared radio is busy
// (Bluetooth), so keep going with the rest; give up only after a long stall or a lost client.
static bool writeAll(WiFiClient &client, const uint8_t *p, size_t n) {
    uint32_t lastProgress = millis();
    while (n > 0) {
        if (!client.connected()) return false;
        const size_t w = client.write(p, n);
        if (w > 0) {
            p += w;
            n -= w;
            lastProgress = millis();
        } else if (millis() - lastProgress > 15000) {
            return false;
        } else {
            delay(5);
        }
    }
    return true;
}

// ---- packed transfer (?z=1) --------------------------------------------------------------
// A CAN line "123456,120,8,0102030405060708" is ~31 bytes of text but ~12 bytes of data, so it is
// sent as a record and the phone (NodeLogs.kt) rebuilds the identical text. Any line that wouldn't
// come back byte for byte (header, GPS, anything odd) is sent as it is. Records:
//   0x80|len  delta-ms(varint)  id(2, big-endian)  data(len)   -> "ms,ID,len,DATA\n" (ID %03X)
//   0x00  n(varint)  bytes                                     -> bytes + "\n"
//   0x01  n(varint)  bytes                                     -> bytes (no newline: a cut-off line)
// The phone checks the rebuilt size against the size in /logs.
static constexpr size_t PACK_OUT = 8192;

class Packer {
public:
    // One static Packer, set up afresh for each file: no 8 kB heap block to find (or fail to find)
    // while Wi-Fi and BLE have the heap fragmented.
    void start(WiFiClient &c) {
        client_ = &c;
        len_ = 0;
        outLen_ = 0;
        prevMs_ = 0;
        ok_ = true;
    }
    bool ok() const { return ok_; }

    void feed(const uint8_t *p, size_t n) {
        for (size_t i = 0; i < n && ok_; i++) {
            const uint8_t b = p[i];
            if (b == '\n') { line(true); continue; }
            if (len_ == sizeof(buf_)) emitLiteral(0x01);     // over-long line: send it in pieces
            buf_[len_++] = b;
        }
    }
    // End of file: a last line without a newline, then the rest of the output.
    bool finish() {
        if (len_ > 0 && ok_) emitLiteral(0x01);
        flush();
        return ok_;
    }

private:
    WiFiClient *client_ = nullptr;
    uint8_t buf_[200];
    size_t len_ = 0;
    uint8_t out_[PACK_OUT];
    size_t outLen_ = 0;
    uint32_t prevMs_ = 0;
    bool ok_ = true;

    void put(uint8_t b) {
        if (outLen_ == sizeof(out_)) flush();
        out_[outLen_++] = b;
    }
    void putVarint(uint32_t v) {
        while (v >= 0x80) { put((uint8_t)(v | 0x80)); v >>= 7; }
        put((uint8_t)v);
    }
    // One HTTP chunk: size in hex, CRLF, data, CRLF.
    // Always empties out_, even after a failed send (the rest is dropped): put() relies on it.
    void flush() {
        if (ok_ && outLen_ > 0) {
            char head[12];
            const int h = snprintf(head, sizeof(head), "%X\r\n", (unsigned)outLen_);
            ok_ = writeAll(*client_, (const uint8_t *)head, h) &&
                  writeAll(*client_, out_, outLen_) &&
                  writeAll(*client_, (const uint8_t *)"\r\n", 2);
        }
        outLen_ = 0;
    }
    void emitLiteral(uint8_t tag) {
        put(tag);
        putVarint(len_);
        for (size_t i = 0; i < len_; i++) put(buf_[i]);
        len_ = 0;
    }
    static int hexVal(uint8_t c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;                                        // lowercase never comes back the same
    }
    void line(bool newline) {
        uint32_t ms, id;
        uint8_t dlc, data[8];
        if (newline && parseCan(ms, id, dlc, data)) {
            put(0x80 | dlc);
            putVarint(ms - prevMs_);
            put((uint8_t)(id >> 8));
            put((uint8_t)id);
            for (uint8_t i = 0; i < dlc; i++) put(data[i]);
            prevMs_ = ms;
            len_ = 0;
        } else {
            emitLiteral(newline ? 0x00 : 0x01);
        }
    }
    // "ms,ID,len,DATA" exactly as SdLog::log() writes it, or false.
    bool parseCan(uint32_t &ms, uint32_t &id, uint8_t &dlc, uint8_t *data) {
        if (len_ < 7 || len_ > 40) return false;
        buf_[len_] = 0;                                   // room: buf_ is bigger than 40
        unsigned long m, i;
        unsigned d;
        int pos = 0;
        if (sscanf((const char *)buf_, "%lu,%lX,%u,%n", &m, &i, &d, &pos) != 3 || pos <= 0) return false;
        if (d > 8 || i > 0xFFFF || m < prevMs_ || m - prevMs_ > 0x0FFFFFFF) return false;
        if (len_ != (size_t)pos + 2 * d) return false;
        for (unsigned k = 0; k < d; k++) {
            const int hi = hexVal(buf_[pos + 2 * k]), lo = hexVal(buf_[pos + 2 * k + 1]);
            if (hi < 0 || lo < 0) return false;
            data[k] = (uint8_t)(hi << 4 | lo);
        }
        // only if the phone's rebuilt text matches this line byte for byte
        char again[48];                                   // longer than any pos (<= 40) it's compared over
        const int n = snprintf(again, sizeof(again), "%lu,%03lX,%u,", m, i, d);
        if (n != pos || memcmp(again, buf_, pos) != 0) return false;
        ms = m; id = i; dlc = (uint8_t)d;
        return true;
    }
};

static void handleFile() {
    if (!keyOk() || !cardOk()) return;
    SdLog *log = logServer.log_;
    const String n = web.arg("f");
    const bool packed = web.arg("z") == "1";
    if (!isLogName(n) || n == String(log->fileName())) {
        web.send(404, "text/plain", "no such log\n");
        return;
    }
    log->lockCard();
    File f = SD.open("/" + n, FILE_READ);
    const size_t size = f ? f.size() : 0;
    log->unlockCard();
    if (!f) {
        web.send(404, "text/plain", "no such log\n");
        return;
    }

    // Read the first block before committing to a 200: a card that can't be read gets a clear
    // error instead of an empty reply.
    // 4-byte aligned in internal RAM: the SD driver then reads straight into it. Unaligned, it
    // bounces every 512-byte sector through a heap buffer, which fails when the heap is short.
    alignas(4) static uint8_t buf[8192];
    if (size > 0) {
        log->lockCard();
        errno = 0;
        const size_t first = f.read(buf, min(sizeof(buf), size));
        const int err = errno;
        f.seek(0);
        log->unlockCard();
        if (first == 0) {
            // does a small read work? (tells a card fault from a big-read problem)
            log->lockCard();
            errno = 0;
            const size_t small = f.read(buf, min((size_t)512, size));
            const int err2 = errno;
            f.close();
            log->unlockCard();
            const String why = String("card read failed: errno ") + err + " (" + strerror(err) + "), 512-byte read got " +
                               small + " errno " + err2 + ", card type " + SD.cardType() + ", sdlog " +
                               log->stateName() + ", heap " + ESP.getFreeHeap() + " free, " +
                               ESP.getMaxAllocHeap() + " largest\n";
            Serial.printf("# logs: %s %s", n.c_str(), why.c_str());
            web.send(500, "text/plain", why);
            return;
        }
    }

    Serial.printf("# logs: sending %s (%lu kB%s), heap %lu free, %lu largest\n", n.c_str(),
                  (unsigned long)(size / 1024), packed ? ", packed" : "",
                  (unsigned long)ESP.getFreeHeap(), (unsigned long)ESP.getMaxAllocHeap());
    WiFiClient client = web.client();
    client.setNoDelay(true);                // no Nagle pauses between writes
    size_t sent = 0;
    bool ok = true;
    if (packed) {
        // chunked: the packed size isn't known until it's done
        web.setContentLength(CONTENT_LENGTH_UNKNOWN);
        web.sendHeader("X-Log-Size", String((unsigned long)size));
        web.send(200, "application/x-husky701-packed", "");
        static Packer packerStore;                // ~8 kB: too big for the loop task's stack
        Packer *packer = &packerStore;
        packer->start(client);
        while (sent < size && client.connected() && packer->ok()) {
            const size_t want = min(sizeof(buf), size - sent);
            log->lockCard();
            const size_t got = f.read(buf, want);
            log->unlockCard();
            if (got == 0) break;
            packer->feed(buf, got);
            sent += got;
        }
        ok = sent == size && packer->finish() && writeAll(client, (const uint8_t *)"0\r\n\r\n", 5);
        client.stop();                      // the response is complete; nothing more follows
    } else {
        web.setContentLength(size);
        web.send(200, "text/csv", "");
        while (sent < size && client.connected()) {
            const size_t want = min(sizeof(buf), size - sent);
            log->lockCard();                // the logging task shares the card
            const size_t got = f.read(buf, want);
            log->unlockCard();
            if (got == 0) break;
            if (!writeAll(client, buf, got)) break;
            sent += got;
        }
        ok = sent == size;
    }
    log->lockCard();
    f.close();
    log->unlockCard();
    Serial.printf("# logs: %s %s (loop stack %u bytes spare)\n", n.c_str(), ok ? "sent" : "stopped early",
                  (unsigned)uxTaskGetStackHighWaterMark(nullptr));
}

void LogServer::begin(const String &key) {
    key_ = key;
    if (!routed) {
        web.on("/logs", HTTP_GET, handleList);
        web.on("/log", HTTP_GET, handleFile);
        web.onNotFound([]() { web.send(404, "text/plain", "not found\n"); });
        routed = true;
    }
    web.begin();
    running_ = true;
    Serial.println("# logs: serving SD logs on port 80");
}

void LogServer::stop() {
    if (!running_) return;
    web.stop();
    running_ = false;
    key_ = "";
}

void LogServer::handle() {
    if (running_) web.handleClient();
}
