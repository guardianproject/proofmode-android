package org.witness.proofmode

import android.content.Context

/** Whether a proof made right now would carry a current location. */
enum class LocationFixStatus {
    /** Location isn't being added to proofs: sharing is off or permission is missing. */
    OFF,

    /** A recent fix is available. */
    READY,

    /** Updates are running but there is no recent fix yet. */
    WAITING,

    /** Location is wanted, but the device's location setting is off. */
    UNAVAILABLE;

    companion object {
        /** Only meaningful while updates are on; see [ProofMode.startLocationUpdates]. */
        @JvmStatic
        fun current(context: Context, maxAgeMs: Long): LocationFixStatus = when {
            !LocationCapturePolicy.shouldEmbedLocation(context) -> OFF
            ProofMode.hasLocationFixWithin(context, maxAgeMs) -> READY
            ProofMode.isAwaitingLocationFix(context, maxAgeMs) -> WAITING
            else -> UNAVAILABLE
        }
    }
}
