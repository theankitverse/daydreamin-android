package com.daydreamin.app.platform

/** What this device is called, for telling your devices apart. [mark] stays the same for as long as it's this device (a backup restored on another one isn't). */
data class ThisDevice(val name: String, val phone: Boolean, val mark: String)

/** Reads it from the system; not on the main thread. */
expect fun thisDevice(): ThisDevice
