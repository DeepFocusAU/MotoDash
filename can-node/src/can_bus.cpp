#include "can_bus.h"
#include "config.h"
#include "driver/gpio.h"
#include "driver/twai.h"

// The bike's ABS and ECU share this bus, so in normal operation this node must never drive it.
// There are two independent layers, and either one alone keeps the node silent:
//
//  1. TWAI_MODE_LISTEN_ONLY: the controller never transmits or sends an ACK.
//  2. The controller's TX signal is routed to a spare pin, and the transceiver's
//     D pin is held HIGH (recessive) as a plain GPIO.
//
// MotoScan diagnostic mode (engine off, asked for by the phone) is the one exception: see enterDiag().
//
// The SN65HVD231 has no hardware listen mode. Driving Rs/SE high puts it to sleep
// with the receiver off, so SE stays LOW.

void CanBus::holdTransceiverSilent() {
    // Detach any peripheral signal (the TWAI TX after diagnostic mode) before driving it as a GPIO.
    gpio_reset_pin((gpio_num_t)PIN_CAN_TX);
    pinMode(PIN_CAN_TX, OUTPUT);
    digitalWrite(PIN_CAN_TX, HIGH);
    pinMode(PIN_CAN_SE, OUTPUT);
    digitalWrite(PIN_CAN_SE, LOW);
}

bool CanBus::install(bool transmit) {
    twai_general_config_t g = TWAI_GENERAL_CONFIG_DEFAULT(
        (gpio_num_t)(transmit ? PIN_CAN_TX : PIN_TWAI_TX_PARKED), (gpio_num_t)PIN_CAN_RX,
        transmit ? TWAI_MODE_NORMAL : TWAI_MODE_LISTEN_ONLY);
    g.rx_queue_len = 64;                // the bus runs at ~1100 frames/s; this covers a stall of ~50 ms
    g.tx_queue_len = transmit ? 4 : 0;  // transmit only exists in diagnostic mode
    const twai_timing_config_t t = TWAI_TIMING_CONFIG_500KBITS();
    const twai_filter_config_t f = TWAI_FILTER_CONFIG_ACCEPT_ALL();  // the raw log needs every ID

    if (twai_driver_install(&g, &t, &f) != ESP_OK) return false;
    installed_ = true;
    stats_.running = (twai_start() == ESP_OK);
    return stats_.running;
}

void CanBus::uninstall() {
    if (!installed_) return;
    twai_stop();
    twai_driver_uninstall();
    installed_ = false;
    stats_.running = false;
}

bool CanBus::begin() {
    return install(false);
}

bool CanBus::enterDiag() {
    if (diag_) return true;
    uninstall();
    if (install(true)) {
        diag_ = true;
        return true;
    }
    // Couldn't start in normal mode: go straight back to read-only.
    uninstall();
    holdTransceiverSilent();
    install(false);
    return false;
}

void CanBus::exitDiag() {
    if (!diag_) return;
    uninstall();
    diag_ = false;
    holdTransceiverSilent();            // both read-only layers back before listening again
    install(false);
}

bool CanBus::send(uint32_t id, const uint8_t *data, uint8_t len) {
    if (!diag_ || !stats_.running || len > 8) return false;
    twai_message_t m = {};
    m.identifier = id;
    m.extd = 0;
    m.data_length_code = len;
    memcpy(m.data, data, len);
    return twai_transmit(&m, pdMS_TO_TICKS(50)) == ESP_OK;
}

void CanBus::flush() {
    if (installed_) twai_clear_receive_queue();
}

static bool takeFrame(const twai_message_t &m, CanFrame &out) {
    if (m.extd || m.rtr) return false;  // the bike uses standard data frames
    out.id  = m.identifier;
    out.dlc = m.data_length_code > 8 ? 8 : m.data_length_code;
    memcpy(out.data, m.data, out.dlc);
    return true;
}

bool CanBus::read(CanFrame &out) {
    if (!stats_.running) return false;

    twai_message_t m;
    while (twai_receive(&m, 0) == ESP_OK) {
        if (!takeFrame(m, out)) continue;
        stats_.frames++;
        return true;
    }
    return false;
}

bool CanBus::readWait(CanFrame &out, uint32_t timeoutMs) {
    if (!stats_.running) {
        delay(timeoutMs);
        return false;
    }
    const uint32_t start = millis();
    twai_message_t m;
    while (true) {
        const uint32_t el = millis() - start;
        if (el >= timeoutMs) return false;
        if (twai_receive(&m, pdMS_TO_TICKS(timeoutMs - el)) != ESP_OK) return false;
        if (!takeFrame(m, out)) continue;
        stats_.frames++;
        return true;
    }
}

void CanBus::service() {
    if (!installed_) {
        install(diag_);
        return;
    }

    twai_status_info_t s;
    if (twai_get_status_info(&s) != ESP_OK) return;

    stats_.missed   = s.rx_missed_count;
    stats_.overruns = s.rx_overrun_count;
    stats_.rxErrors = s.bus_error_count;

    if (s.state == TWAI_STATE_BUS_OFF) {
        twai_initiate_recovery();
        stats_.running = false;
    } else if (s.state == TWAI_STATE_STOPPED) {
        stats_.running = (twai_start() == ESP_OK);
    } else if (s.state == TWAI_STATE_RUNNING) {
        stats_.running = true;
    }
}
