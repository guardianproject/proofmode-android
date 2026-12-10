package org.witness.proofmode.octet

import com.octetproof.sdk.api.OctetConfig
import org.witness.proofmode.BuildConfig

/** Values come from secrets.properties via BuildConfig (see app/build.gradle.kts). */
object OctetSupport {

    /**
     * Octet can start with a license key, or in debug builds with just a sandbox bypass token
     * (the license key is then empty).
     */
    val isConfigured: Boolean
        get() = true
      //  get() = BuildConfig.OCTET_LICENSE_KEY.isNotEmpty() ||
        //    (BuildConfig.DEBUG && BuildConfig.OCTET_SANDBOX_BYPASS_TOKEN.isNotEmpty())

    /**
     * Release builds start with no license key: the licence comes from app attestation. Debug
     * builds (debuggable, debug-signed, `.debug` package) can't pass attestation, so without a
     * sandbox bypass token every check comes back INDETERMINATE/TAMPERING. The SDK refuses the
     * token in store builds, so it is only ever passed in debug.
     */
    fun buildConfig(): OctetConfig {
        val bypass = BuildConfig.OCTET_SANDBOX_BYPASS_TOKEN.takeIf { BuildConfig.DEBUG && it.isNotEmpty() }
        return OctetConfig(licenseKey = BuildConfig.OCTET_LICENSE_KEY, sandboxBypassToken = bypass)
    }

    /** Debug builds without a bypass token in secrets.properties will get TAMPERING verdicts. */
    val isDebugWithoutBypassToken: Boolean
        get() = BuildConfig.DEBUG && BuildConfig.OCTET_SANDBOX_BYPASS_TOKEN.isEmpty()
}
