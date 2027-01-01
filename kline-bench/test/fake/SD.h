#pragma once
#include "SPI.h"
#define FILE_WRITE "w"
extern std::map<std::string, std::string> card; extern bool cardIn; extern long cardRoom;
struct File { std::string n; bool open = false;
    operator bool() const { return open; }
    size_t println(const char *s) { if ((long)strlen(s) > cardRoom) return 0; cardRoom -= strlen(s); card[n] += std::string(s) + "\n"; return strlen(s) + 1; }
    void flush() {} void close() { open = false; } };
struct SDFS { bool begin(int, SPIClass &) { return cardIn; } bool exists(const char *p) { return card.count(p) > 0; }
    File open(const char *p, const char *) { File f; f.n = p; f.open = cardIn; if (cardIn) card[p]; return f; } };
extern SDFS SD;
