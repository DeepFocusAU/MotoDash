#pragma once
enum { UART_NUM_1 = 1, UART_NUM_2 = 2, UART_PIN_NO_CHANGE = -1, UART_SIGNAL_INV_DISABLE = 0, UART_SIGNAL_TXD_INV = 32, UART_SIGNAL_RXD_INV = 4 };
inline int uart_set_line_inverse(int, uint32_t m) { busLow(!(m & UART_SIGNAL_TXD_INV)); return 0; }   // idle HIGH on TX = line low
inline int uart_set_pin(int, int, int, int, int) { return 0; }
