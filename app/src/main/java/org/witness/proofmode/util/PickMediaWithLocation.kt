package org.witness.proofmode.util

import android.content.Context
import android.content.Intent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

/**
 * The system photo picker, asking it to leave location in the files it returns. The picker
 * strips location otherwise, whether or not the app holds ACCESS_MEDIA_LOCATION, and lets
 * the user decide. Versions that don't know the option ignore it and keep stripping.
 */
class PickMediaWithLocation : ActivityResultContracts.PickMultipleVisualMedia() {

    override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent =
        super.createIntent(context, input).putExtra(EXTRA_REQUEST_LOCATION_METADATA_ACCESS, true)

    internal companion object {
        // MediaStore.EXTRA_REQUEST_LOCATION_METADATA_ACCESS: API 37.1, backported to Android 13
        // with SDK Extensions 23. Use the constant once compileSdk reaches 37.1.
        const val EXTRA_REQUEST_LOCATION_METADATA_ACCESS =
            "android.provider.extra.REQUEST_LOCATION_METADATA_ACCESS"
    }
}
