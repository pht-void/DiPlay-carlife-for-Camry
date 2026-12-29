package com.shilapi.xcertplay.pioneer

/** Installed by the host in each projection process. Events contain only states and counters. */
object ProjectionEvents {
    @Volatile var record: (String, String) -> Unit = { _, _ -> }
}
