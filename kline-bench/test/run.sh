#!/bin/sh
# All PC tests: no ESP32 needed. Needs g++.
cd "$(dirname "$0")/.." && T=$(mktemp -d) && F="-std=gnu++17 -Wall -Wno-format-truncation -Wno-unused-function -Itest/fake"
g++ -std=c++11 -Iinclude test/host_test.cpp -o $T/a && echo "== message rules" && $T/a &&
g++ $F -Iinclude test/logger_test.cpp -o $T/b && echo "== bench logger" && $T/b &&
g++ $F -Iinclude -DDATALOG=1 test/logger_test.cpp -o $T/c && echo "== first-ride data logger" && $T/c &&
g++ $F -I../kline-node/include -Iinclude test/node_test.cpp -o $T/d && echo "== sender (kline-node)" && $T/d
