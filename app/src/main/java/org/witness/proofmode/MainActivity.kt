package org.witness.proofmode

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Menu
import android.view.MenuItem
import android.graphics.drawable.Drawable
import androidx.core.view.WindowCompat
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import org.witness.proofmode.filebase.FilebaseOnDemandUiEvent
import org.witness.proofmode.filebase.FilebaseOnDemandUiEvents
import org.witness.proofmode.share.FilebaseSettingsActivity
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.preference.PreferenceManager
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.floatingactionbutton.FloatingActionButton
import org.witness.proofmode.ProofMode.EVENT_PROOF_GENERATED
import org.witness.proofmode.ProofMode.PREF_OPTION_AI_DEFAULT
import org.witness.proofmode.ProofMode.PREF_OPTION_BLOCK_AI
import org.witness.proofmode.ProofMode.PREF_OPTION_CREDENTIALS
import org.witness.proofmode.camera.CameraActivity
import org.witness.proofmode.databinding.ActivityMainBinding
import org.witness.proofmode.onboarding.OnboardingActivity
import org.witness.proofmode.share.ShareProofActivity
import org.witness.proofmode.ui.Activities
import org.witness.proofmode.ui.ActivitiesView
import org.witness.proofmode.ui.ActivitiesViewDelegate
import org.witness.proofmode.ui.Activity
import org.witness.proofmode.ui.ActivityConstants.EXTRA_FILE_NAME
import org.witness.proofmode.ui.ActivityConstants.EXTRA_SHARE_TEXT
import org.witness.proofmode.ui.ActivityConstants.INTENT_ACTIVITY_ITEMS_SHARED
import org.witness.proofmode.ui.ActivityType
import org.witness.proofmode.ui.DataLegendActivity
import org.witness.proofmode.ui.DigitalSignaturesActivity
import org.witness.proofmode.ui.ProofableItem
import java.io.File
import java.util.Date
import java.util.UUID
import androidx.core.content.edit
import androidx.core.net.toUri
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.widget.Toast
import org.witness.proofmode.importing.ImportMediaValidator
import org.witness.proofmode.util.MediaImport
import org.witness.proofmode.util.PickMediaWithLocation
import com.octetproof.sdk.api.Octet
import com.octetproof.sdk.api.OctetConfig
import com.octetproof.sdk.api.OctetSdk
import org.witness.proofmode.octet.OctetNotarizationProvider

class MainActivity : AppCompatActivity(),
    ActivitiesViewDelegate {
    private lateinit var mPrefs: SharedPreferences
    private lateinit var drawer: DrawerLayout
    private lateinit var drawerToggle: ActionBarDrawerToggle
    private lateinit var mainBinding: ActivityMainBinding
    private lateinit var fabPhoto: FloatingActionButton

    private val ACTION_OPEN_CAMERA = "org.witness.proofmode.OPEN_CAMERA"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        mPrefs = PreferenceManager.getDefaultSharedPreferences(this)

        val isOn = mPrefs.getBoolean("doProof", false)

        if (isOn)
            (application as ProofModeApp).init(this)

        // Both of these custom actions are only ever broadcast by in-process
        // senders (MediaWatcher.sendBroadcast with setPackage, ShareProofActivity's
        // PendingIntent), so the receiver must be NOT_EXPORTED. Exported, any installed
        // app could forge entries into the user's activity feed or spoof
        // "proof generated" events.
        ContextCompat.registerReceiver(this,
            eventReceiver, IntentFilter(EVENT_PROOF_GENERATED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        ContextCompat.registerReceiver(this,
            eventReceiver, IntentFilter(INTENT_ACTIVITY_ITEMS_SHARED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        ContextCompat.registerReceiver(this,
            importRejectedReceiver, IntentFilter(ProofMode.EVENT_PROOF_IMPORT_REJECTED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        initUI()

        if (intent?.action == ACTION_OPEN_CAMERA)
        {
            openCamera()
        }
        else
        {

        }

    }


    private fun showDialog (title: String, message: String) {

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { dialog, which ->
                // Handle Save

            }
            .create()

        dialog.show()
    }

    private fun initUI () {

        mainBinding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(mainBinding.root)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                FilebaseOnDemandUiEvents.events.collect { event ->
                    showFilebaseOnDemandDialog(this@MainActivity, event)
                }
            }
        }

        // Setup toolbar
        setSupportActionBar(mainBinding.toolbar)
        supportActionBar?.setDisplayShowHomeEnabled(false)
        supportActionBar?.title = getString(R.string.app_name)

        if (mPrefs.getBoolean("firsttime", true)) {
            startActivityForResult(Intent(this, OnboardingActivity::class.java), REQUEST_CODE_INTRO)
        }

        //Setup drawer
        drawer = mainBinding.drawerLayout
        drawerToggle = ActionBarDrawerToggle(
            this, drawer, R.string.open, R.string.close
        )
        drawer.addDrawerListener(drawerToggle)
        drawerToggle.syncState()

        val navigationView = mainBinding.navView

        navigationView.setNavigationItemSelectedListener { menuItem ->
            handleNavMenu(menuItem)
        }

        fabPhoto = findViewById<FloatingActionButton>(R.id.fabPhoto)
        fabPhoto.setOnClickListener { view ->
            openCamera()
        }


        // Setup activity view
        val activityView = findViewById<ComposeView>(R.id.activityView)

        activityView.setContent {
            ActivitiesView(onSingleAssetOpen = ::singleAssetOpen) {
                itemsSelected(it)
            }
        }
    }

    /**
     * The single-asset viewer has its own toolbar; hide ours while it is open and let
     * the Compose view take the space, then put both back on return to the feed.
     */
    private fun singleAssetOpen(open: Boolean) {
        mainBinding.appBar.visibility = if (open) View.GONE else View.VISIBLE
        val composeView = mainBinding.activityView
        val params = composeView.layoutParams as ViewGroup.MarginLayoutParams
        if (activityViewTopMargin < 0) activityViewTopMargin = params.topMargin
        params.topMargin = if (open) 0 else activityViewTopMargin
        composeView.layoutParams = params
        singleAssetShowing = open
        updateFabVisibility()
        setStatusBarBlack(open)
    }

    private var feedStatusBarBackground: Drawable? = null
    private var feedStatusBarColor = 0
    private var feedLightStatusBars = false
    private var statusBarIsBlack = false

    /**
     * Blacks out the status bar behind the single-asset viewer so the media reads as
     * full screen, and restores the feed's own colours afterwards.
     */
    @Suppress("DEPRECATION")
    private fun setStatusBarBlack(black: Boolean) {
        if (black == statusBarIsBlack) return
        statusBarIsBlack = black
        val drawer = mainBinding.drawerLayout
        val insetsController = WindowCompat.getInsetsController(window, drawer)
        if (black) {
            feedStatusBarBackground = drawer.statusBarBackgroundDrawable
            feedStatusBarColor = window.statusBarColor
            feedLightStatusBars = insetsController.isAppearanceLightStatusBars
            // Under enforced edge-to-edge (Android 15+) the window colour is ignored and
            // the strip behind the status bar is whatever the DrawerLayout paints there;
            // on older versions the window colour is what shows. Set both.
            drawer.setStatusBarBackgroundColor(android.graphics.Color.BLACK)
            window.statusBarColor = android.graphics.Color.BLACK
            insetsController.isAppearanceLightStatusBars = false
        } else {
            drawer.setStatusBarBackground(feedStatusBarBackground)
            window.statusBarColor = feedStatusBarColor
            insetsController.isAppearanceLightStatusBars = feedLightStatusBars
        }
    }

    private var activityViewTopMargin = -1
    private var singleAssetShowing = false
    private var anyItemsSelected = false

    private fun itemsSelected(selected: Boolean) {
        anyItemsSelected = selected
        updateFabVisibility()
    }

    // The camera button belongs to the feed: it steps aside both for a multi-select
    // and for the single-asset viewer, whose action bar it would otherwise cover.
    private fun updateFabVisibility() {
        fabPhoto.visibility =
            if (anyItemsSelected || singleAssetShowing) View.GONE else View.VISIBLE
    }

    private class EventReceiver (thisActivity: MainActivity) : BroadcastReceiver() {

        val mActivity = thisActivity

        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {

                EVENT_PROOF_GENERATED -> {
                    val uri = intent.data
                    if (uri != null && context != null) {
                        //proof generated update?
                    }

                    mActivity.checkNoPicsView()
                }

                INTENT_ACTIVITY_ITEMS_SHARED -> {
                    val items =
                        intent.getParcelableArrayListExtra<ProofableItem>(Intent.EXTRA_STREAM)
                            ?: ArrayList()
                    if (items.size > 0 && context != null) {
                        val fileName = intent.getStringExtra(EXTRA_FILE_NAME) ?: ""
                        val shareText = intent.getStringExtra(EXTRA_SHARE_TEXT) ?: ""
                        val activity = Activity(
                            UUID.randomUUID().toString(),
                            ActivityType.MediaShared(
                                items = items.toMutableStateList(),
                                fileName,
                                shareText = shareText
                            ),
                            Date()
                        )
                        Activities.addActivity(activity, context)
                    }
                }

                else -> {}
            }
        }
    }

    private val eventReceiver = EventReceiver(this)

    // System photo picker: grants per-URI read access to whatever the user
    // selects, so the app needs no READ_MEDIA_* / storage permissions to
    // import existing media for proofing.
    private val pickMediaLauncher = registerForActivityResult(
        PickMediaWithLocation()
    ) { uris ->
        if (uris.isNotEmpty()) {
            // Straight into the feed: no share screen, no "generate" tap.
            MediaImport.importMedia(applicationContext, uris)
            Toast.makeText(this, getString(R.string.import_started, uris.size), Toast.LENGTH_SHORT).show()
        }
    }

    // Imports MediaWatcher refused. Rejections arrive one per file, so they are collected
    // into a single dialog that grows while it is open.
    private val importRejectReasons = linkedSetOf<ImportMediaValidator.Reason>()
    private var importRejectCount = 0
    private var importRejectDialog: androidx.appcompat.app.AlertDialog? = null

    private val importRejectedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val reasons = MediaImport.parseReasons(
                intent?.getStringArrayExtra(ProofMode.EVENT_PROOF_EXTRA_REJECT_REASONS)
            )
            runOnUiThread { showImportRejected(reasons) }
        }
    }

    private fun showImportRejected(reasons: List<ImportMediaValidator.Reason>) {
        if (importRejectDialog?.isShowing != true) {
            importRejectReasons.clear()
            importRejectCount = 0
        }
        importRejectReasons += reasons
        importRejectCount++
        // Count only, not a total: the picker doesn't tell us which other files will be refused.
        val message = MediaImport.rejectionMessage(this, importRejectReasons, importRejectCount, 1)
        val title = if (importRejectCount > 1)
            getString(R.string.import_rejected_title_count, importRejectCount)
        else getString(R.string.import_rejected_title)
        val dialog = importRejectDialog
        if (dialog?.isShowing == true) {
            dialog.setTitle(title)
            dialog.setMessage(message)
        } else {
            importRejectDialog = MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun showMediaPicker() {
        pickMediaLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        )
    }


    private fun showShareProof(mediaList: List<Uri>) {
        val intentShare = Intent(this, ShareProofActivity::class.java)
        intentShare.action = Intent.ACTION_SEND_MULTIPLE
        val aList = ArrayList<Uri>()
        for (uri in mediaList) aList.add(uri)
        intentShare.putParcelableArrayListExtra(Intent.EXTRA_STREAM, aList)
        intentShare.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val clipData = ClipData("", arrayOf(intentShare.type ?: "*/*"), ClipData.Item(aList[0]))
        for (i in 1 until aList.size) {
            clipData.addItem(ClipData.Item(aList[i]))
        }
        intentShare.clipData = clipData
        startActivity(intentShare)
    }

    private fun setProofModeOn(isOn: Boolean) {
        if (isOn) {
            if (!askForPermissions(requiredPermissions, REQUEST_CODE_REQUIRED_PERMISSIONS)) {
              //  mPrefs.edit { putBoolean(ProofMode.PREFS_DOPROOF, true) }
                //   updateOnOffState(true)
                (application as ProofModeApp).init(this)
            }
        } else {
            mPrefs.edit { putBoolean(ProofMode.PREFS_DOPROOF, false) }
            //  updateOnOffState(true)
            (application as ProofModeApp).cancel(this)
        }
    }



    override fun onResume() {
        super.onResume()

        if (intent?.action != ACTION_OPEN_CAMERA) {
            if (!activitiesLoaded) {
                Activities.load(this)
                activitiesLoaded = true

              checkNoPicsView ()

            }
        }
    }

    fun checkNoPicsView () {
        if (Activities.activities.size == 0)
        {
            findViewById<View>(R.id.nopics).visibility = View.VISIBLE
        }
        else
        {
            findViewById<View>(R.id.nopics).visibility = View.GONE

        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        // Inflate the menu; this adds items to the action bar if it is present.
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    private fun handleNavMenu (menuItem: MenuItem): Boolean {
        when (menuItem.itemId) {
            R.id.menu_how_it_works -> {
                drawer.closeDrawer(GravityCompat.START)
                val intent = Intent(this, OnboardingActivity::class.java)
                intent.putExtra(OnboardingActivity.ARG_ONLY_TUTORIAL, true)
                startActivityForResult(intent, REQUEST_CODE_INTRO)
                return true
            }

            R.id.menu_settings -> {
                drawer.closeDrawer(GravityCompat.START)
                openSettings()
                return true
            }

            R.id.menu_datalegend -> {
                drawer.closeDrawer(GravityCompat.START)
                openDataLegend()
                return true
            }

            R.id.menu_digital_signatures -> {
                drawer.closeDrawer(GravityCompat.START)
                openDigitalSignatures()
                return true
            }

            R.id.menu_verify -> {
                drawer.closeDrawer(GravityCompat.START)
                openVerify()
                return true
            }
        }

        return false
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        // Handle action bar item clicks here. The action bar will
        // automatically handle clicks on the Home/Up button, so long
        // as you specify a parent activity in AndroidManifest.xml.
        val id = item.itemId

        if (drawerToggle.onOptionsItemSelected(item))
        {
            return true;
        }


        if (id == R.id.action_share_photos) {
            showMediaPicker()
            return true
        }

        if (id == R.id.menu_settings) {
            drawer.closeDrawer(GravityCompat.START)
            openSettings()
	}

        return super.onOptionsItemSelected(item)
    }

    /**
     * User the PermissionActivity to ask for permissions, but show no UI when calling from here.
     */
    private fun askForPermissions(permissions: Array<String>, requestCode: Int): Boolean {
        if (!PermissionActivity.hasPermissions(this, permissions)) {
            val intent = Intent(this, PermissionActivity::class.java)
            intent.putExtra(PermissionActivity.ARG_PERMISSIONS, permissions)
            startActivityForResult(intent, requestCode)
            return true
        }
        return false
    }

    private fun askForPermission(permission: String, requestCode: Int): Boolean {
        return askForPermissions(arrayOf(permission), requestCode)
    }

    private fun openUrl(url: String) {
        val i = Intent(Intent.ACTION_VIEW)
        i.data = url.toUri()
        startActivity(i)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_INTRO) {
            mPrefs.edit(commit = true) { putBoolean("firsttime", false) }

            // Ask for initial permissions
            if (!askForPermissions(requiredPermissions, REQUEST_CODE_REQUIRED_PERMISSIONS)) {
                // We have permission
                setProofModeOn(true)
                askForOptionals()
            }

            (application as ProofModeApp).checkAndGeneratePublicKey();

        } else if (requestCode == REQUEST_CODE_REQUIRED_PERMISSIONS) {
            // We call with REQUEST_CODE_REQUIRED_PERMISSIONS to turn ProofMode on, so set it to on if we have the permissions
            if (PermissionActivity.hasPermissions(this, requiredPermissions)) {
                setProofModeOn(true)
                askForOptionals()
            } else {
                setProofModeOn(false)
            }
        } else if (requestCode == REQUEST_CODE_OPTIONAL_PERMISSIONS) {
            if (PermissionActivity.hasPermissions(
                    this,
                    arrayOf(Manifest.permission.ACCESS_NETWORK_STATE)
                )
            ) {
                mPrefs.edit(commit = true) { putBoolean(ProofMode.PREF_OPTION_NETWORK, true) }
            } else {
                mPrefs.edit(commit = true) { putBoolean(ProofMode.PREF_OPTION_NETWORK, false) }
            }
            if (PermissionActivity.hasPermissions(
                    this,
                    arrayOf(Manifest.permission.READ_PHONE_STATE)
                )
            ) {
                mPrefs.edit(commit = true) { putBoolean(ProofMode.PREF_OPTION_PHONE, true) }
            } else {
                mPrefs.edit(commit = true) { putBoolean(ProofMode.PREF_OPTION_PHONE, false)}
            }
        } else if (requestCode == REQUEST_CODE_CHOOSE_MEDIA) {
            val intentShare = Intent(this, ShareProofActivity::class.java)
            intentShare.type = data?.type
            if (data?.data != null) {
                intentShare.action = Intent.ACTION_SEND
                intentShare.data = data.data

                Activities.addActivity(
                    Activity(
                        intentShare.data.toString(), ActivityType.MediaImported(
                            items = mutableStateListOf(
                                ProofableItem(UUID.randomUUID().toString(), data.data as Uri)
                            )
                        ), Date()
                    ), this
                )
                checkNoPicsView()
            }
            if (data?.clipData != null) {
                intentShare.action = Intent.ACTION_SEND_MULTIPLE
                intentShare.clipData = data.clipData
                intentShare.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intentShare)


        }
        else if (requestCode == REQUEST_CODE_CHOOSE_CREDS) {

            if (resultCode == RESULT_OK) {
                if (null != data) {
                    if (null !=data.clipData) {

                        var importKey: Uri? = null
                        var importCert: Uri? = null

                        for (i in 0 until data.clipData!!.itemCount) {
                            val uri = data.clipData!!.getItemAt(i).uri
                            val fileName = getFileName(uri)
                            //  Log.d("Import","uri: " + uri.toString())
                            if (fileName?.endsWith(".pem") == true)
                                importKey = uri

                            if (fileName?.endsWith(".pub") == true)
                                importCert = uri


                        }

                    } else {
                        val uri = data.data
                    }
                }
            }

        }
        else if (requestCode == REQUEST_CODE_CAMERA) {
            if (!activitiesLoaded) {
                Activities.load(this)
                activitiesLoaded = true
                checkNoPicsView()
            }
        }
    }

    fun Context.getFileName(uri: Uri): String? = when(uri.scheme) {
        ContentResolver.SCHEME_CONTENT -> getContentFileName(uri)
        else -> uri.path?.let(::File)?.name
    }

    private fun Context.getContentFileName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            cursor.moveToFirst()
            return@use cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME).let(cursor::getString)
        }
    }.getOrNull()

    private fun askForOptionals() {
        if (!askForPermissions(optionalPermissions, REQUEST_CODE_OPTIONAL_PERMISSIONS)) {
            mPrefs.edit(commit = true) { putBoolean(ProofMode.PREF_OPTION_NETWORK, true) }
            // mPrefs.edit().putBoolean(ProofMode.PREF_OPTION_PHONE, true).commit()
        }
    }

    private fun openSettings() {
        val intent = Intent(this@MainActivity, SettingsActivity::class.java)
        startActivity(intent)
    }

    private fun openDataLegend() {
        val intent = Intent(this@MainActivity, DataLegendActivity::class.java)
        startActivity(intent)
    }

    private fun openDigitalSignatures() {
        val intent = Intent(this@MainActivity, DigitalSignaturesActivity::class.java)
        startActivity(intent)
    }

    private fun openVerify() {
        val browserIntent = Intent(Intent.ACTION_VIEW, "https://check.proofmode.org".toUri())
        startActivity(browserIntent)
    }


    fun startCamera(view: View?) {
        val intentCam = Intent(this, CameraActivity::class.java)

        if ((application as ProofModeApp).useContentCredentials()) {
            intentCam.putExtra(PREF_OPTION_CREDENTIALS, true);
          //  (application as ProofModeApp).initContentCredentials()
        }
        else
            intentCam.putExtra(PREF_OPTION_CREDENTIALS, false);

        intentCam.putExtra(PREF_OPTION_BLOCK_AI, mPrefs.getBoolean(PREF_OPTION_BLOCK_AI, PREF_OPTION_AI_DEFAULT));

        startActivityForResult(intentCam,REQUEST_CODE_CAMERA)
    }



    companion object {
        private const val REQUEST_CODE_INTRO = 9999
        private const val REQUEST_CODE_REQUIRED_PERMISSIONS = 9998
        private const val REQUEST_CODE_OPTIONAL_PERMISSIONS = 9997
        private const val REQUEST_CODE_CHOOSE_MEDIA = 9996
        private const val REQUEST_CODE_CAMERA = 9995
        private const val REQUEST_CODE_CHOOSE_CREDS = 9994

        /**
         * The permissions needed for "base" ProofMode to work, without extra options.
         */
        private var requiredPermissions = arrayOf(
            Manifest.permission.CAMERA
            )
        //
        /**
         * Manifest.permission.ACCESS_FINE_LOCATION
         * Manifest.permission.ACCESS_MEDIA_LOCATION,
         *                 Manifest.permission.READ_MEDIA_IMAGES,
         *                 Manifest.permission.READ_MEDIA_VIDEO,
         */
        private val optionalPermissions = arrayOf(
            Manifest.permission.ACCESS_NETWORK_STATE,
        )

        var activitiesLoaded = false

    }

    override fun openCamera() {
        this.startCamera(findViewById<ComposeView>(R.id.activityView))
    }

    override fun shareItems(media: List<ProofableItem>, fileName: String?, shareText: String?) {
        // Check if we still have the original to share.
        if (fileName != null) {
            val uri = fileName.toUri()
            if (uri != null && contentResolver.getType(uri) != null) {


                // Use existing .zip
                val aList = ArrayList<ProofableItem>()
                for (item in media) aList.add(item)
                ShareProofActivity.shareFiltered(
                    this,
                    getString(R.string.select_app),
                    shareText ?: getString(R.string.default_share_text),
                    null,
                    aList,
                    uri
                )


                return
            }
        }
        this.showShareProof(mediaList = media.map { it.uri }.filterNotNull())
    }

    override fun clearItems(activity: Activity) {

        Activities.clearActivity(activity.id, this)

        if (activity.type is ActivityType.MediaCaptured)
            for (pi in activity.type.items)
                Activities.clearActivity(pi.id, this)

        if (activity.type is ActivityType.MediaImported)
            for (pi in activity.type.items)
                Activities.clearActivity(pi.id, this)

        Activities.load(this)
        val activityView = findViewById<ComposeView>(R.id.activityView)
        checkNoPicsView()
        activityView.setContent {
            ActivitiesView(onSingleAssetOpen = ::singleAssetOpen) {
                itemsSelected(it)
            }
        }
    }


}

fun showFilebaseOnDemandDialog(activity: android.app.Activity, event: FilebaseOnDemandUiEvent) {
    if (activity.isFinishing) return
    val builder = AlertDialog.Builder(activity)
        .setTitle(R.string.filebase_upload_failed)
        .setMessage(when (event) {
            is FilebaseOnDemandUiEvent.Reconfigure -> event.message
            is FilebaseOnDemandUiEvent.DismissibleFailure -> event.message
        })
        .setCancelable(true)
    when (event) {
        is FilebaseOnDemandUiEvent.Reconfigure -> builder
            .setPositiveButton(R.string.filebase_reconfigure) { _, _ ->
                activity.startActivity(Intent(activity, FilebaseSettingsActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
        is FilebaseOnDemandUiEvent.DismissibleFailure -> builder
            .setPositiveButton(android.R.string.ok, null)
    }
    builder.show()
}
