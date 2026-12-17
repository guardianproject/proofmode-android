package org.witness.proofmode.camera.fragments

import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.witness.proofmode.LocationFixStatus
import org.witness.proofmode.camera.R

// Longer than the tracker's own 60 s staleness limit, so that when GPS drops out there is
// time for a network fix to replace it without the prompt flickering.
private const val FIX_MAX_AGE_MS = 90_000L
private const val POLL_MS = 1_000L
private const val LONG_WAIT_MS = 30_000L

/** Distance from the top of the screen that clears the camera's top bar. */
internal val LocationPromptTopMargin = 116.dp

/**
 * Asks the user to hold off shooting until there is a current location, when location is
 * being added to proofs. Advice only: the shutter keeps working, since a fix may never come
 * (indoors, say) and the moment may not wait.
 *
 * @param visible false to hide the prompt regardless, e.g. once recording has begun.
 */
@Composable
internal fun LocationPrompt(locationEnabled: Boolean, visible: Boolean, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current

    var status by remember { mutableStateOf(LocationFixStatus.OFF) }
    LaunchedEffect(locationEnabled, lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                status = withContext(Dispatchers.IO) { LocationFixStatus.current(context, FIX_MAX_AGE_MS) }
                delay(POLL_MS)
            }
        }
    }

    var longWait by remember { mutableStateOf(false) }
    LaunchedEffect(status) {
        longWait = false
        if (status == LocationFixStatus.WAITING) {
            delay(LONG_WAIT_MS)
            longWait = true
        }
    }

    val message = promptFor(status, longWait)
    // Keeps the text in place while the prompt fades out.
    var lastMessage by remember { mutableStateOf(R.string.location_prompt_waiting) }
    if (message != null) lastMessage = message

    AnimatedVisibility(
        visible = visible && message != null,
        enter = fadeIn(),
        exit = fadeOut(),
        modifier = modifier.padding(horizontal = 24.dp)
    ) {
        // Plain background, not a Surface, so taps still reach the viewfinder underneath.
        Text(
            text = stringResource(lastMessage),
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { liveRegion = LiveRegionMode.Polite }
        )
    }
}

@StringRes
private fun promptFor(status: LocationFixStatus, longWait: Boolean): Int? = when (status) {
    LocationFixStatus.OFF, LocationFixStatus.READY -> null
    LocationFixStatus.WAITING ->
        if (longWait) R.string.location_prompt_long_wait else R.string.location_prompt_waiting
    LocationFixStatus.UNAVAILABLE -> R.string.location_prompt_unavailable
}
