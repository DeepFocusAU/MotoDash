#include "kline.h"
#include "config.h"
#include "driver/uart.h"

static HardwareSerial &K = Serial1;

static void startUart() {
    // RX only at first: begin() would idle TX high, which on an inverted driver pulls the line low
    // for a moment and looks like a start bit to the ECU. TX joins once its inversion is set.
    K.begin(KLINE_BAUD, SERIAL_8N1, PIN_KLINE_RX, -1);
    uart_set_line_inverse(UART_NUM_1,
        (KLINE_TX_INVERT ? UART_SIGNAL_TXD_INV : 0) | (KLINE_RX_INVERT ? UART_SIGNAL_RXD_INV : 0));
    uart_set_pin(UART_NUM_1, PIN_KLINE_TX, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE);
}

void KLine::begin() {
    // Let go of the line straight away.
    pinMode(PIN_KLINE_TX, OUTPUT);
    digitalWrite(PIN_KLINE_TX, KLINE_TX_INVERT ? LOW : HIGH);
    st_ = KLineStats();
}

static uint8_t sum(const uint8_t *b, int n) { uint8_t s = 0; for (int i = 0; i < n; i++) s += b[i]; return s; }

bool KLine::send(const uint8_t *msg, int len) {
    while (K.available()) K.read();          // drop anything stale
    K.write(msg, len);
    K.flush();                               // wait until sent; the echo is skipped in reply()
    if (dump_) { Serial.print("K> "); for (int i = 0; i < len; i++) Serial.printf("%02X ", msg[i]); Serial.println(); }
    return true;
}

int KLine::reply(uint8_t *buf, int max) {
    const uint32_t t0 = millis();
    int n = 0, want = 2;
    while (millis() - t0 < KLINE_REPLY_MS) {
        if (!K.available()) { delay(1); continue; }
        const uint8_t b = K.read();
        if (n == 0 && b != 0x02) continue;   // echo of our own request, or noise
        if (n < max) buf[n] = b;
        n++;
        if (n == 2) want = b;                // LEN = whole message length
        if (n >= 2 && n >= want) break;
    }
    if (dump_ && n) { Serial.print("K< "); for (int i = 0; i < n && i < max; i++) Serial.printf("%02X ", buf[i]); Serial.println(); }
    if (n < 2 || n < want || want > max || want < 4) { st_.timeouts++; return -1; }
    if (sum(buf, want) != 0) { st_.badSum++; return -1; }
    return want;
}

bool KLine::wake() {
    st_.awake = false;
    st_.inits++;
    K.end();
    // Drive the line by hand: low, then high.
    pinMode(PIN_KLINE_TX, OUTPUT);
    digitalWrite(PIN_KLINE_TX, KLINE_TX_INVERT ? HIGH : LOW);   // K-Line low
    delay(KLINE_WAKE_LOW_MS);
    digitalWrite(PIN_KLINE_TX, KLINE_TX_INVERT ? LOW : HIGH);   // K-Line high
    delay(KLINE_WAKE_HIGH_MS);
    startUart();
    static const uint8_t wakeMsg[2][4] = {{0xFE, 0x04, 0xFF, 0xFF}, {0xFE, 0x04, 0x72, 0x8C}};
    static const uint8_t initMsg[] = {0x72, 0x05, 0x00, 0xF0, 0x99};
    send(wakeMsg[altWake_ ? 1 : 0], 4);
    delay(200);
    send(initMsg, sizeof(initMsg));
    uint8_t r[8];
    const int n = reply(r, sizeof(r));
    st_.awake = (n == 4 && r[2] == 0x00);    // 02 04 00 FA
    if (!st_.awake) altWake_ = !altWake_;
    return st_.awake;
}

int KLine::request(uint8_t t, uint8_t *data, int max) {
    uint8_t req[5] = {0x72, 0x05, 0x71, t, 0};
    req[4] = (uint8_t)(0x100 - sum(req, 4));
    send(req, 5);
    uint8_t r[64];
    const int n = reply(r, sizeof(r));
    if (n < 5 || r[2] != 0x71 || r[3] != t) return -1;
    const int len = min(n - 5, max);
    memcpy(data, &r[4], len);
    return len;
}

int KLine::readOnce(uint8_t table, uint8_t *data, int max) {
    return st_.awake ? request(table, data, max) : -1;
}

int KLine::readTable(uint8_t *data, int max) {
    if (!st_.awake && !wake()) return -1;
    // Try the main table; if it never answers, use the other one.
    const uint8_t first = st_.table ? st_.table : KLINE_TABLE;
    for (int attempt = 0; attempt < 2; attempt++) {
        const uint8_t t = attempt == 0 ? first : (first == KLINE_TABLE ? KLINE_TABLE_ALT : KLINE_TABLE);
        const int len = request(t, data, max);
        if (len >= 0) {
            st_.table = t;
            st_.replies++;
            fails_ = 0;
            return len;
        }
        if (st_.table) break;                // a known-good table failed once: just retry later
    }
    if (++fails_ >= 5) { st_.awake = false; fails_ = 0; }   // re-wake after a run of misses
    return -1;
}
