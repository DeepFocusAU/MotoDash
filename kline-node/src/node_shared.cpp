// SD log, Wi-Fi updates, log download and piezo switch, shared with the 701 CAN node.
// They read their pins and limits from this node's include/config.h.
#include "config.h"
#if NODE_HAS_SD
#include <FS.h>
#include <SPI.h>
#include <SD.h>
#include "../../can-node/src/sdlog.cpp"
#endif
#if NODE_HAS_TAPS
#include "../../can-node/src/taps.cpp"
#endif
