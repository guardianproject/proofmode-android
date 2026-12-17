package org.witness.proofmode.util

import android.content.Context
import android.provider.MediaStore
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.witness.proofmode.TestProofModeApplication

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestProofModeApplication::class)
class PickMediaWithLocationTest {

    @Test
    fun asksThePhotoPickerForLocation() {
        val intent = PickMediaWithLocation().createIntent(
            ApplicationProvider.getApplicationContext<Context>(),
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)
        )
        assertEquals(MediaStore.ACTION_PICK_IMAGES, intent.action)
        assertTrue(
            intent.getBooleanExtra(PickMediaWithLocation.EXTRA_REQUEST_LOCATION_METADATA_ACCESS, false)
        )
    }
}
