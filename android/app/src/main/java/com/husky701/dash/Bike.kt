// Bike.kt - which motorcycle the dash is set up for (Diagnostics > BIKE).
package com.husky701.dash

/**
 * The bike MotoDash is set up for. Only the Husqvarna 701 so far: the tacho, shift, coolant, wheel
 * speed and fuel numbers in [DashConfig] are its values. Adding a bike means a new entry here, its
 * numbers, and a matching CAN node profile ([canProfile] = BIKE_PROFILE in can-node/include/config.h),
 * because each bike puts its signals on different CAN IDs.
 */
enum class Bike(val label: String, val shortLabel: String, val canProfile: String) {
    HUSQVARNA_701("Husqvarna 701", "HQV 701", "BIKE_HUSQVARNA_701");

    companion object {
        val DEFAULT = HUSQVARNA_701
        fun of(name: String?): Bike = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}
