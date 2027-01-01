// The phone's CAN LOGS download, shared with the 701 CAN node (runs only in update mode).
#include "config.h"
#if NODE_HAS_WIFI
#include <WebServer.h>
#include <SD.h>
#include "../../can-node/src/log_server.cpp"
#endif
