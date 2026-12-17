package org.witness.proofmode.service

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Parcelable
import android.preference.PreferenceManager
import android.provider.MediaStore
import android.text.TextUtils
import android.util.Log
import com.google.android.gms.common.util.IOUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bouncycastle.openpgp.PGPException
import org.contentauth.c2pa.C2PA
import org.json.JSONObject
import org.witness.proofmode.LocationCapturePolicy
import org.witness.proofmode.ProofMode
import org.witness.proofmode.ProofModeConstants
import org.witness.proofmode.c2pa.C2PAManager
import org.witness.proofmode.c2pa.PreferencesManager
import org.witness.proofmode.c2pa.SigningMode
import org.witness.proofmode.c2pa.ValidationState
import org.witness.proofmode.c2pa.proofsign.CaptureAuthority
import org.witness.proofmode.crypto.HashUtils
import org.witness.proofmode.crypto.pgp.PassphraseKeystore
import org.witness.proofmode.importing.ImportMediaValidator
import org.witness.proofmode.crypto.pgp.PgpUtils
import org.witness.proofmode.notarization.NotarizationListener
import org.witness.proofmode.notarization.NotarizationProvider
import org.witness.proofmode.storage.CompositeStorageProvider
import org.witness.proofmode.storage.DefaultStorageProvider
import org.witness.proofmode.storage.filebase.FilebaseConfig
import org.witness.proofmode.storage.filebase.FilebaseStorageProvider
import org.witness.proofmode.plugin.ProofWriteEvent
import org.witness.proofmode.plugin.ProofWriteHookRegistry
import org.witness.proofmode.storage.StorageListener
import org.witness.proofmode.storage.StorageProvider
import org.witness.proofmode.util.DeviceInfo
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MediaWatcher : BroadcastReceiver(), ProofModeV1Constants {
    private var mPrefs: SharedPreferences? = null
    private val mExec: ExecutorService = Executors.newFixedThreadPool(1)
    private var mContext: Context? = null
    private var mPassphrase: String? = null
    // Copy-on-write: providers can be registered asynchronously (e.g. Octet) while workers iterate.
    private val mProviders = java.util.concurrent.CopyOnWriteArrayList<NotarizationProvider>()

    var storageProvider: StorageProvider? = null
    private var mC2paManager: C2PAManager? = null

    private val outputDirectory: String by lazy {
        "${Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM)}/ProofMode/"
    }


    private fun init(context: Context?, storageProvider: StorageProvider?) {
        if (mPrefs == null) mPrefs = PreferenceManager.getDefaultSharedPreferences(context)

        mContext = context

        if (storageProvider != null) this.storageProvider = storageProvider
        else this.storageProvider = createCompositeStorageProvider(mContext!!)

        // PGP passphrase lives wrapped under an AndroidKeyStore KEK, never in
        // cleartext SharedPreferences. ProofModeApp.initPgpKey() is the migration
        // owner; here we just read whatever it has provisioned.
        mPassphrase = PassphraseKeystore.getOrCreatePassphrase(context!!)

        if (mC2paManager == null) mC2paManager =
            C2PAManager(mContext!!, PreferencesManager(mContext!!))
    }

    public fun resetC2PA () {
        mC2paManager = C2PAManager(mContext!!, PreferencesManager(mContext!!))
    }

    public fun refreshStorageProvider(storageProvider: StorageProvider?) {
        if (storageProvider != null) this.storageProvider = storageProvider
        else this.storageProvider = createCompositeStorageProvider(mContext!!)
    }

    private fun createCompositeStorageProvider(context: Context): StorageProvider {
        val primaryProvider = DefaultStorageProvider(context)
        return try {
            wrapDeferringFilebaseComposite(context, primaryProvider, filebaseConfig) ?: primaryProvider
        } catch (e: Exception) {
            Log.e("MediaWatcher", "Failed to initialize Filebase provider", e)
            primaryProvider
        }
    }

    private val filebaseConfig: FilebaseConfig
        get() = FilebaseConfig.fromPrefs(mPrefs!!)

    /*
   // TODO Involes writing
    */
    private fun writeMapToCSV(
        context: Context?,
        mediaHash: String?,
        identifier: String?,
        hmProof: HashMap<String?, String?>,
        writeHeaders: Boolean
    ) {
        val sb = StringBuffer()

        if (writeHeaders) {
            for (key in hmProof.keys) {
                sb.append(key).append(",")
            }

            sb.append("\n")
        }

        for (key in hmProof.keys) {
            var value = hmProof.get(key)
            value = value!!.replace(',', ' ') //remove commas from CSV file
            sb.append(value).append(",")
        }

        storageProvider!!.saveText(mediaHash, identifier, sb.toString(), null)
    }


    override fun onReceive(context: Context?, intent: Intent) {
        init(context, null)

        mExec.submit(Runnable {
            val doProof = mPrefs!!.getBoolean(ProofMode.PREFS_DOPROOF, true)
            if (doProof) {
                var tmpUriMedia = intent.getData()
                if (tmpUriMedia == null) tmpUriMedia =
                    intent.getParcelableExtra<Parcelable?>(Intent.EXTRA_STREAM) as Uri?

               var mimeType = mContext?.contentResolver?.getType(tmpUriMedia!!)

                if (tmpUriMedia != null) {
                    ingestMedia (tmpUriMedia, true, null, mimeType!!, null)
                }
            }
        })
    }

    fun addNotarizationProvider(provider: NotarizationProvider?) {
        mProviders.add(provider!!)
    }

    fun singleThreaded(): ExecutorService {
        return mExec
    }

    interface QueueMediaCallback {
        fun processUriDone(hash: String?)
    }

    @JvmOverloads
    fun ingestMedia (uriMediaSource: Uri, autogen: Boolean, createdAt: Date?, mimeType: String?, inputHash: String?, captureNonce: ByteArray? = null) {

        val im = IngestMedia()
        im.uriMediaSource = uriMediaSource
        im.autogen = autogen
        im.createdAt = createdAt
        im.mimeType = mimeType
        im.inputHash = inputHash
        im.captureNonce = captureNonce
        im.fromCamera = captureNonce != null

        // Remember camera captures on disk until they are signed, so a capture that
        // could not be processed (no network, process killed) can be retried later
        // from the Activities feed - see retryIngest().
        if (im.fromCamera && inputHash != null)
            savePendingCapture(im)

        Timber.d("Adding media to queue: $uriMediaSource")
        mediaQueue[uriMediaSource.toString()] = im

        CoroutineScope(Dispatchers.IO).launch {
            processMediaQueue()
        }
    }

    enum class RetryResult { STARTED, OFFLINE }

    /**
     * Re-submit a capture that is still waiting to be signed (shown as pending in the
     * Activities feed). Returns OFFLINE, leaving the item queued, if it needs the
     * remote signing server and that still cannot be reached.
     */
    suspend fun retryIngest(uriMedia: Uri): RetryResult = withContext(Dispatchers.IO) {
        val key = uriMedia.toString()

        // Already being signed: nothing to do, the feed will update when it finishes.
        if (inFlight.contains(key)) return@withContext RetryResult.STARTED

        val im = mediaQueue[key]
            ?: loadPendingCapture(uriMedia)
            // No capture record (item predates the queue). We trust the feed entry
            // enough to C2PA sign it, but refreshCaptureNonce() can't match it to a
            // capture-time digest, so it is signed as not created in ProofMode.
            ?: IngestMedia().apply {
                uriMediaSource = uriMedia
                autogen = true
                fromCamera = true
            }
        im.deferred = true
        mediaQueue[key] = im

        processMediaQueue()

        if (mediaQueue.containsKey(key)) RetryResult.OFFLINE else RetryResult.STARTED
    }

    private fun isRemoteSigningEnabled(): Boolean = mPrefs?.getBoolean(
        ProofMode.PREF_OPTION_REMOTE_SIGNING,
        ProofMode.PREF_OPTION_REMOTE_SIGNING_DEFAULT
    ) ?: true

    // True while remote signing is selected and the last check couldn't reach the
    // signing server; the Activities screen shows a warning banner from this.
    private val _signingServerUnreachable = MutableStateFlow(false)
    val signingServerUnreachable: StateFlow<Boolean> = _signingServerUnreachable.asStateFlow()

    /**
     * Re-check the remote signing server, updating [signingServerUnreachable], and if
     * it is reachable sign any captures that were left waiting in the queue.
     */
    suspend fun checkSigningServer() {
        if (!isRemoteSigningEnabled()) {
            _signingServerUnreachable.value = false
            return
        }
        if (isRemoteSigningServerReachable())
            processMediaQueue(serverReachable = true)
    }

    private suspend fun processMediaQueue(serverReachable: Boolean? = null) {
        val useRemoteSigning = isRemoteSigningEnabled()

        var serverReachable = serverReachable

        for (key in mediaQueue.keys.toList()) {
            val im = mediaQueue[key] ?: continue

            // Only camera captures are C2PA signed, so only they depend on the remote
            // signing server. They stay in the queue until we have internet.
            if (useRemoteSigning && im.fromCamera) {
                if (serverReachable == null)
                    serverReachable = isRemoteSigningServerReachable()
                if (!serverReachable) {
                    Timber.d("Signing server unreachable, leaving in queue: $key")
                    im.deferred = true
                    continue
                }
            }

            // remove(key, value) so two concurrent passes never ingest the same entry
            if (mediaQueue.remove(key, im)) {
                if (im.deferred && im.fromCamera)
                    refreshCaptureNonce(im)
                ingestMediaActual(im)
            }
        }
    }

    // A capture nonce is single-use and expires after a minute, so a capture that
    // waited in the queue needs a new one, bound to the file as it is now. If the
    // file no longer hashes to the digest recorded at capture time (or no digest was
    // recorded) we can't guarantee it came straight from the camera: it is still
    // C2PA signed, but with autogen = false so createdInProofmode is false and the
    // c2pa.actions don't claim a camera creation.
    private fun refreshCaptureNonce(im: IngestMedia) {
        im.captureNonce = null

        val currentHash = try {
            HashUtils.getSHA256FromFileContent(
                mContext!!.contentResolver.openInputStream(im.uriMediaSource!!)
            )
        } catch (e: Exception) {
            null
        }

        if (currentHash == null) {
            Timber.w("Could not hash ${im.uriMediaSource} for retry")
            im.inputHash = null
            return
        }

        if (!currentHash.equals(im.inputHash, ignoreCase = true)) {
            Timber.w("${im.uriMediaSource} has no matching capture digest; signing as not created in ProofMode")
            im.autogen = false
            im.inputHash = currentHash
        }

        im.captureNonce =
            org.witness.proofmode.c2pa.proofsign.CaptureAuthority.issueNonce(hexToBytes(currentHash))
    }

    private fun pendingCapturePrefs(): SharedPreferences =
        mContext!!.getSharedPreferences(PREFS_PENDING_CAPTURES, Context.MODE_PRIVATE)

    private fun savePendingCapture(im: IngestMedia) {
        pendingCapturePrefs().edit()
            .putString(im.uriMediaSource.toString(), "${im.inputHash}|${im.mimeType.orEmpty()}")
            .apply()
    }

    private fun loadPendingCapture(uriMedia: Uri): IngestMedia? {
        val parts = pendingCapturePrefs().getString(uriMedia.toString(), null)?.split("|")
            ?: return null
        return IngestMedia().apply {
            uriMediaSource = uriMedia
            autogen = true
            inputHash = parts[0]
            mimeType = parts.getOrNull(1)?.takeIf { it.isNotEmpty() }
            fromCamera = true
        }
    }

    private fun clearPendingCapture(uriMedia: Uri) {
        pendingCapturePrefs().edit().remove(uriMedia.toString()).apply()
    }

    // keyed by media uri
    private val mediaQueue = ConcurrentHashMap<String, IngestMedia>()
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    class IngestMedia {

        var uriMediaSource: Uri? = null
        var autogen: Boolean = false
        var createdAt: Date? = null
        var mimeType: String? = null
        var inputHash: String? = null
        var captureNonce: ByteArray? = null
        var fromCamera: Boolean = false // captured in-app, i.e. eligible for C2PA signing
        var deferred: Boolean = false   // had to wait in the queue; its nonce needs refreshing
    }

    private fun ingestMediaActual (im: IngestMedia) {
        // A live capture uses the fix the camera screen already obtained. Anything else
        // (imports, captures retried later) may run with no location updates active.
        val needsLocation = !im.fromCamera || im.deferred
        ingestMediaActual(im.uriMediaSource!!, im.autogen, im.createdAt, im.mimeType, im.inputHash, im.captureNonce, needsLocation)
    }

    private fun ingestMediaActual (uriMediaSource: Uri, autogen: Boolean, createdAt: Date?, mimeType: String?, inputHash: String?, captureNonce: ByteArray?, needsLocation: Boolean) {

       Timber.d("ingesting media: $uriMediaSource")
        val intent = Intent()

        // Target our own app package so these broadcasts reach our unexported
        // ProofEventReceiver (and MainActivity's NOT_EXPORTED receivers). Use the runtime
        // package name, which already carries any build-type applicationId suffix (e.g.
        // ".debug"). Deriving it from the library module's BuildConfig.DEBUG is unreliable
        // (it can be false in a debug app build, sending to the unsuffixed package so the
        // broadcast is never delivered) and hardcoding ".debug" breaks if the suffix changes.
        val expectedPackageName = mContext!!.packageName
        intent.setPackage(expectedPackageName)
        var actualUriMedia = uriMediaSource

        var mediaHash = inputHash

        val queueKey = uriMediaSource.toString()
        inFlight.add(queueKey)

        CoroutineScope(Dispatchers.IO).launch {
          val locationOwner = Any()
          try {
            // Started first, so GPS warms up while the file is copied and signed.
            if (needsLocation)
                ProofMode.startLocationUpdates(mContext!!, locationOwner)

            var fileMedia = File(actualUriMedia.getPath())
            var actualMimeType = mimeType

            if (actualMimeType == null)
                actualMimeType = mContext?.contentResolver?.getType(actualUriMedia)

            if (actualUriMedia.scheme != "file")
                if (actualMimeType?.startsWith("image") == true) {
                    var mediaPath = getImagePath(mContext!!, actualUriMedia)
                    if (mediaPath != null)
                        fileMedia = File(mediaPath)
                }
                else if (actualMimeType?.startsWith("video") == true) {
                    var mediaPath = getVideoPath(mContext!!,actualUriMedia)
                    if (mediaPath != null)
                        fileMedia = File(mediaPath)
                }

            if (fileMedia != null) {
                var fileMediaOut = fileMedia
                var doEmbed = true
                var createdInProofmode = autogen
                var vState: ValidationState? = ValidationState.TRUSTED
                var doImport = true
                var isImport = false
                var autogenEffective = autogen

                if (!fileMediaOut.canWrite()) {

                    // Not ours to write: an import from another app / the photo picker.
                    // Work on a private copy, screen it, and never treat it as autogenerated.
                    createdInProofmode = false
                    isImport = true
                    autogenEffective = false

                    try {
                        val dateTime = Date().time
                        fileMedia = File(outputDirectory, "$dateTime-${fileMedia.name}")
                        mContext?.contentResolver?.openInputStream(actualUriMedia)?.use { input ->
                            FileOutputStream(fileMedia).use { input.copyTo(it) }
                        }
                        fileMediaOut = fileMedia

                        val verdict = ImportMediaValidator.validate(fileMedia, actualMimeType)
                        if (!verdict.accepted) {
                            Timber.w("Import rejected for %s: %s", uriMediaSource, verdict.reasons)
                            fileMedia.delete()
                            doImport = false
                            Intent(ProofMode.EVENT_PROOF_IMPORT_REJECTED).apply {
                                setPackage(expectedPackageName)
                                putExtra(ProofMode.EVENT_PROOF_EXTRA_URI, uriMediaSource.toString())
                                putExtra(
                                    ProofMode.EVENT_PROOF_EXTRA_REJECT_REASONS,
                                    verdict.reasons.map { it.name }.toTypedArray()
                                )
                            }.also { mContext!!.sendBroadcast(it) }
                        } else {
                            actualUriMedia = Uri.fromFile(fileMedia)
                        }

                    } catch (e: Exception) {
                        Timber.e(e, "Import copy failed for %s", uriMediaSource)
                        doImport = false
                        if (fileMedia?.exists() == true)
                            fileMedia?.delete()
                    }

                }

                if (doImport) {
                    // Proof generation is starting: let the Activities feed flip
                    // the already-visible capture to its "generating" state. Keyed
                    // by the same media URI used for the EVENT_PROOF_GENERATED
                    // broadcast below. Imports have no pending feed item, so this
                    // is a harmless no-op for them.
                    Intent(ProofMode.EVENT_PROOF_START).apply {
                        setPackage(expectedPackageName)
                        putExtra(ProofMode.EVENT_PROOF_EXTRA_URI, actualUriMedia.toString())
                    }.also { mContext!!.sendBroadcast(it) }

                    var signingMode = SigningMode.KEYSTORE
                    var useRemoteSigning = mPrefs?.getBoolean(
                        ProofMode.PREF_OPTION_REMOTE_SIGNING,
                        ProofMode.PREF_OPTION_REMOTE_SIGNING_DEFAULT
                    ) ?: true

                    if (useRemoteSigning)
                        signingMode = SigningMode.REMOTE
                    else {
                        val hasStrongBox: Boolean =
                            mContext?.packageManager?.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE) == true

                        if (hasStrongBox)
                            signingMode = SigningMode.HARDWARE
                    }

                    if (mediaHash.isNullOrEmpty())
                        mediaHash = HashUtils.getSHA256FromFileContent(
                        mContext!!.contentResolver.openInputStream(actualUriMedia)
                    )

                    // C2PA signing is gated by a capture-authorization nonce.
                    // Non-camera callers (gallery imports, MediaStore observers,
                    // public ProofMode API) pass null and get the PGP/hash
                    // sidecar only — they cannot mint a C2PA camera-provenance
                    // claim. Camera-originated calls pass a nonce bound at
                    // capture time to the file's SHA-256 digest. We compute
                    // the digest here and pass both into signMediaFile, which
                    // is the single point that consumes the nonce and opens a
                    // thread-local signing scope around the inner signer
                    // callbacks. signMediaFile throws UnauthorizedCaptureException
                    // synchronously if anything is wrong.
                    if (captureNonce != null && vState != ValidationState.INVALID) {
                        // mediaHash is the SHA-256 of this same file content (computed above by
                        // streaming, or supplied by the caller), so reuse it rather than reading
                        // the whole file into a ByteArray to re-digest — a large video OOMs that way.
                        val fileDigestBytes = hexToBytes(mediaHash!!)
                        try {
                            mC2paManager?.signMediaFile(
                                signingMode,
                                fileMedia,
                                actualMimeType!!,
                                fileMediaOut,
                                doEmbed,
                                createdInProofmode,
                                mediaHash!!,
                                captureNonce,
                                fileDigestBytes,
                            );
                        } catch (e: org.witness.proofmode.c2pa.proofsign.UnauthorizedCaptureException) {
                            Timber.w(e, "C2PA signing refused by capture-authority gate for ${fileMedia.name}")
                        } catch (e: org.witness.proofmode.c2pa.proofsign.CompromisedEnvironmentException) {
                            Timber.w(e, "C2PA signing refused: runtime environment is compromised (${fileMedia.name})")
                        }

                        // Embedding a C2PA manifest rewrites the media file in place, which
                        // changes its SHA-256. The proof sidecar is keyed by file hash, and
                        // later lookups (SingleAssetView, share/verify) re-hash the on-disk
                        // file — so recompute the hash here, after signing, to key the proof
                        // to the final artifact. Without this the proof is stored under the
                        // pre-embed hash and the asset view shows no metadata until the proof
                        // is manually regenerated.
                        try {
                            mediaHash = HashUtils.getSHA256FromFileContent(
                                mContext!!.contentResolver.openInputStream(actualUriMedia)
                            )
                        } catch (e: Exception) {
                            Timber.w(e, "Could not recompute post-embed media hash; keeping pre-embed hash")
                        }
                    } else if (isImport) {
                        // Imports are notarized, never "created": the source goes in as a parentOf
                        // ingredient with an edit intent, which records a c2pa.opened action.
                        // Hash the copy (the caller's hash is for the source URI).
                        mediaHash = HashUtils.getSHA256FromFileContent(
                            mContext!!.contentResolver.openInputStream(actualUriMedia)
                        )
                        try {
                            mC2paManager?.notarizeMediaFile(
                                signingMode,
                                fileMedia,
                                actualMimeType!!,
                                fileMediaOut,
                                doEmbed,
                                mediaHash!!,
                            )
                        } catch (e: Exception) {
                            Timber.e(e, "C2PA notarization of import failed for ${fileMedia.name}")
                        }
                        // Embedding rewrote the file; key the proof to the final bytes.
                        try {
                            mediaHash = HashUtils.getSHA256FromFileContent(
                                mContext!!.contentResolver.openInputStream(actualUriMedia)
                            )
                        } catch (e: Exception) {
                            Timber.w(e, "Could not recompute post-embed import hash; keeping pre-embed hash")
                        }
                    }

                    // Before the event below, which makes the feed look for the proof.
                    if (needsLocation)
                        awaitLocationFix(mContext!!)

                    try {



                        if (mediaHash != null) {
                            //send generated event

                            if (createdInProofmode)
                                intent.action = (ProofMode.EVENT_PROOF_GENERATED)
                            else
                                intent.action = (ProofMode.EVENT_PROOF_GENERATED_IMPORT)

                            intent.putExtra(
                                ProofMode.EVENT_PROOF_EXTRA_URI,
                                actualUriMedia.toString()
                            )
                            intent.putExtra(ProofMode.EVENT_PROOF_EXTRA_HASH, mediaHash)
                            mContext!!.sendBroadcast(intent)

                            clearPendingCapture(uriMediaSource)
                        }

                        val resultHash =
                            processUri(mContext!!, actualUriMedia, mediaHash, autogenEffective, createdAt)


                    } catch (exception: FileNotFoundException) {
                        Timber.d(exception, "Couldn't process uri, as the file doesn't exist")
                    }


                }
            }
          } finally {
            ProofMode.stopLocationUpdates(locationOwner)
            inFlight.remove(queueKey)
          }
        }


    }

    /**
     * Give running location updates a moment to deliver a current fix for the proof.
     * Returns at once if there is one, or if location is off or unavailable.
     */
    private suspend fun awaitLocationFix(context: Context) {
        if (!LocationCapturePolicy.shouldEmbedLocation(context)) return
        withTimeoutOrNull(LOCATION_FIX_TIMEOUT_MS) {
            while (ProofMode.isAwaitingLocationFix(context, LOCATION_FIX_MAX_AGE_MS))
                delay(LOCATION_FIX_POLL_MS)
        }
    }

    fun processUri(
        fileUri: Uri,
        proofHash: String?,
        autogenerated: Boolean,
        createdAt: Date?
    ): String? {
        try {
            return processUri(mContext!!, fileUri, proofHash, autogenerated, createdAt)
        } catch (re: FileNotFoundException) {
            Timber.e(re, "FILENOTFOUND EXCEPTION processing media file")
            return null
        } catch (e: PGPException) {
            Timber.e(e, "PGPException EXCEPTION processing media file")
            return null
        } catch (e: IOException) {
            Timber.e(e, "IOException EXCEPTION processing media file")
            return null
        } catch (re: RuntimeException) {
            Timber.e(re, "RUNTIME EXCEPTION processing media file")
            return null
        } catch (err: Error) {
            Timber.e(err, "FATAL ERROR processing media file")

            return null
        }
    }

    @Throws(IOException::class, PGPException::class)
    fun processUri(
        context: Context,
        uriMedia: Uri,
        mediaHash: String?,
        autogenerated: Boolean,
        createdAt: Date?
    ): String? {
        if (mPrefs == null) mPrefs = PreferenceManager.getDefaultSharedPreferences(context)

        val showDeviceIds =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_PHONE, ProofMode.PREF_OPTION_PHONE_DEFAULT)
        val showLocation = LocationCapturePolicy.shouldEmbedLocation(context)

        val autoNotarize =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_NOTARY, ProofMode.PREF_OPTION_NOTARY_DEFAULT)
        val showMobileNetwork = mPrefs!!.getBoolean(
            ProofMode.PREF_OPTION_NETWORK,
            ProofMode.PREF_OPTION_NETWORK_DEFAULT
        ) && LocationCapturePolicy.hasFineLocationPermission(context)

        if (mediaHash != null) {
            try {
                if (proofExists(mediaHash)) return null
            } catch (e: FileNotFoundException) {
                //must not exist!
            }

            Timber.d("Writing proof for hash %s for path %s", mediaHash, uriMedia)

            var notes = ""

            try {
                val pInfo = context.packageManager.getPackageInfo(context.packageName, 0)
                val version = pInfo.versionName
                notes =
                    pInfo.applicationInfo!!.name + " v" + version + " autogenerated=" + autogenerated
            } catch (e: PackageManager.NameNotFoundException) {
                e.printStackTrace()
            }

            val `is` = context.getContentResolver().openInputStream(uriMedia)
            writeProof(
                context,
                uriMedia,
                `is`,
                mediaHash,
                showDeviceIds,
                showLocation,
                showMobileNetwork,
                notes,
                createdAt
            )
            `is`!!.close()

            if (autoNotarize && isOnline(context)) {
                try {
                    for (provider in mProviders) {
                        val cr = context.contentResolver
                        val isNotarize = cr.openInputStream(uriMedia)
                        val mimeType = cr.getType(uriMedia)

                        provider.notarize(
                            mediaHash,
                            mimeType,
                            isNotarize,
                            object : NotarizationListener {
                                override fun notarizationSuccessful(hash: String?, result: String) {
                                    Timber.d(
                                        "Got notarization success response for %s",
                                        provider.getNotarizationFileExtension()
                                    )

                                    try {
                                        storageProvider!!.saveBytes(
                                            hash,
                                            hash + provider.getNotarizationFileExtension(),
                                            result.toByteArray(
                                                StandardCharsets.UTF_8
                                            ),
                                            object : StorageListener {
                                                override fun saveSuccessful(
                                                    hash: String?,
                                                    uri: String?
                                                ) {
                                                }

                                                override fun saveFailed(exception: Exception?) {
                                                }
                                            })
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                    }
                                }

                                override fun notarizationSuccessful(hash: String?, fileTmp: File) {
                                    Timber.d(
                                        "Got notarization success response for %s",
                                        fileTmp.getName()
                                    )
                                    val ext: String? = fileTmp.getName().split(".".toRegex())
                                        .dropLastWhile { it.isEmpty() }.toTypedArray()[1]

                                    try {
                                        storageProvider!!.saveStream(
                                            hash,
                                            hash + '.' + ext,
                                            FileInputStream(fileTmp),
                                            object : StorageListener {
                                                override fun saveSuccessful(
                                                    hash: String?,
                                                    uri: String?
                                                ) {
                                                }

                                                override fun saveFailed(exception: Exception?) {
                                                }
                                            })
                                    } catch (e: FileNotFoundException) {
                                        throw RuntimeException(e)
                                    }
                                }

                                override fun notarizationSuccessful(
                                    hash: String?,
                                    result: ByteArray?
                                ) {
                                    Timber.d(
                                        "Got notarization success response for %s, timestamp: %s",
                                        provider.getNotarizationFileExtension(),
                                        result
                                    )
                                    storageProvider!!.saveBytes(
                                        hash,
                                        hash + provider.getNotarizationFileExtension(),
                                        result,
                                        object : StorageListener {
                                            override fun saveSuccessful(
                                                hash: String?,
                                                uri: String?
                                            ) {
                                            }

                                            override fun saveFailed(exception: Exception?) {
                                            }
                                        })
                                }

                                override fun notarizationFailed(errCode: Int, message: String?) {
                                    Timber.d(
                                        "Got notarization error response for %s: %s",
                                        provider.getNotarizationFileExtension(),
                                        message
                                    )
                                }
                            })
                    }
                } catch (e: FileNotFoundException) {
                    Timber.e(e)
                }
            }


            return mediaHash
        } else {
            Timber.d("Unable to generated hash of media files, no proof generated")
        }

        return null
    }

    @Throws(PGPException::class, IOException::class)
    fun processBytes(
        context: Context,
        uriMedia: Uri,
        mediaBytes: ByteArray?,
        mimeType: String?,
        createdAt: Date?
    ): String? {
        if (mPrefs == null) mPrefs = PreferenceManager.getDefaultSharedPreferences(context)

        val showDeviceIds =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_PHONE, ProofMode.PREF_OPTION_PHONE_DEFAULT)
        val showLocation = LocationCapturePolicy.shouldEmbedLocation(context)
        val autoNotarize =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_NOTARY, ProofMode.PREF_OPTION_NOTARY_DEFAULT)
        val showMobileNetwork = mPrefs!!.getBoolean(
            ProofMode.PREF_OPTION_NETWORK,
            ProofMode.PREF_OPTION_NETWORK_DEFAULT
        ) && LocationCapturePolicy.hasFineLocationPermission(context)

        val mediaHash = HashUtils.getSHA256FromBytes(mediaBytes)

        if (mediaHash != null) {
            try {
                if (proofExists(mediaHash)) return mediaHash
            } catch (e: FileNotFoundException) {
                //must not exist!
            }

            Timber.d("Writing proof for hash %s for path %s", mediaHash, uriMedia)

            var notes = ""

            try {
                val pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0)
                val name = pInfo.packageName
                val version = pInfo.versionName

                notes = name + " v" + version + " autogenerated=" + true
            } catch (e: PackageManager.NameNotFoundException) {
                e.printStackTrace()
            }

            //write immediate proof
            writeProof(
                context,
                uriMedia,
                ByteArrayInputStream(mediaBytes),
                mediaHash,
                showDeviceIds,
                showLocation,
                showMobileNetwork,
                notes,
                null
            )

            if (autoNotarize && isOnline(context)) {
                for (provider in mProviders) {
                    provider.notarize(
                        mediaHash,
                        mimeType,
                        ByteArrayInputStream(mediaBytes),
                        object : NotarizationListener {
                            override fun notarizationSuccessful(hash: String?, result: String) {
                                Timber.d("Got notarization success response timestamp: %s", result)
                                try {
                                    storageProvider!!.saveBytes(
                                        hash,
                                        hash + provider.getNotarizationFileExtension(),
                                        result.toByteArray(
                                            StandardCharsets.UTF_8
                                        ),
                                        object : StorageListener {
                                            override fun saveSuccessful(
                                                hash: String?,
                                                uri: String?
                                            ) {
                                            }

                                            override fun saveFailed(exception: Exception?) {
                                            }
                                        })
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }

                            override fun notarizationSuccessful(hash: String?, fileTmp: File) {
                                Timber.d(
                                    "Got notarization success response for %s",
                                    fileTmp.getName()
                                )

                                val ext: String? = fileTmp.getName().split(".".toRegex())
                                    .dropLastWhile { it.isEmpty() }.toTypedArray()[1]
                                try {
                                    storageProvider!!.saveStream(
                                        hash,
                                        hash + '.' + ext,
                                        FileInputStream(fileTmp),
                                        object : StorageListener {
                                            override fun saveSuccessful(
                                                hash: String?,
                                                uri: String?
                                            ) {
                                            }

                                            override fun saveFailed(exception: Exception?) {
                                            }
                                        })
                                } catch (e: FileNotFoundException) {
                                    throw RuntimeException(e)
                                }
                            }

                            override fun notarizationSuccessful(hash: String?, result: ByteArray?) {
                                Timber.d(
                                    "Got notarization success response for %s, timestamp: %s",
                                    provider.getNotarizationFileExtension(),
                                    result
                                )
                                storageProvider!!.saveBytes(
                                    hash,
                                    hash + provider.getNotarizationFileExtension(),
                                    result,
                                    object : StorageListener {
                                        override fun saveSuccessful(hash: String?, uri: String?) {
                                        }

                                        override fun saveFailed(exception: Exception?) {
                                        }
                                    })
                            }

                            override fun notarizationFailed(errCode: Int, message: String?) {
                                Timber.d("Got notarization error response: %s", message)
                            }
                        })
                }
            }

            return mediaHash
        } else {
            Timber.d("Unable to generated hash of media files, no proof generated")
        }

        return null
    }

    @Throws(IOException::class, PGPException::class)
    fun processFileDescriptor(
        context: Context,
        uriMedia: Uri,
        fdMedia: FileDescriptor?,
        mimeType: String?
    ): String? {
        if (mPrefs == null) mPrefs = PreferenceManager.getDefaultSharedPreferences(context)

        val showDeviceIds =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_PHONE, ProofMode.PREF_OPTION_PHONE_DEFAULT)
        val showLocation = LocationCapturePolicy.shouldEmbedLocation(context)
        val autoNotarize =
            mPrefs!!.getBoolean(ProofMode.PREF_OPTION_NOTARY, ProofMode.PREF_OPTION_NOTARY_DEFAULT)

        //this requires FINE location permission to get cell network info
        val showMobileNetwork = mPrefs!!.getBoolean(
            ProofMode.PREF_OPTION_NETWORK,
            ProofMode.PREF_OPTION_NETWORK_DEFAULT
        ) && LocationCapturePolicy.hasFineLocationPermission(context)

        var isMedia: InputStream = FileInputStream(fdMedia)
        val mediaHash = HashUtils.getSHA256FromFileContent(isMedia)
        isMedia.close()

        if (mediaHash != null) {
            try {
                if (proofExists(mediaHash)) return mediaHash
            } catch (e: FileNotFoundException) {
                //must not exist!
            }

            Timber.d("Writing proof for hash %s for path %s", mediaHash, uriMedia)

            var notes = ""

            try {
                val pInfo = context.getPackageManager().getPackageInfo(context.getPackageName(), 0)
                val version: String = pInfo.versionName!!
                notes = "ProofMode v" + version + " autogenerated=" + true
            } catch (e: PackageManager.NameNotFoundException) {
                e.printStackTrace()
            }

            //write immediate proof
            isMedia = FileInputStream(fdMedia)
            writeProof(
                context,
                uriMedia,
                isMedia,
                mediaHash,
                showDeviceIds,
                showLocation,
                showMobileNetwork,
                notes,
                null
            )
            isMedia.close()

            if (autoNotarize && isOnline(context)) {
                for (provider in mProviders) {
                    val isMediaNotarize: InputStream = FileInputStream(fdMedia)
                    provider.notarize(
                        mediaHash,
                        mimeType,
                        isMediaNotarize,
                        object : NotarizationListener {
                            override fun notarizationSuccessful(hash: String?, result: String) {
                                Timber.d("Got notarization success response timestamp: %s", result)
                                try {
                                    storageProvider!!.saveBytes(
                                        hash,
                                        hash + provider.getNotarizationFileExtension(),
                                        result.toByteArray(
                                            StandardCharsets.UTF_8
                                        ),
                                        object : StorageListener {
                                            override fun saveSuccessful(
                                                hash: String?,
                                                uri: String?
                                            ) {
                                            }

                                            override fun saveFailed(exception: Exception?) {
                                            }
                                        })
                                } catch (e: Exception) {
                                    e.printStackTrace()
                                }
                            }

                            override fun notarizationSuccessful(hash: String?, fileTmp: File) {
                                Timber.d(
                                    "Got notarization success response for %s",
                                    fileTmp.name
                                )

                                val ext: String? = fileTmp.getName().split(".".toRegex())
                                    .dropLastWhile { it.isEmpty() }.toTypedArray()[1]
                                try {
                                    storageProvider!!.saveStream(
                                        hash,
                                        "$hash.$ext",
                                        FileInputStream(fileTmp),
                                        object : StorageListener {
                                            override fun saveSuccessful(
                                                hash: String?,
                                                uri: String?
                                            ) {
                                            }

                                            override fun saveFailed(exception: Exception?) {
                                            }
                                        })
                                } catch (e: FileNotFoundException) {
                                    throw RuntimeException(e)
                                }
                            }

                            override fun notarizationSuccessful(hash: String?, result: ByteArray?) {
                                Timber.d(
                                    "Got notarization success response for %s, timestamp: %s",
                                    provider.getNotarizationFileExtension(),
                                    result
                                )
                                storageProvider!!.saveBytes(
                                    hash,
                                    hash + provider.getNotarizationFileExtension(),
                                    result,
                                    object : StorageListener {
                                        override fun saveSuccessful(hash: String?, uri: String?) {
                                        }

                                        override fun saveFailed(exception: Exception?) {
                                        }
                                    })
                            }

                            override fun notarizationFailed(errCode: Int, message: String?) {
                                Timber.d("Got notarization error response: %s", message)
                            }
                        })
                }
            }

            return mediaHash
        } else {
            Timber.d("Unable to generated hash of media files, no proof generated")
        }

        return null
    }

    @Throws(FileNotFoundException::class)
    fun generateHash(uri: Uri): String? {
        return HashUtils.getSHA256FromFileContent(
            mContext!!.getContentResolver().openInputStream(uri)
        )
    }

    @Throws(FileNotFoundException::class)
    fun proofExists(hash: String?): Boolean {
        if (hash != null) return storageProvider!!.proofExists(hash)
        else return false
    }

    /**
     * Re-sign an already-proofed local media file with a fresh C2PA *notarization*
     * (created = false) claim, then regenerate ProofMode proof for the result.
     *
     * C2PA embedding rewrites the file and changes its SHA-256, so we sign a copy and
     * run it through the import path as a brand-new asset. The result is a new item in
     * the Activities feed keyed to the new hash; the original proof/item is left intact.
     *
     * No capture nonce is involved: a notarization is a weaker provenance statement than
     * a camera capture, so it skips the capture lock — but it still honors the user's
     * chosen signing mode (remote ProofSign or local self-signed). This is intended for
     * the SingleAssetView "re-sign" action on an invalid C2PA manifest; callers should
     * confirm [proofExists] for the current hash before invoking it.
     */
    fun resignMedia(uriMediaSource: Uri, mimeType: String?) {
        CoroutineScope(Dispatchers.IO).launch {
          val context = mContext ?: return@launch
          val locationOwner = Any()
          try {
            ProofMode.startLocationUpdates(context, locationOwner)
            val expectedPackageName = context.packageName
            val srcFile = File(uriMediaSource.path ?: return@launch)
            if (!srcFile.exists()) {
                Timber.w("resignMedia: source file does not exist: ${uriMediaSource.path}")
                return@launch
            }
            val actualMimeType = mimeType
                ?: context.contentResolver.getType(uriMediaSource)
                ?: "image/jpeg"

            // Work on a copy so the original asset (keyed by its current hash) is untouched.
            val workFile = File(outputDirectory, "${Date().time}-${srcFile.name}")
            try {
                srcFile.inputStream().use { input ->
                    FileOutputStream(workFile).use { input.copyTo(it) }
                }
            } catch (e: Exception) {
                Timber.e(e, "resignMedia: failed to copy source file")
                return@launch
            }
            val workUri = Uri.fromFile(workFile)

            // Let the Activities feed show a "generating" state for the new asset.
            Intent(ProofMode.EVENT_PROOF_START).apply {
                setPackage(expectedPackageName)
                putExtra(ProofMode.EVENT_PROOF_EXTRA_URI, workUri.toString())
            }.also { context.sendBroadcast(it) }

            // Pre-embed hash, used for the manifest's ProofMode assertion.
            val preHash = HashUtils.getSHA256FromFileContent(
                context.contentResolver.openInputStream(workUri)
            )

            // 1) C2PA notarization sign (created = false), no capture nonce, using the
            //    signing mode the user has chosen (remote ProofSign or local self-signed).
            if (preHash != null) {
                val useRemote = mPrefs?.getBoolean(
                    ProofMode.PREF_OPTION_REMOTE_SIGNING,
                    ProofMode.PREF_OPTION_REMOTE_SIGNING_DEFAULT
                ) ?: true
                val signingMode = if (useRemote) SigningMode.REMOTE else localSigningMode(context)
                try {
                    mC2paManager?.notarizeMediaFile(
                        signingMode,
                        workFile,
                        actualMimeType,
                        workFile,
                        true,
                        preHash,
                    )
                } catch (e: Exception) {
                    // Even if C2PA signing fails we still (re)generate a proof for the copy.
                    Timber.e(e, "resignMedia: C2PA notarization failed")
                }
            }

            // 2) Embedding changed the file → recompute the post-embed hash proof is keyed to.
            val newHash = try {
                HashUtils.getSHA256FromFileContent(context.contentResolver.openInputStream(workUri))
            } catch (e: Exception) {
                Timber.w(e, "resignMedia: could not recompute post-embed hash; keeping pre-embed hash")
                preHash
            }

            if (newHash != null) {
                awaitLocationFix(context)

                // 3) Announce as an import so the Activities feed adds a new item.
                Intent().apply {
                    action = ProofMode.EVENT_PROOF_GENERATED_IMPORT
                    setPackage(expectedPackageName)
                    putExtra(ProofMode.EVENT_PROOF_EXTRA_URI, workUri.toString())
                    putExtra(ProofMode.EVENT_PROOF_EXTRA_HASH, newHash)
                }.also { context.sendBroadcast(it) }

                // 4) Generate the ProofMode proof sidecar for the new asset/hash.
                processUri(context, workUri, newHash, false, null)
            }
          } finally {
            ProofMode.stopLocationUpdates(locationOwner)
          }
        }
    }

    private fun localSigningMode(context: Context): SigningMode {
        val hasStrongBox =
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)
        return if (hasStrongBox) SigningMode.HARDWARE else SigningMode.KEYSTORE
    }

    fun isOnline(context: Context): Boolean {
        val cm =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val netInfo = cm.getActiveNetworkInfo()
        return netInfo != null && netInfo.isConnected()
    }

    @Throws(PGPException::class, IOException::class)
    private fun writeProof(
        context: Context,
        uriMedia: Uri,
        `is`: InputStream?,
        mediaHash: String?,
        showDeviceIds: Boolean,
        showLocation: Boolean,
        showMobileNetwork: Boolean,
        notes: String?,
        createdAt: Date?
    ) {
        val usePgpArmor = true

        if (mediaHash != null) {
            val mimeType = context.contentResolver.getType(uriMedia)
                ?: "application/octet-stream"
            // Composite-only tip-off: media leaf is not written via save*; deferred IPFS flush
            // needs URI+MIME to inject `{hash}.<ext>` when proof sidecars become complete.
            // No-op when storageProvider is DefaultStorageProvider or non-deferring Composite.
            (storageProvider as? CompositeStorageProvider)?.bindMedia(mediaHash, uriMedia, mimeType)
        }

        //        File fileMediaProof = new File(fileFolder, mediaHash + PROOF_FILE_TAG);
        val proofExists = storageProvider!!.proofExists(mediaHash)

        //add data to proof csv and sign again
        val writeHeaders = !proofExists

        val hmProof = buildProof(
            context,
            uriMedia,
            mediaHash,
            showDeviceIds,
            showLocation,
            showMobileNetwork,
            notes,
            createdAt
        )

        writeMapToCSV(
            context,
            mediaHash,
            mediaHash + ProofMode.PROOF_FILE_TAG,
            hmProof,
            writeHeaders
        )

        val jProof = JSONObject(hmProof)
        storageProvider!!.saveText(
            mediaHash,
            mediaHash + ProofMode.PROOF_FILE_JSON_TAG,
            jProof.toString(),
            null
        )

        val pu = PgpUtils.getInstance()

        //sign the proof csv file
        val isProof =
            storageProvider!!.getInputStream(mediaHash, mediaHash + ProofMode.PROOF_FILE_TAG)
        //        OutputStream osProofSig = mStorageProvider.getOutputStream(mediaHash, mediaHash + PROOF_FILE_TAG + OPENPGP_FILE_TAG);
        val osProofSig = ByteArrayOutputStream()
        pu.createDetachedSignature(isProof, osProofSig, mPassphrase, usePgpArmor)
        storageProvider!!.saveBytes(
            mediaHash,
            mediaHash + ProofMode.PROOF_FILE_TAG + ProofMode.OPENPGP_FILE_TAG,
            osProofSig.toByteArray(),
            null
        )

        //sign the proof json file
        val isProofJson =
            storageProvider!!.getInputStream(mediaHash, mediaHash + ProofMode.PROOF_FILE_JSON_TAG)
        //OutputStream osProofJsonSig = mStorageProvider.getOutputStream(mediaHash, mediaHash + PROOF_FILE_JSON_TAG + OPENPGP_FILE_TAG);
        val osProofJsonSig = ByteArrayOutputStream()
        pu.createDetachedSignature(isProofJson, osProofJsonSig, mPassphrase, usePgpArmor)
        storageProvider!!.saveBytes(
            mediaHash,
            mediaHash + ProofMode.PROOF_FILE_JSON_TAG + ProofMode.OPENPGP_FILE_TAG,
            osProofJsonSig.toByteArray(),
            null
        )

        //sign the media file
        //OutputStream osMediaSig = mStorageProvider.getOutputStream(mediaHash, mediaHash + OPENPGP_FILE_TAG);
        val osMediaSig = ByteArrayOutputStream()
        pu.createDetachedSignature(`is`, osMediaSig, mPassphrase, usePgpArmor)
        storageProvider!!.saveBytes(
            mediaHash,
            mediaHash + ProofMode.OPENPGP_FILE_TAG,
            osMediaSig.toByteArray(),
            null
        )

        ProofWriteHookRegistry.notify(
            ProofWriteEvent(
                context = context,
                mediaHash = mediaHash!!,
                mediaUri = uriMedia,
                storageProvider = storageProvider!!,
                executor = mExec,
            ),
        )

        Timber.d("Proof written/updated for uri %s and hash %s", uriMedia, mediaHash)
    }

    val isExternalStorageWritable: Boolean
        /* Checks if external storage is available for read and write */
        get() {
            val state = Environment.getExternalStorageState()
            if (Environment.MEDIA_MOUNTED == state) {
                return true
            }
            return false
        }

    private fun buildProof(
        context: Context,
        uriMedia: Uri,
        mediaHash: String?,
        showDeviceIds: Boolean,
        showLocation: Boolean,
        showMobileNetwork: Boolean,
        notes: String?,
        createdAt: Date?
    ): HashMap<String?, String?> {

        val mediaPath: String? = getImagePath(context, uriMedia)

        // The pattern's "Z" is a quoted literal, not an offset, so the formatter itself
        // must be in UTC or the proof claims UTC while carrying local wall-clock time.
        val df: DateFormat = SimpleDateFormat(
            ProofModeV1Constants.ISO_DATE_TIME_FORMAT,
            Locale.US
        )
        df.setTimeZone(TimeZone.getTimeZone("UTC"))

        val hmProof = HashMap<String?, String?>()

        if (mediaPath != null) hmProof.put(ProofModeV1Constants.FILE_PATH, mediaPath)
        else hmProof.put(ProofModeV1Constants.FILE_PATH, uriMedia.toString())

        hmProof.put(ProofModeV1Constants.FILE_HASH_SHA_256, mediaHash)

        if (createdAt != null) hmProof.put(ProofModeV1Constants.FILE_CREATED, df.format(createdAt))
        else if (mediaPath != null) {
            val fileMedia = File(mediaPath)
            if (fileMedia.exists()) {
                var attr: BasicFileAttributes? = null
                try {
                    attr = Files.readAttributes<BasicFileAttributes?>(
                        fileMedia.toPath(),
                        BasicFileAttributes::class.java
                    )
                    var createdAtMs = Date().time
                    val fileCreatedAtMs = attr?.creationTime()?.toMillis()
                    fileCreatedAtMs?.let {
                        createdAtMs = it
                    }
                    hmProof[ProofModeV1Constants.FILE_CREATED] = df.format(Date(createdAtMs))
                } catch (e: IOException) {
                    e.printStackTrace()
                }
            }
        }

        if (mediaPath != null) hmProof[ProofModeV1Constants.FILE_MODIFIED] = df.format(Date(File(mediaPath).lastModified()))

        hmProof[ProofModeV1Constants.PROOF_GENERATED] = df.format(Date())

        hmProof[ProofModeV1Constants.LANGUAGE] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_LANGUAGE)
        hmProof[ProofModeV1Constants.LOCALE] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_LOCALE)

        if (showDeviceIds) {
            try {
                hmProof[ProofModeV1Constants.DEVICE_ID] = DeviceInfo.getDeviceId(context)
                hmProof[ProofModeV1Constants.WIFI_MAC] = DeviceInfo.getWifiMacAddr()
                hmProof[ProofModeV1Constants.I_PV_4] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_IP_ADDRESS_IPV4)
                hmProof[ProofModeV1Constants.I_PV_6] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_IP_ADDRESS_IPV6)
                hmProof[ProofModeV1Constants.NETWORK] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_NETWORK)
                hmProof[ProofModeV1Constants.DATA_TYPE] = DeviceInfo.getDataType(context)
                hmProof[ProofModeV1Constants.NETWORK_TYPE] = DeviceInfo.getNetworkType(context)
            } catch (se: SecurityException) {
            }
        }

        hmProof[ProofModeV1Constants.HARDWARE] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_HARDWARE_MODEL)
        hmProof[ProofModeV1Constants.MANUFACTURER] = DeviceInfo.getDeviceInfo(context, DeviceInfo.Device.DEVICE_MANUFACTURE)
        hmProof[ProofModeV1Constants.SCREEN_SIZE] = DeviceInfo.getDeviceInch(context)

        if (showLocation) {
            // The shared tracker keeps the newest fix after updates stop, so this works
            // for a capture still being signed once the camera has closed.
            val loc = ProofMode.getLatestLocation(context)

            if (loc != null) {
                hmProof[ProofModeV1Constants.LOCATION_LATITUDE] = loc.getLatitude().toString() + ""
                hmProof[ProofModeV1Constants.LOCATION_LONGITUDE] = loc.getLongitude().toString() + ""
                hmProof.put(ProofModeV1Constants.LOCATION_PROVIDER, loc.getProvider())
                hmProof.put(
                    ProofModeV1Constants.LOCATION_ACCURACY,
                    loc.getAccuracy().toString() + ""
                )
                hmProof.put(
                    ProofModeV1Constants.LOCATION_ALTITUDE,
                    loc.getAltitude().toString() + ""
                )
                hmProof.put(
                    ProofModeV1Constants.LOCATION_BEARING,
                    loc.getBearing().toString() + ""
                )
                hmProof.put(ProofModeV1Constants.LOCATION_SPEED, loc.getSpeed().toString() + "")
                hmProof.put(ProofModeV1Constants.LOCATION_TIME, loc.getTime().toString() + "")
            } else {
                hmProof.put(ProofModeV1Constants.LOCATION_LATITUDE, "")
                hmProof.put(ProofModeV1Constants.LOCATION_LONGITUDE, "")
                hmProof.put(ProofModeV1Constants.LOCATION_PROVIDER, "none")
                hmProof.put(ProofModeV1Constants.LOCATION_ACCURACY, "")
                hmProof.put(ProofModeV1Constants.LOCATION_ALTITUDE, "")
                hmProof.put(ProofModeV1Constants.LOCATION_BEARING, "")
                hmProof.put(ProofModeV1Constants.LOCATION_SPEED, "")
                hmProof.put(ProofModeV1Constants.LOCATION_TIME, "")
            }

            if (showMobileNetwork) hmProof.put(
                ProofModeV1Constants.CELL_INFO,
                DeviceInfo.getCellInfo(context)
            )
            else hmProof.put(ProofModeV1Constants.CELL_INFO, "none")
        } else {
            hmProof.put(ProofModeV1Constants.LOCATION_LATITUDE, "")
            hmProof.put(ProofModeV1Constants.LOCATION_LONGITUDE, "")
            hmProof.put(ProofModeV1Constants.LOCATION_PROVIDER, "none")
            hmProof.put(ProofModeV1Constants.LOCATION_ACCURACY, "")
            hmProof.put(ProofModeV1Constants.LOCATION_ALTITUDE, "")
            hmProof.put(ProofModeV1Constants.LOCATION_BEARING, "")
            hmProof.put(ProofModeV1Constants.LOCATION_SPEED, "")
            hmProof.put(ProofModeV1Constants.LOCATION_TIME, "")
        }

        hmProof.put(ProofModeV1Constants.SAFETY_CHECK, "false")
        hmProof.put(ProofModeV1Constants.SAFETY_CHECK_BASIC_INTEGRITY, "")
        hmProof.put(ProofModeV1Constants.SAFETY_CHECK_CTS_MATCH, "")
        hmProof.put(ProofModeV1Constants.SAFETY_CHECK_TIMESTAMP, "")

        if (!TextUtils.isEmpty(notes)) hmProof.put(ProofModeV1Constants.NOTES, notes)
        else hmProof.put(ProofModeV1Constants.NOTES, "")

        return hmProof
    }

    //  public static FileObserver observerMedia;
    fun checkPermissionForReadExternalStorage(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val result = mContext!!.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
            return result == PackageManager.PERMISSION_GRANTED
        }
        return false
    }

    fun stop() {
        /**
         * if (observerMedia != null)
         * {
         * observerMedia.stopWatching();
         * } */
    }

    companion object {
        const val UTF_8: String = "UTF-8"
        private const val PREFS_PENDING_CAPTURES = "pending_captures"

        private const val LOCATION_FIX_TIMEOUT_MS = 10_000L
        private const val LOCATION_FIX_MAX_AGE_MS = 60_000L
        private const val LOCATION_FIX_POLL_MS = 250L

        const val PROOF_GENERATION_DELAY_TIME_MS: Int = 500 // 30 seconds

        private var mInstance: MediaWatcher? = null

        @JvmStatic
        @Synchronized
        fun getInstance(context: Context?): MediaWatcher? {
            if (mInstance == null) {
                mInstance = MediaWatcher()
                mInstance!!.init(context, null)
            }

            return mInstance
        }


        private fun getSHA256FromFileContent(filename: String?): String? {
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536) //created at start.
                val fis: InputStream = FileInputStream(filename)
                var n = 0
                while (n != -1) {
                    n = fis.read(buffer)
                    if (n > 0) {
                        digest.update(buffer, 0, n)
                    }
                }
                val digestResult = digest.digest()
                return asHex(digestResult)
            } catch (e: Exception) {
                return null
            }
        }

        private fun getSHA256FromFileContent(fis: InputStream): String? {
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(65536) //created at start.
                var n = 0
                while (n != -1) {
                    n = fis.read(buffer)
                    if (n > 0) {
                        digest.update(buffer, 0, n)
                    }
                }
                val digestResult = digest.digest()
                return asHex(digestResult)
            } catch (e: Exception) {
                return null
            }
        }

        private fun asHex(arrayBytes: ByteArray): String {
            val stringBuffer = StringBuffer()
            for (i in arrayBytes.indices) {
                stringBuffer.append(
                    ((arrayBytes[i].toInt() and 0xff) + 0x100).toString(16).substring(1)
                )
            }
            return stringBuffer.toString()
        }

        // Inverse of asHex: parse a hex string (e.g. a SHA-256 digest) back into its raw bytes.
        private fun hexToBytes(hex: String): ByteArray {
            val len = hex.length
            val out = ByteArray(len / 2)
            var i = 0
            while (i < len) {
                out[i / 2] = ((Character.digit(hex[i], 16) shl 4)
                        + Character.digit(hex[i + 1], 16)).toByte()
                i += 2
            }
            return out
        }

        @JvmStatic
        fun getImagePath(context: Context, uriMedia: Uri?): String? {
            var mediaPath: String? = null

            if (uriMedia != null) {
                if (uriMedia.getScheme() == null || uriMedia.getScheme()
                        .equals("file", ignoreCase = true)
                ) {
                    mediaPath = uriMedia.getPath()
                } else {
                    try {
                        val projection = arrayOf<String?>(MediaStore.Images.Media.DATA)

                        val cursor = context.getContentResolver()
                            .query(uriMedia, projection, null, null, null)

                        if (cursor != null) {
                            if (cursor.getCount() > 0) {
                                cursor.moveToFirst()
                                val colIdx = cursor.getColumnIndex(projection[0])
                                if (colIdx > -1) mediaPath = cursor.getString(colIdx)
                            }

                            cursor.close()
                        } else {
                            mediaPath = uriMedia.toString()
                        }
                    } catch (e: Exception) {
                        mediaPath = uriMedia.toString()
                    }
                }
            }

            return mediaPath
        }

        @JvmStatic
        fun getVideoPath(context: Context, uriMedia: Uri?): String? {
            var mediaPath: String? = null

            if (uriMedia != null) {
                if (uriMedia.getScheme() == null || uriMedia.getScheme()
                        .equals("file", ignoreCase = true)
                ) {
                    mediaPath = uriMedia.getPath()
                } else {
                    try {
                        val projection = arrayOf<String?>(MediaStore.Video.Media.DATA)

                        val cursor = context.getContentResolver()
                            .query(uriMedia, projection, null, null, null)

                        if (cursor != null) {
                            if (cursor.getCount() > 0) {
                                cursor.moveToFirst()
                                val colIdx = cursor.getColumnIndex(projection[0])
                                if (colIdx > -1) mediaPath = cursor.getString(colIdx)
                            }

                            cursor.close()
                        } else {
                            mediaPath = uriMedia.toString()
                        }
                    } catch (e: Exception) {
                        mediaPath = uriMedia.toString()
                    }
                }
            }

            return mediaPath
        }
    }

    suspend fun isRemoteSigningServerReachable(): Boolean = withContext(Dispatchers.IO) {

        // An unset pref means the build's default server, as in C2PAManager's
        // resolveProofSignServerUrl() - most users never open the signing settings.
        val remoteServer = mPrefs?.getString(ProofMode.PREF_OPTION_PROOFSIGN_SERVER, null)
            ?.trim()?.trimEnd('/')
            .takeUnless { it.isNullOrEmpty() }
            ?: org.witness.proofmode.library.BuildConfig.SIGNING_SERVER

        Timber.d("checking if remote server is reachable=$remoteServer")

        val reachable = remoteServer.isNotEmpty() && isUrlReachable(remoteServer)
        _signingServerUnreachable.value = !reachable
        reachable
    }

    suspend fun isUrlReachable(urlString: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val url = URL(urlString)
            val connection = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 20000 // 20 seconds
                readTimeout = 20000    // 20 seconds
                requestMethod = "HEAD"
            }
            try {
                // Consider 200-399 range as reachable/success
                connection.responseCode in 200..399
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            false
        }
    }
}

/**
 * Wrap [primary] in a deferring [CompositeStorageProvider] when Filebase is configured
 * for IPFS directory or S3 members, including when [FilebaseConfig.autoUpload] is false.
 *
 * Returns null when Filebase is not configured or [FilebaseConfig.UploadMode.NONE].
 * Idle [FilebaseStorageProvider] / OkHttpClient at wrap is accepted.
 */
internal fun wrapDeferringFilebaseComposite(
    context: Context,
    primary: StorageProvider,
    config: FilebaseConfig,
): StorageProvider? {
    if (!config.isConfigured()) return null
    return when (config.resolveUploadMode()) {
        FilebaseConfig.UploadMode.IPFS_DIRECTORY,
        FilebaseConfig.UploadMode.S3_MEMBERS -> {
            CompositeStorageProvider(
                primary,
                FilebaseStorageProvider.from(config),
                appContext = context,
                deferProofSetUpload = true,
                filebaseConfig = config,
                liveAutoUpload = {
                    FilebaseConfig.fromPrefs(
                        PreferenceManager.getDefaultSharedPreferences(context)
                    ).autoUpload
                },
            )
        }
        FilebaseConfig.UploadMode.NONE -> null
    }
}

