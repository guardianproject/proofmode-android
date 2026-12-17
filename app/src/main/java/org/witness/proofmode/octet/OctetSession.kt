package org.witness.proofmode.octet

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.preference.PreferenceManager
import com.octetproof.sdk.api.Octet
import com.octetproof.sdk.api.OctetSdk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.witness.proofmode.LocationCapturePolicy
import org.witness.proofmode.ProofMode
import org.witness.proofmode.camera.CameraActivity
import timber.log.Timber
import java.util.Collections
import java.util.IdentityHashMap

/**
 * A resource that is open only while someone holds it, plus [lingerMs] so that brief gaps
 * (a permission prompt, the camera closing just before its last shot is notarized) don't
 * close and reopen it.
 */
internal class SharedSession<T : Any>(
    private val scope: CoroutineScope,
    private val lingerMs: Long,
    private val open: suspend () -> T,
    private val close: (T) -> Unit,
) {
    // Serializes open and close; also guards value.
    private val mutex = Mutex()
    private var value: T? = null

    // Guarded by itself, as is idleJob.
    private val holders: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    private var idleJob: Job? = null

    /** Open in the background and keep open until [release] is called with the same holder. */
    fun hold(holder: Any) {
        addHolder(holder)
        scope.launch { openIfHeld() }
    }

    fun release(holder: Any) {
        synchronized(holders) {
            if (!holders.remove(holder) || holders.isNotEmpty()) return
            idleJob = scope.launch {
                delay(lingerMs)
                closeIfIdle()
            }
        }
    }

    /** Run [block] with the resource, opening it if necessary; null if it could not be opened. */
    suspend fun <R> use(block: suspend (T?) -> R): R {
        val holder = Any()
        addHolder(holder)
        try {
            return block(openIfHeld())
        } finally {
            release(holder)
        }
    }

    private fun addHolder(holder: Any) {
        synchronized(holders) {
            holders.add(holder)
            idleJob?.cancel()
            idleJob = null
        }
    }

    private fun isHeld() = synchronized(holders) { holders.isNotEmpty() }

    private suspend fun openIfHeld(): T? = mutex.withLock {
        if (value == null && isHeld()) {
            value = try {
                open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Session failed to open")
                null
            }
        }
        value
    }

    private suspend fun closeIfIdle() = mutex.withLock {
        if (isHeld()) return@withLock
        val v = value ?: return@withLock
        value = null
        try {
            close(v)
        } catch (e: Exception) {
            Timber.e(e, "Session failed to close")
        }
    }
}

/**
 * Runs the Octet SDK only while the camera is in front or a notarization needs it. The SDK
 * does its own location work, so leaving it started would drain the battery.
 */
class OctetSession(context: Context, scope: CoroutineScope) : Application.ActivityLifecycleCallbacks {

    private val appContext = context.applicationContext

    private val session = SharedSession<OctetSdk>(
        scope = scope,
        lingerMs = LINGER_MS,
        open = {
            withContext(Dispatchers.IO) {
                Octet.start(appContext, config = OctetSupport.buildConfig())
            }.also { Timber.d("Octet started") }
        },
        close = {
            it.close()
            Timber.d("Octet stopped")
        },
    )

    /** Run [block] with the started SDK, or null if it could not be started. */
    suspend fun <R> use(block: suspend (OctetSdk?) -> R): R = session.use(block)

    /** Whether captures will be notarized by Octet, which needs a location in the proof to check. */
    private fun isWanted(): Boolean {
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        return prefs.getBoolean(ProofMode.PREF_OPTION_NOTARY, ProofMode.PREF_OPTION_NOTARY_DEFAULT) &&
            isProviderEnabled(appContext) &&
            LocationCapturePolicy.shouldEmbedLocation(appContext)
    }

    // Started with the camera so it is ready by the first shot.
    override fun onActivityResumed(activity: Activity) {
        if (activity is CameraActivity && isWanted()) session.hold(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        if (activity is CameraActivity) session.release(activity)
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        private const val LINGER_MS = 15_000L

        /** The user's Octet toggle (separate from the global notarization one). */
        fun isProviderEnabled(context: Context): Boolean =
            PreferenceManager.getDefaultSharedPreferences(context).getBoolean(
                ProofMode.PREF_OPTION_NOTARY_OCTET,
                ProofMode.PREF_OPTION_NOTARY_OCTET_DEFAULT
            )
    }
}
