#include "ble_link.h"
#include "config.h"
#include <NimBLEDevice.h>
#include <esp_coexist.h>

// Text values always go in as bytes + length. NimBLE's template setValue() sends a char pointer's
// own 4 address bytes ("( ??" on the phone), and a string literal with its trailing NUL.
static void setText(NimBLECharacteristic *ch, const char *text) {
    if (ch) ch->setValue((const uint8_t *)text, strlen(text));
}

static NimBLEServer         *server  = nullptr;
static NimBLECharacteristic *frameCh = nullptr;
static NimBLECharacteristic *tapsCh  = nullptr;
static NimBLECharacteristic *modeCh  = nullptr;
static NimBLECharacteristic *otaCh   = nullptr;
static NimBLECharacteristic *diagCmdCh = nullptr;
static NimBLECharacteristic *diagEvtCh = nullptr;
static QueueHandle_t diagQueue = nullptr;   // char* lines, BLE task -> loop()
static std::string   diagRx;                // partial line, BLE task only
static volatile bool simWanted = false;
static volatile uint16_t connHandle = 0xFFFF;
static volatile bool quiet = false;     // update mode: slow link, Wi-Fi gets the radio

// Written by the BLE task, taken by loop(). The lock keeps the strings whole.
static portMUX_TYPE otaLock = portMUX_INITIALIZER_UNLOCKED;
static bool        otaPending = false;
static uint8_t     otaCmd = 0;
static std::string otaSsid, otaPass;

namespace {
class ServerCallbacks : public NimBLEServerCallbacks {
    void onConnect(NimBLEServer *s, ble_gap_conn_desc *desc) override {
        if (connHandle == 0xFFFF) connHandle = desc->conn_handle;   // first phone: the dash
        // Short connection interval (7.5-15 ms units of 1.25 ms) so 25 frames/s fit easily.
        // In update mode, slow (100-200 ms): the radio is shared and Wi-Fi needs the airtime.
        if (quiet) s->updateConnParams(desc->conn_handle, 80, 160, 0, 600);
        else       s->updateConnParams(desc->conn_handle, 6, 12, 0, 400);
        Serial.printf("# BLE: phone connected (%u)\n", (unsigned)s->getConnectedCount());
        // Keep advertising so a second phone (MotoScan) can connect alongside the dash.
        if (s->getConnectedCount() < CONFIG_BT_NIMBLE_MAX_CONNECTIONS) NimBLEDevice::startAdvertising();
    }
    void onDisconnect(NimBLEServer *, ble_gap_conn_desc *desc) override {
        // NimBLE restarts advertising by itself after a disconnect.
        Serial.println("# BLE: phone disconnected");
        if (desc->conn_handle == connHandle) connHandle = 0xFFFF;
        diagRx.clear();
        // Never left on made-up data without the phone that asked for it.
        simWanted = false;
        if (modeCh) { const uint8_t v = 0; modeCh->setValue(&v, 1); }
    }
};

class ModeCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic *ch) override {
        const std::string v = ch->getValue();
        simWanted = !v.empty() && v[0] == 1;
    }
};

// [1][ssid len][ssid][pass len][pass] = start, [0] = stop. Anything malformed is ignored.
class OtaCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic *ch) override {
        const std::string v = ch->getValue();
        // never leave the written bytes (the Wi-Fi password) readable, whatever they were
        setText(ch, "received");
        Serial.printf("# update: message from phone, %u bytes\n", (unsigned)v.size());
        bool ok = !v.empty();
        std::string ssid, pass;
        if (ok && v[0] == 1) {
            const size_t sl = v.size() >= 2 ? (uint8_t)v[1] : 0;
            ok = sl >= 1 && sl <= 32 && v.size() >= 3 + sl;
            const size_t pl = ok ? (uint8_t)v[2 + sl] : 0;
            ok = ok && pl <= 63 && v.size() == 3 + sl + pl;
            if (ok) {
                ssid = v.substr(2, sl);
                pass = v.substr(3 + sl, pl);
            }
        } else if (ok && v[0] != 0) {
            ok = false;
        }
        if (!ok) {
            setText(ch, "failed: bad update message");
            ch->notify();
            return;
        }
        portENTER_CRITICAL(&otaLock);
        otaCmd = (uint8_t)v[0];
        otaSsid.swap(ssid);
        otaPass.swap(pass);
        otaPending = true;
        portEXIT_CRITICAL(&otaLock);
    }
};
}

namespace {
// MotoScan commands: newline-terminated JSON, possibly split across writes.
class DiagCallbacks : public NimBLECharacteristicCallbacks {
    void onWrite(NimBLECharacteristic *ch) override {
        const std::string v = ch->getValue();
        diagRx += v;
        size_t p;
        while ((p = diagRx.find('\n')) != std::string::npos) {
            if (p > 0 && p < 512 && diagQueue) {
                char *line = strdup(diagRx.substr(0, p).c_str());
                if (line && xQueueSend(diagQueue, &line, 0) != pdTRUE) free(line);
            }
            diagRx.erase(0, p + 1);
        }
        if (diagRx.size() > 1024) diagRx.clear();
    }
};
}

bool BleLink::takeOtaCommand(uint8_t &cmd, String &ssid, String &pass) {
    std::string s, p;
    portENTER_CRITICAL(&otaLock);
    const bool had = otaPending;
    otaPending = false;
    cmd = otaCmd;
    s.swap(otaSsid);
    p.swap(otaPass);
    portEXIT_CRITICAL(&otaLock);
    if (!had) return false;
    ssid = s.c_str();
    pass = p.c_str();
    return true;
}

void BleLink::setOtaStatus(const String &status) {
    if (!otaCh) return;
    setText(otaCh, status.c_str());
    if (connected()) otaCh->notify();
}

void BleLink::begin() {
    NimBLEDevice::init(BLE_DEVICE_NAME);
    NimBLEDevice::setPower(ESP_PWR_LVL_P9);
    NimBLEDevice::setMTU(247);

    server = NimBLEDevice::createServer();
    server->setCallbacks(new ServerCallbacks());

    NimBLEService *svc = server->createService(BLE_SERVICE_UUID);
    frameCh = svc->createCharacteristic(BLE_FRAME_UUID, NIMBLE_PROPERTY::NOTIFY);
    tapsCh  = svc->createCharacteristic(BLE_TAPS_UUID, NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY);
    const uint8_t none[2] = {0, 0};
    tapsCh->setValue(none, sizeof(none));
    modeCh = svc->createCharacteristic(BLE_MODE_UUID,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
    const uint8_t live = 0;
    modeCh->setValue(&live, 1);
    modeCh->setCallbacks(new ModeCallbacks());
    // Plain write, no pairing: the dash runs in kiosk mode, where Android can't show the pairing
    // prompt. The Wi-Fi details cross BLE unencrypted for that one write; uploads still need OTA_PASSWORD.
    otaCh = svc->createCharacteristic(BLE_OTA_UUID,
        NIMBLE_PROPERTY::READ | NIMBLE_PROPERTY::NOTIFY | NIMBLE_PROPERTY::WRITE);
    setText(otaCh, "off, fw " FW_VERSION);
    otaCh->setCallbacks(new OtaCallbacks());
    diagQueue = xQueueCreate(8, sizeof(char *));
    diagCmdCh = svc->createCharacteristic(BLE_DIAG_CMD_UUID, NIMBLE_PROPERTY::WRITE | NIMBLE_PROPERTY::WRITE_NR);
    diagCmdCh->setCallbacks(new DiagCallbacks());
    diagEvtCh = svc->createCharacteristic(BLE_DIAG_EVT_UUID, NIMBLE_PROPERTY::NOTIFY);
    svc->start();

    NimBLEAdvertising *adv = NimBLEDevice::getAdvertising();
    adv->addServiceUUID(BLE_SERVICE_UUID);
    adv->setScanResponse(true);
    adv->start();
    Serial.printf("# BLE: advertising as \"%s\"\n", BLE_DEVICE_NAME);
}

bool BleLink::connected() const {
    return server && server->getConnectedCount() > 0;
}

bool BleLink::simRequested() const {
    return simWanted && connected();
}

void BleLink::setQuiet(bool on) {
    if (on == quiet) return;
    quiet = on;
    // The ESP32 has one 2.4 GHz radio for Bluetooth and Wi-Fi. With the fast telemetry link
    // Bluetooth wins nearly every slot and Wi-Fi can't even finish joining a network.
    esp_coex_preference_set(on ? ESP_COEX_PREFER_WIFI : ESP_COEX_PREFER_BALANCE);
    if (server && connHandle != 0xFFFF) {
        if (on) server->updateConnParams(connHandle, 80, 160, 0, 600);
        else    server->updateConnParams(connHandle, 6, 12, 0, 400);
    }
    Serial.printf("# BLE: %s\n", on ? "slow link, frames paused (update mode)" : "fast link, frames on");
}

void BleLink::sendFrame(const uint8_t *frame, size_t len) {
    if (!connected() || quiet) return;
    frameCh->setValue(frame, len);
    frameCh->notify();
    framesSent_++;
}

void BleLink::sendTaps(uint8_t taps) {
    if (!tapsCh) return;
    const uint8_t v[2] = {++tapSeq_, taps};
    tapsCh->setValue(v, sizeof(v));
    if (connected()) tapsCh->notify();
}

bool BleLink::takeDiagCommand(String &line) {
    char *s = nullptr;
    if (!diagQueue || xQueueReceive(diagQueue, &s, 0) != pdTRUE) return false;
    line = s;
    free(s);
    return true;
}

bool BleLink::diagListening() const {
    return diagEvtCh && connected() && diagEvtCh->getSubscribedCount() > 0;
}

void BleLink::sendDiag(const String &text) {
    if (!diagListening()) return;
    for (size_t i = 0; i < text.length(); i += DIAG_BLE_CHUNK) {
        const size_t n = min((size_t)DIAG_BLE_CHUNK, text.length() - i);
        diagEvtCh->setValue((const uint8_t *)text.c_str() + i, n);
        diagEvtCh->notify();
        delay(4);                       // let the stack drain between chunks
    }
}
