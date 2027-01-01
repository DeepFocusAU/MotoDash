// DashConfig.kt - dash settings, the same values as the ESP32 dash's include/config.h.
package com.husky701.dash

import java.util.UUID

object DashConfig {
    /** Swipe down on the strip hides it this long, e.g. to reach Google Maps' End navigation. */
    const val STRIP_HIDE_MS = 15_000L

    // ---- BLE link: must match BLE_* in the CAN node's include/config.h ----
    val BLE_SERVICE: UUID = UUID.fromString("7a1e0001-4b8f-4c1e-9a70-701d45a00001")
    val BLE_FRAME: UUID = UUID.fromString("7a1e0002-4b8f-4c1e-9a70-701d45a00001")
    val BLE_TAPS: UUID = UUID.fromString("7a1e0003-4b8f-4c1e-9a70-701d45a00001")

    val BLE_MODE: UUID = UUID.fromString("7a1e0004-4b8f-4c1e-9a70-701d45a00001")      // write 1 = node SIM, 0 = LIVE
    val BLE_OTA: UUID = UUID.fromString("7a1e0005-4b8f-4c1e-9a70-701d45a00001")       // node update mode, see NodeOta
    val BLE_DIAG_CMD: UUID = UUID.fromString("7a1e0006-4b8f-4c1e-9a70-701d45a00001")  // MotoScan commands (node 2.0+)
    val BLE_DIAG_EVT: UUID = UUID.fromString("7a1e0007-4b8f-4c1e-9a70-701d45a00001")  // MotoScan replies (notify)
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val LINK_TIMEOUT_MS = 500L        // no valid frame this long -> NO LINK
    const val BLE_SEQ_STEP = 2              // = BLE_FRAME_DIV: the node sends every 2nd frame over BLE

    // ---- taps (on-screen taps use the same timing as the piezo switch) ----
    const val TAP_QUIET_MS = 40L
    const val TAP_GAP_MS = 450L
    const val TAP_MAX = 4

    // ---- tacho ----
    val RPM_MAX get() = Bike.current.rpmMax   // per bike, see Bike.kt (701: 9000)
    val RPM_CRUISE_LOW get() = Bike.current.rpmCruiseLow   // per bike, see Bike.kt (701: 3500)
    // From the 2023 701 Enduro owner's manual (7.16 Tachometer) and spec sheet:
    // peak torque 6500 rpm, peak power and the recommended shift speed 8000 rpm,
    // and the bike's own shift warning drops to 6500 rpm while the coolant is under 35 °C.
    val RPM_AMBER get() = Bike.current.rpmAmber   // per bike, see Bike.kt (701: 5000)
    val SHIFT_RPM get() = Bike.current.shiftRpm   // per bike, see Bike.kt (701: 8000)
    val SHIFT_RPM_COLD get() = Bike.current.shiftRpmCold   // per bike, see Bike.kt (701: 6500)
    const val SHIFT_COLD_BELOW_C = 35f // ...coolant below this
    val LUG_RPM get() = Bike.current.lugRpm   // per bike, see Bike.kt (701: 3000)
    const val LUG_THROTTLE_PCT = 60
    const val LUG_MIN_GEAR = 2
    const val LUG_HOLD_MS = 400L
    const val TACHO_RISE_MS = 40f
    const val TACHO_FALL_MS = 90f
    const val TACHO_PEAK_HOLD_MS = 1500L
    /** Split screen: coolant and battery take turns above the clock, this long each. */
    const val VALUE_CYCLE_MS = 15000L
    /** Split screen: share of the screen height the tacho strip takes (map app above). */
    const val SPLIT_STRIP_FRACTION = 0.20f

    // ---- coolant ----
    // Rides of 27 Nov 2026 (49 min, stop-start and 70-80 km/h): the fan holds
    // the coolant at 104-107 °C and always pulls it back, peaking at 107.2 °C
    // and never reaching 108 °C, even idling for 3 min.
    // Scale: amber is the warm and fan-cycling range up to the fan's ceiling,
    // which sits at 2/3 of the bar. Red is the last third: from just past the
    // fan's ceiling, where the fan is no longer keeping up.
    // No alarm in the amber range. The ENGINE HOT alarm needs the engine
    // running and the temperature held in the red for COOLANT_ALARM_HOLD_MS,
    // so brief spikes and heat soak after the engine stops are ignored.
    const val COOLANT_COLD_C = 60f
    const val FAN_ON_C = 105f          // fan icon on at/above this...
    const val FAN_OFF_C = 100f         // ...off again below this
    const val COOLANT_FAN_MAX_C = 107f // highest temp the fan holds the engine at (end of amber)
    const val COOLANT_RED_C = 108f     // just past it: red, the fan isn't coping
    const val COOLANT_ALARM_HOLD_MS = 10_000L   // red + ENGINE HOT banner once held this long
    const val COOLANT_SCALE_MIN_C = 40f
    const val COOLANT_RED_FRACTION = 2f / 3f    // red starts here on the bar
    /** Top of the bar, worked out so COOLANT_RED_C lands at COOLANT_RED_FRACTION (142 °C). */
    const val COOLANT_SCALE_MAX_C =
        COOLANT_SCALE_MIN_C + (COOLANT_RED_C - COOLANT_SCALE_MIN_C) / COOLANT_RED_FRACTION
    /** true = fan icon follows Telem.FLAG_FAN from the CAN node; false = inferred from coolant. */
    const val FAN_FROM_CAN = false

    // ---- battery ----
    const val VBAT_LOW_WARN = 12.0f
    const val VBAT_HIGH_WARN = 15.0f
    const val VBAT_FLAT_WARN = 11.8f
    const val VBAT_START_GRACE_MS = 5000L

    // ---- road speed ----
    // Calibrated against phone GPS on the 27 Nov 2026 rides: 13,452 samples
    // above 20 km/h, median 0.0061 km/h per front count (IQR 0.0059-0.0062).
    // The old 0.0587 (KTMComputer's 690 figure) read ~9.6x high.
    val WHEEL_KMH_PER_COUNT get() = Bike.current.wheelKmhPerCount   // per bike, see Bike.kt (701: 0.0061f)
    const val SPEED_FROM_FRONT = true
    const val GPS_SPEED_MIN_KMH = 2.0f

    // ---- screen ----
    val BRIGHTNESS_LEVELS = floatArrayOf(0.15f, 0.5f, 1.0f)   // cycled with 3 taps
    const val BRIGHTNESS_DEFAULT = 2
    /** L/Power comes on by itself below this phone battery %, and goes off again at or above the second. */
    const val LOW_POWER_AUTO_PCT = 25
    const val LOW_POWER_AUTO_OFF_PCT = 30
    /** L/Power: the dash redraws at most this often (normal: every screen frame, 60-120 a second). */
    const val LOW_POWER_FRAME_MS = 50L
    const val ALARM_FLASH_MS = 250L
    /** Shift-up / shift-down light: on and off this long each (5 flashes a second). */
    const val SHIFT_FLASH_MS = 100L

    // ---- phone GPS ----
    const val GPS_FIX_MAX_AGE_MS = 3000L    // no new location this long -> no fix

    // ---- fuel estimate (no fuel sensor), same model as the ESP32 dash ----
    val FUEL_TANK_L get() = Bike.current.fuelTankL   // per bike, see Bike.kt (701: 13.0f)
    val FUEL_DEFAULT_L100 get() = Bike.current.fuelDefaultL100   // per bike, see Bike.kt (701: 4.21f)
    const val FUEL_HIST_MIN_KM = 30f
    const val FUEL_HIST_RATE = 0.3f
    const val FUEL_RANGE_BLEND_KM = 50f
    val FUEL_CUT_RPM get() = Bike.current.fuelCutRpm   // per bike, see Bike.kt (701: 2200)
    const val FUEL_CUT_THROTTLE = 3
    const val FUEL_CUT_MIN_KMH = 5f
    const val FUEL_IDLE_LOAD = 0.10f
    const val FUEL_K_DEFAULT = 0.00066f
    const val FUEL_LEARN_RATE = 0.5f
    const val FUEL_LEARN_MIN_L = 3f
    const val FUEL_AVG_MIN_KM = 5f
    /** Range warnings, as a share of the full-tank range (the same as the share of the tank left):
     *  steady red below 10 %, flashing red below 5 %, amber below 60 km. */
    const val FUEL_RED_FRACTION = 0.10f
    const val FUEL_FLASH_FRACTION = 0.05f
    const val FUEL_LOW_AMBER_KM = 60f
    const val FUEL_SAVE_EVERY_MS = 30_000L
    const val FUEL_EDIT_STEP_L = 0.5f
    const val FUEL_EDIT_TIMEOUT_MS = 30_000L

    // ---- trip ----
    const val TRIP_MOVING_KMH = 3f
    const val TRIP_SAVE_EVERY_MS = 30_000L

    // ---- tyre pressures (BLE valve caps) ----
    const val TPMS_ENABLE = true
    const val TPMS_PSI = true               // false = bar
    const val TPMS_FRONT_LOW_BAR = 1.6f
    const val TPMS_REAR_LOW_BAR = 1.6f
    const val TPMS_STALE_S = 900L
    const val TPMS_SENSOR_BATT_LOW_V = 2.7f
    const val TPMS_PAIR_TIMEOUT_MS = 60_000L

    // ---- battery health ----
    const val BATT_CRANK_WEAK_V = 9.6f
    const val BATT_CRANK_BAD_V = 9.0f
    const val BATT_REST_WEAK_V = 12.2f

    // ---- warnings ----
    const val KEYON_WARN_S = 180L
    /** Key-on warning: the beep pattern plays when it shows, and again this often while it stays up. */
    const val KEYON_BEEP_REPEAT_MS = 30_000L
    // The pattern: KEYON_BEEP_COUNT beeps of KEYON_BEEP_ON_MS with KEYON_BEEP_OFF_MS gaps
    // (6 x 300/150 ms = 2.7 s). The tone is ~2.8 kHz, where a phone speaker is loudest,
    // driven close to a square wave at full scale on the alarm stream at full volume.
    const val KEYON_BEEP_COUNT = 6
    const val KEYON_BEEP_ON_MS = 300
    const val KEYON_BEEP_OFF_MS = 150
    const val KEYON_BEEP_HZ = 2800.0
    const val ALERT_SNOOZE_MS = 300_000L

    // ---- night dimming, from the phone clock ----
    const val NIGHT_DIM = true
    const val NIGHT_START_MIN = 19 * 60
    const val NIGHT_END_MIN = 6 * 60 + 30
    const val NIGHT_LEVEL = 0.16f

    // ---- appliance power ----
    // Bike power off (charger unplugged) this long -> screen off. Back on when power returns.
    const val POWER_OFF_SCREEN_DELAY_MS = 120_000L
    /** The CAN node counts as on (ignition on) while its frames arrive at least this often. */
    const val NODE_LINK_GAP_MS = 5_000L

    // ---- simulator ----
    const val SIM_FRAME_MS = 20L
    const val SIM_LOOP_MS = 70_000L
    const val SIM_FAULT_CRC_EVERY = 250
    const val SIM_FAULT_DROP_EVERY = 400
}
