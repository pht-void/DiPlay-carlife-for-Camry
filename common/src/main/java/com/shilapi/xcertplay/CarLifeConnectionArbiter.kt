package com.shilapi.xcertplay

internal class CarLifeConnectionArbiter {
    private var owner: CarLifeTransport? = null
    @Synchronized fun claim(transport: CarLifeTransport): Boolean {
        if (owner != null) return owner == transport
        owner = transport
        return true
    }
    @Synchronized fun canClaim(transport: CarLifeTransport): Boolean = owner == null || owner == transport
    @Synchronized fun release(transport: CarLifeTransport? = null) {
        if (transport == null || owner == transport) owner = null
    }
    @Synchronized fun current(): CarLifeTransport? = owner
}
