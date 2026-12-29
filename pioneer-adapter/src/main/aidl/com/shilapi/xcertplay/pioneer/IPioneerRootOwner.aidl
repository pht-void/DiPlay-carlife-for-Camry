package com.shilapi.xcertplay.pioneer;

import android.os.ParcelFileDescriptor;

// Application-private. The returned pipe carries one bounded result and closes on cancellation.
interface IPioneerRootOwner {
    ParcelFileDescriptor submit(String operation, String payload, long timeoutMs, long expiresAtMs);
}
