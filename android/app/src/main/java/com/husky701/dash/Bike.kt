// Bike.kt - which motorcycle the dash is set up for (Diagnostics > bike line).
package com.husky701.dash

/**
 * The bike MotoDash is set up for, and the numbers that differ between bikes ([DashConfig] reads
 * them from [current]). Each bike has its own node: the 701 a CAN node, the Honda a K-Line node.
 * Both send the same Bluetooth frame (same service UUID), so the dash finds either one; a node
 * leaves out what its bike can't tell it, and those values show as unknown ("-" or "?").
 * [fields] lists what that bike's node sends, so the dash can leave the rest out quietly.
 */
enum class Bike(
    val label: String,
    val shortLabel: String,
    /** The node firmware profile to match (BIKE_PROFILE in can-node/include/config.h for CAN nodes). */
    val nodeProfile: String,
    val rpmMax: Int,
    val rpmCruiseLow: Int,
    val rpmAmber: Int,
    val shiftRpm: Int,
    val shiftRpmCold: Int,
    val lugRpm: Int,
    val wheelKmhPerCount: Float,
    val fuelTankL: Float,
    val fuelDefaultL100: Float,
    val fuelCutRpm: Int,
    val fields: Set<Field>,
) {
    /** 2023 Husqvarna 701 Enduro, CAN node. Numbers from the owner's manual and the Nov 2026 rides. */
    HUSQVARNA_701(
        "Husqvarna 701", "HQV 701", "BIKE_HUSQVARNA_701",
        rpmMax = 9000, rpmCruiseLow = 3500, rpmAmber = 5000, shiftRpm = 8000, shiftRpmCold = 6500,
        lugRpm = 3000, wheelKmhPerCount = 0.0061f, fuelTankL = 13.0f, fuelDefaultL100 = 4.21f, fuelCutRpm = 2200,
        fields = Field.entries.toSet(),
    ),

    /**
     * Honda CRF450RL, K-Line node (Damien, 2026-12-14). It sends a different set of data from the 701:
     * assumed rpm, throttle, coolant, battery and speed; no gear, clutch, map switch, fan, kill or stand.
     * CHECK the numbers: redline, shift point and tank (7.6 L) are first guesses until confirmed.
     */
    HONDA_CRF450RL(
        "Honda CRF450RL", "CRF450RL", "BIKE_HONDA_CRF450RL_KLINE",
        // Honda publishes no redline or rev limit for the RL (no tacho). Dyno: peak power ~38 hp
        // at 7,400-7,500 rpm, peak torque at 6,400-6,500 rpm, power falls away above that.
        // Tank 7.6 L (Honda spec). Tune the tacho numbers from a K-Line log of the real limiter.
        rpmMax = 10000, rpmCruiseLow = 3500, rpmAmber = 7500, shiftRpm = 8500, shiftRpmCold = 6500,
        lugRpm = 3000, wheelKmhPerCount = 0.01f, fuelTankL = 7.6f, fuelDefaultL100 = 4.5f, fuelCutRpm = 2500,
        // HDS K-Line (AiM HDS_TAB10 list): rpm, TPS, coolant, intake air, MAP, battery, ECU speed
        // (sent as km/h x 100 in wheel_front), ignition angle, injection time. No gear, clutch,
        // fan, kill or side stand switch data.
        fields = setOf(Field.RPM, Field.THROTTLE, Field.COOLANT, Field.BATTERY, Field.WHEEL_SPEED),
    );

    /** What a bike's node can send. */
    enum class Field { RPM, THROTTLE, COOLANT, BATTERY, WHEEL_SPEED, GEAR, CLUTCH, MAP2, FAN, KILL, STAND }

    fun has(f: Field) = f in fields

    companion object {
        val DEFAULT = HUSQVARNA_701
        fun of(name: String?): Bike = entries.firstOrNull { it.name == name } ?: DEFAULT
        /** The bike in use; set from the saved setting at start-up and when it changes. */
        @Volatile var current: Bike = DEFAULT
    }
}
