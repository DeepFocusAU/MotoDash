// kline_uart.h - UART2 on the one-wire K-Line through a TIP120.
// TX HIGH turns the TIP120 on and pulls the line LOW, so only TX is inverted. RX is not.
#pragma once
#include <Arduino.h>
#include "driver/uart.h"
#include "honda_frame.h"

static HardwareSerial &K = Serial2;

inline void klineBegin(int rxPin, int txPin) {
    pinMode(txPin, OUTPUT);
    digitalWrite(txPin, LOW);                                   // TIP120 off
    K.begin(honda::BAUD, SERIAL_8N1, rxPin, -1);                // RX only for now
    uart_set_line_inverse(UART_NUM_2, UART_SIGNAL_TXD_INV);     // idle = TX LOW = TIP120 off ...
    uart_set_pin(UART_NUM_2, txPin, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE);   // ... before TX joins
}
// Holds the line low by un-inverting the idle level for a moment.
inline void klineLow(bool low) { uart_set_line_inverse(UART_NUM_2, low ? UART_SIGNAL_INV_DISABLE : UART_SIGNAL_TXD_INV); }
inline void klineFlushRx() { while (K.available()) K.read(); }
