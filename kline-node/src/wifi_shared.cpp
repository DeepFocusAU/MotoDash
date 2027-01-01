// Wi-Fi updates and SD log download, shared with the 701 CAN node.
#include "config.h"
#if NODE_HAS_WIFI
#include <WiFi.h>
#include <ArduinoOTA.h>
#include "../../can-node/src/wifi_ota.cpp"
#endif
